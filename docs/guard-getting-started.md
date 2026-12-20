# Guard rules — getting started

Guard rules let Frontcache answer a request **before it touches the cache or your
origin**. A rule says *when* (a condition) and *what* (reject, redirect, or let
through). Requests a rule handles cost you nothing downstream: no cache lookup, no
origin connection, no include stitching.

A condition can be about what the request *is* — its URI, host, method, cookies,
headers — or, since 2.8.0, about **how often it arrives**: `rate:100/10s` is true once
one client IP has sent a hundred requests inside a ten-second slot (§5).

Two rules ship built in and are already protecting you:

| Rule | What it does |
| --- | --- |
| `uri-too-long` | 414 for a URL longer than `front-cache.max-request-uri-length` (4096 by default) |
| `bad-request` | 400 for structurally invalid query params (the `&amp;amp;`-mangled kind a broken crawler produces) |

Everything else you add yourself, in one file.

---

## 1. Where the rules live

```
FRONTCACHE_HOME/conf/guard-rules.conf
```

The file ships with every rule commented out, so nothing changes until you decide it
should. Rules are **global** — one file per node, no per-domain variant. A rule that
should only apply to one site says so in its condition (`host~^www\.example\.com$`).

Apply an edit without restarting:

```bash
curl -H "Authorization: Bearer <your-api-key>" "http://<edge>/frontcache-io?action=reload-guard-rules"
```

## 2. The format

```
<name> | <condition> | <action> [| dry-run] [| on-error=allow] [| trap]
```

- **name** — a short slug you choose. It is what you will see in the console, in the
  logs, and as the metric in Kibana. Pick something you will recognise at 3am.
- **condition** — one or more checks separated by `;`. **All** must hold. Put `!` in
  front of a check to negate it.
- **action** — `allow`, `reject:…`, or `redirect:…`.
- **dry-run** — optional. The rule is evaluated and logged, but the request is left
  alone. Always start here (§6).
- **on-error=allow** — only on an `allow` rule naming a plugin's `ext:` condition, and
  required there (§4.3).
- **trap** — optional. The rule is a honeypot: it matches a visitor's own requests only, and
  its log line names the address the node resolved (§4.4, since 2.13.0). Not on an `allow`
  rule.

Rules run **top to bottom, first match wins**, after the two built-ins. Blank lines
and `#` comments are ignored.

### Conditions you can use

Every condition `guard-rules.conf` takes. [guard-grammar.md](guard-grammar.md) has them all on one page with
`bots.conf`'s, the `rate:` and `pace:` attributes, the release each appeared in and what the parser refuses.

| Condition | True when |
| --- | --- |
| `host:ip` | the request came to an IP address instead of a hostname |
| `host~<regex>` | the hostname matches |
| `uri~<regex>` | the path matches (no query string) |
| `query~<regex>` | the query string matches (`?` included) |
| `url~<regex>` | the whole URL matches |
| `method:GET` | the HTTP method is GET (POST, HEAD, …) |
| `ua~<regex>` or `ua-contains:<text>` | the User-Agent matches / contains the text, any case — the same checks `bots.conf` uses to classify; a rule here usually reads the result instead, through `client-type:` |
| `client-type:bot` \| `client-type:guest` \| `client-type:<declared type>` | how Frontcache classified the visitor, using `bots.conf`. A type declared there (`@type customer like guest`) is also its base, so `client-type:guest` matches customers too; "guests who are not customers" is `client-type:guest ; !client-type:customer`. A name `bots.conf` does not declare is refused at load |
| `cookie:<name>` | that cookie is present (presence only — values are never read) |
| `cookie-hmac:<name>` | that cookie carries a value signed with this node's secret, not yet expired — evidence a client cannot forge (§4.1, since 2.13.0) |
| `client-ip:<address or CIDR>[,…]` or `client-ip:@<file>` | the client's address (as resolved through `front-cache.client-ip.trusted-proxies`, §5.1) is in one of the blocks; `@<file>` is a list under `conf/`, one block per line — and `@lists/<file>` one that may change while the node runs (§4.3) |
| `ext:<name>[:<argument>]` | a plugin's condition — `ext:geo:country=DE` — answered by a `decide` plugin the node runs (§4.3, since 2.13.0) |
| `header:<name>` or `header:<name>~<regex>` | the header is present / matches. Refused on the header the node reads the TLS fingerprint from — write `ja4:` there (§4.5) |
| `ja4:<pattern>[,…]`, `ja4:@<file>` or `ja4~<regex>` | the visitor's TLS fingerprint (JA4), as the TLS terminator forwarded it from a trusted proxy, matches — `t13d1516h2_8daaf6152771_02713d6af862`, `t12*`, `*_8daaf6152771_*`; `@lists/<file>` may change while the node runs. **With no fingerprint the rule does not match, negated or not** (§4.5, since 2.16.0) |
| `request-type:<toplevel\|include\|include-async>` | `toplevel` is a request from a client; the others are `<fc:include>` fragments re-entering the engine |
| `edge-token` | the request carries this node's `front-cache.edge-token` — it came through your own edge; `!edge-token` is "reached this node directly", on a second-layer node. Refused on a node without a token ([security.md](security.md) §5, since 2.11.0) |
| `rate:<limit>/<window>` | one client IP — or, with `key=`, its network, one API key, one session — has already sent `<limit>` requests in the current `<window>` (or, with `cost=score:<name>`, a score total — §4.8) — **§5**, and it needs one property set first |
| `score:<name>>=<n>` | the request's score `<name>` — the weights of the `score` rules above that matched it — is at least `<n>`; `!score:<name>>=<n>` is "below" (§4.8, since 2.16.0) |

Regexes are Java regexes, matched anywhere in the value (`find()` semantics) — the
same behaviour as `dynamic-urls.conf`. Anchor with `^` when you mean "starts with".

### Actions you can take

| Action | Effect |
| --- | --- |
| `allow` | stop checking, let the request through — this is how you write exemptions |
| `reject:<status> [message]` | send the status and a short plain-text body (default body: `"<status> Rejected"`) |
| `reject:<status> @pages/<file>` | send the status and a page of your own from `conf/pages/`, carrying the request id — to a person's request; everyone else gets `"<status> Rejected"` (§4.10, since 2.17.0) |
| `redirect:<301\|302\|303\|307\|308> <target>` | send a `Location` header, plus `Cache-Control: no-store` so nobody caches the decision |
| `challenge <provider> [else <reject:…\|redirect:…>]` | send the visitor to a challenge provider's page, served by a plugin under `/fc-x/` — and, when no plugin offers the provider, act as a dry run or as the `else` action (§4.2, since 2.13.0) |
| `delay:<d> => <reject:…\|redirect:…>` | the same answer, held for `<d>` first (`5s`, `500ms`, or a range `2s..8s`, at most `20s`) — a brake on a client that waits for each answer (§4.6, since 2.15.0) |
| `delay:<d>` | the slow lane: hold the request for `<d>`, then serve it as usual; checking goes on past the rule (§4.6, since 2.15.0) |
| `pace:<n>/<window> [burst=<n>] [max-wait=<d>] [bucket=<name>] [key=<key>] [else <reject:…\|redirect:…>]` | an enforced rate per client address (or what `key=` names): within it served at once, over it held for its turn, past `max-wait` the `else` (§4.7, since 2.15.0) |
| `score <name> [+<n>\|-<n>]` | a signal: add the weight (default `+1`, at most `100` either way) to the request's score `<name>`; it answers nothing, and checking goes on past it (§4.8, since 2.16.0) |
| `mark` | tell the plugins the node runs that the rule matched (a `guard.matched` event, `marked`); it answers nothing, writes no failed-requests line, and checking goes on past it (§4.9, since 2.16.0) |

A redirect target can be relative (`/login.htm`) or absolute. Absolute targets must
point at a host you serve — see §8 if a rule is refused.

Targets can carry the current request:

| Placeholder | Becomes |
| --- | --- |
| `${uri}` | `/en/ccc/va/analytics.htm` |
| `${query}` | `?itemTypeFQ=itemType:coin` |
| `${url}` | the full URL |
| `${url:enc}` | the full URL, URL-encoded — for `?return=…` |
| `${host}` | the request hostname |

---

## 3. Recipe: send scanners away from your IP

Bots that walk your server by IP address (`http://160.202.254.65/…`) are never real
visitors, but every request they make is a cache miss and an origin render.

```
# exemptions FIRST - these paths must keep working when addressed by IP
ping-by-ip     | uri~^/fc-ping\.jsp$        | allow
mgmt-by-ip     | uri~^/frontcache-io        | allow
dash-stream    | uri~^/fc-dashboard\.stream | allow
legacy-stream  | uri~^/hystrix\.stream      | allow

ip-access      | host:ip                    | redirect:301 https://www.example.com/en/welcome.htm
```

**The exemptions are not optional.** Your load balancer health-checks
`/fc-ping.jsp` by IP, and `frontcache-agent`, the console, and cache replication call
`/frontcache-io` and the dashboard stream the same way. The stream answers on both
`/fc-dashboard.stream` and the legacy `/hystrix.stream`, so exempt both — external
Turbine and older consoles still use the second one. Without the exemptions above the
rule redirects your own infrastructure and the node looks unhealthy. Frontcache logs a
warning at startup if it spots this, but the file is where you fix it.

**An absolute redirect target needs its host allowed**, or the rule is refused at load
(open-redirect protection — nothing is allowed implicitly, including your own site):

```properties
front-cache.guard-rules.allowed-redirect-hosts=www.example.com
```

## 4. Recipe: send logged-out visitors to the login page

Account-only pages render at origin only to conclude "you need to log in". If your
app sets a session cookie (here `hruc`), the edge can make that decision:

```
login-page     | uri~^/login\.htm                          | allow
anon-analytics | uri~^/[a-z]{2}/ccc/va/ ; !cookie:hruc     | redirect:302 https://www.example.com/login.htm?return=${url:enc}
```

Worth knowing:

- **The `login-page` exemption prevents a redirect loop.** If the login page itself
  could match the rule's pattern, every visit would bounce forever.
- **`www.example.com` must be in `front-cache.guard-rules.allowed-redirect-hosts`**, as in §3.
- **302, not 301.** The decision depends on a cookie that changes the moment someone
  logs in; a browser that cached a 301 would strand them.
- **Bots get redirected too.** They carry no session cookie, so crawlers stop costing
  you origin renders on login-gated pages — but `/login.htm` absorbs that crawl
  traffic, and those URLs will leave search results. If you would rather crawlers
  render normally, add `; client-type:guest` to the condition.
- **Presence only.** Frontcache checks that the cookie *exists*; it never validates a
  session. Deciding whether a session is real stays your app's job.

---

### 4.1 A cookie a client cannot forge: `cookie-hmac:`

`cookie:` tests presence, and any client can send any cookie. That is fine for §4 — a
forged session cookie only gets someone to a page the origin then refuses — and wrong
for anything a rule **exempts or favours**: "visitors who solved the CAPTCHA skip the
rate limit" cannot be decided on a cookie a scraper can set itself.

`cookie-hmac:<name>` is true only when the cookie's value was signed with this node's
secret and has not expired:

```
# frontcache.properties - at least 32 characters, the same on every node (and on the origin, if it signs)
front-cache.visitor.cookie-secret=<32 or more random characters>
```

```
search-limit | uri~^/search ; client-type:guest ; !cookie-hmac:fc_pass ; rate:30/1m | redirect:302 /challenge?return=${url:enc}
```

Whoever completes the challenge sets the cookie — your origin's own challenge page, with
the same secret, or a Frontcache plugin (§4.2). The value is

```
<expiry>.<mac>
  expiry = epoch seconds, decimal
  mac    = base64url (no padding) of HMAC-SHA256(secret, "<cookie name>|<expiry>")
```

so the origin needs a dozen lines in any language. The name is part of the MAC, so a
value is worthless under another cookie's name. A plugin may also **bind** a pass to the
visitor's address or user agent (`<expiry>.<ip|ua|ip_ua>.<mac>`, the MAC then covering
those too); a bound pass is refused from anywhere else. The address is the one §5.1
resolves, never a header the client sets.

- **No secret, no predicate.** On a node without `front-cache.visitor.cookie-secret` (or
  with one shorter than 32 characters) the rule is skipped with an error at load — never
  "always false", which would make `!cookie-hmac:` match everyone.
- **Rotating** the secret: put the old one in `front-cache.visitor.cookie-secret.previous`
  while the fleet moves to the new one. The previous secret verifies; only the current one signs.
- Works in `bots.conf` too — a rule there can classify a visitor with a pass.
- Values are verified, never logged.

### 4.2 Sending a visitor to a challenge: `challenge`

```
search-challenge | uri~^/search ; client-type:guest ; rate:30/1m | challenge pow
```

`challenge <provider>` is a redirect that knows what it is for. When a plugin on the node
offers the provider (a plugin names its providers in its manifest) **and** the node has a
cookie secret, a matching `GET` gets a `302` to the plugin's page,
`/fc-x/<plugin>/?p=<provider>&return=<path and query>`, with `Cache-Control: no-store`.
The plugin renders the challenge, checks the answer, and has the node sign a pass; the
next request carries it and the rule no longer matches. Logged with disposition
`challenged`. On top of a redirect it knows that:

- **a visitor already holding a pass is not challenged** — a valid `cookie-hmac:` pass
  from the provider's plugin counts, so forgetting `!cookie-hmac:fc_pass` in the rule
  does not send people round in circles. Writing it anyway is clearer;
- **a non-GET is never redirected** (a redirect would lose its body): it gets `429` with
  `Retry-After` — the rate limiter's, or 60 seconds;
- **an `<fc:include>` and anything under `/fc-x/` are never challenged** — the rule does
  not act on them, and counts no hit.

**With the provider absent** — a Community node, a plugin not installed or failed, no
cookie secret — the rule **acts as a dry run**: logged as `<rule>:dry-run`, the request
served as if the rule were not there, and one error in the log per reload saying why.
A challenge nobody can pass is never issued. To refuse instead, say so:

```
search-challenge | uri~^/search ; client-type:guest ; rate:30/1m | challenge pow else reject:429 Too many searches
```

The `else` action is a `reject:` or a `redirect:`, never `allow`.

**`/fc-x/` is reserved** for plugins: a request under it is never cached and never sent
to the origin, and a path no plugin owns answers a one-line `404`. If your site serves
pages under `/fc-x/`, they are no longer reachable through Frontcache.

### 4.3 A plugin's condition: `ext:`, and lists a plugin keeps

A plugin of kind `decide` adds conditions of its own, written `ext:<name>:<argument>` in
`guard-rules.conf` and `bots.conf` alike, and negated with `!` like any other:

```
# the plugin 'geoip' offers ext:geo; the argument is the plugin's own syntax
eu-checkout | uri~^/checkout ; !ext:geo:country=DE,FR,PL | reject:403
```

The node decides what a failure means, never the plugin. When the condition **has no
answer** — no running plugin offers the name, the plugin refused the argument, it threw,
or it is switched off (below) — **the rule does not match** that request, whichever way
it is negated: an `!ext:` that fails is never "true". For a `reject`, `redirect` or
`challenge` rule that means the request is served as if the rule were not there. For an
`allow` rule it means the **exemption stops applying** — so such a rule loads only when
it says it accepts that:

```
office | ext:geo:office ; uri~^/admin | allow | on-error=allow
```

A name no plugin offers, or an argument the plugin refuses, is an error in the log once
the plugins have started (and `set-config` refuses the file on such a node); the console
and the portal accept any `ext:` they cannot check.

**The budget.** A plugin's conditions run on the request thread, so every call is timed.
Over a minute, a plugin whose p99 is over its budget — 200 µs unless
`front-cache.plugins.<id>.decide-budget` says otherwise (`500us`, `1ms`) — or that threw
on more than 1 % of calls (judged on 100 calls or more) is **switched off for five
minutes**: its rules do not match, the console's Plugins screen says *over budget*, and
`frontcache_plugin_decide_over_budget` is `1`. Then it is tried again.

**Lists a plugin keeps — `client-ip:@lists/<file>`.** A list under `conf/lists/` is one
that changes while the node runs: a plugin (kind `manage`) can replace it, and every rule
naming it sees the new content at once, with no reload — the sanctioned way for a plugin
to change what the node decides:

```
# lists/googlebot.txt is kept current by the crawler-feeder plugin
googlebot-ok | ua~(?i)googlebot ; client-ip:@lists/googlebot.txt | allow
# lists/banned.txt by whatever bans
banned       | client-ip:@lists/banned.txt                        | reject:403
```

The crawler-feeder example plugin
([edge-plugins](https://github.com/eternita/edge-plugins/tree/main/plugins/crawler-feeder)) keeps
`googlebot.txt`, `bingbot.txt` and `applebot.txt` this way: the ranges the vendors publish,
plus each address that claims to be the crawler, is reported by a rule you name, and passes
the vendors' own check — its reverse DNS name is under the crawler's domain and resolves back
to it. The rule that reports a claimant can be a dry run, so nobody is refused while the
check runs:

```
googlebot-claim | ua~(?i)googlebot ; !client-ip:@lists/googlebot.txt | reject:403 | dry-run
```

The reputation-feeder plugin
([edge-plugins](https://github.com/eternita/edge-plugins/tree/main/plugins/reputation-feeder))
keeps the opposite kind of list — addresses to restrict: Tor exits, the Spamhaus DROP
lists, AWS, Google Cloud and Azure ranges, or any published list you name, several sources
into one file. It fetches nothing until its config names a feed, and it fails open: a source
that cannot be refreshed for its `max-age` leaves the list (the node then shows the plugin
as `degraded`, so an alert on the plugins' state hears it), and the lists are emptied when
the node shuts down. The order of the rules is the whole point — exemptions, then the
crawlers you verify, then reputation — and each starts as a dry run:

```
googlebot-ok | ua~(?i)googlebot ; client-ip:@lists/googlebot.txt | allow

# built to be dropped whole
drop         | client-ip:@lists/spamhaus-drop.txt                | reject:403 | dry-run
# Tor reads freely; it does not sign up or log in unchallenged
tor-write    | client-ip:@lists/tor-exits.txt ; method:POST ; uri~^/(login|register) | challenge pow else reject:403 | dry-run
# a rented machine on search gets a crawl rate (§4.7), not a page per millisecond
dc-search    | client-ip:@lists/datacenter.txt ; uri~^/search    | pace:6/1m else reject:429 Crawl slower | dry-run
```

A datacenter address is a signal to combine with a path and a rate, never a verdict:
those ranges also hold corporate proxies, monitors, payment callbacks and quite possibly
your own back office. And if a dry run of such a rule matches most of your traffic, the
node is behind a proxy it does not trust and sees every visitor as that proxy — fix
`front-cache.client-ip.trusted-proxies` (§5.1) before the rule acts.

Unlike any other `@file`, a missing `lists/` file is an empty list (a warning, not a
skipped rule — the plugin may not have run yet), and an empty list is fine. A file a
plugin writes starts with `# managed by plugin <id>`; a plugin never overwrites a list
without its own marker, so a list you keep by hand is safe there. A rule reload re-reads a
`lists/` file whose size or date changed.

### 4.4 A honeypot: `trap`

A honeypot is a path **no visitor is ever sent to**: a link nobody can see, to a path your
`robots.txt` forbids. A person never follows it, a search engine is told not to — so
whoever fetches it is a crawler that ignores `robots.txt` (many read it precisely to find
such paths) or a scanner walking your site. One request is enough to know.

1. **`robots.txt`** (your origin's) — and then **wait a day** before step 2: crawlers keep
   a copy of `robots.txt`, and one that has not seen the new line yet is not misbehaving.

   ```
   User-agent: *
   Disallow: /no-crawl/
   ```

2. **The bait**, in your page template — hidden from people, from screen readers and from
   the keyboard, and marked not to be followed:

   ```html
   <a href="/no-crawl/" rel="nofollow" style="display:none" aria-hidden="true" tabindex="-1">.</a>
   ```

3. **The rule**, below your exemptions (§3) — and below any `allow` rule for the crawlers
   you verify (§4.3), so a verified crawler that strays there is never counted:

   ```
   honeypot | uri~^/no-crawl/ | reject:404 Not Found | trap
   ```

The node answers the trap itself — a one-line 404, `no-store`, the origin never asked —
and `trap` does two things:

- **The log names the address you can act on.** The guard log's reason is
  `honeypot#203.0.113.7`: the address the node resolved through
  `front-cache.client-ip.trusted-proxies` (§5.1), the one a `client-ip:` rule matches. The
  line's client-IP column is best effort — the first forwarding header, whoever wrote it —
  so a scanner sending `X-Forwarded-For: <someone else>` would otherwise have you block
  someone else. Set the trusted proxies first, or every visitor is your proxy.
- **Only a visitor's request is a hit.** An `<fc:include>` of the path re-enters the engine
  with the visitor's address but is your origin's page asking, so it never matches a trap
  rule: a template that included the trap path by mistake would otherwise catch everyone
  who opened that page.

With `| dry-run` the trap observes only — the request goes to your origin as before, and the
log line still names the address (`honeypot:dry-run#203.0.113.7`).

**What happens to the address** is up to you. The rule refuses the trap and nothing else,
by design: one fetch of a hidden link is strong evidence, but a shared address (an office, a
mobile carrier's NAT) holds many people. The log line says who; the rule's **Hits** on the
console's Guard Rules screen and `frontcache_guard_actions_total{name="honeypot"}` say how
often. A plugin observing `guard.matched` events can put the address on a list for a while
(§4.3), and a rule of yours decides what a listed address gets — `reject:403`, or, gentler
for a shared address, a challenge (§4.2):

```
honeypot | uri~^/no-crawl/             | reject:404 Not Found | trap
listed   | client-ip:@lists/banned.txt | challenge pow else reject:403
```

Never point a trap at a path a real page links to visibly, and never at one your own tools
fetch (a link checker, a warmer list, an uptime monitor) — they would be the first caught.


### 4.5 Telling browsers from things that claim to be one

Most scrapers send a browser's `User-Agent` and nothing else a browser sends. A browser sends
headers a library does not bother with, on every page:

| header | sent by | absent from |
| --- | --- | --- |
| `Sec-Fetch-Mode`, `-Dest`, `-Site` | Chrome and Edge (80+), Firefox (90+), Safari (16.4+) | curl, python-requests, Go, Java, most scraping frameworks |
| `Sec-CH-UA`, `Sec-CH-UA-Platform` | Chromium-based browsers (89+), **over HTTPS only** | the same, and every non-Chromium browser |
| `Accept-Language` | every browser | many libraries |

So a request whose user agent says *Mozilla* but which sends no `Sec-Fetch-Mode`, or says
*Chrome* over HTTPS and sends no `Sec-CH-UA`, is a library wearing a browser's name.
**Classify it rather than refuse it** — declare a visitor type in `bots.conf`, then count it
before any rule acts on it:

```
@type impostor like bot

impostor-no-fetch    | request-type:toplevel ; ua~Mozilla/ ; !ua~(?i)(bot|crawl|spider|slurp|preview|monitor) ; !header:Sec-Fetch-Mode | impostor
impostor-no-hints    | request-type:toplevel ; ua~Chrome/\d ; !ua~(?i)(bot|crawl|spider|preview|monitor) ; !header:Sec-CH-UA | impostor
impostor-no-language | request-type:toplevel ; ua~Mozilla/ ; !ua~(?i)(bot|crawl|spider|preview|monitor) ; !header:Accept-Language | impostor
impostor-platform    | request-type:toplevel ; ua~Windows NT ; header:Sec-CH-UA-Platform~(?i)"(macOS|Linux|Android)" | impostor
```

- **`request-type:toplevel`** — an `<fc:include>` fragment re-enters the engine with the
  node's own headers, not the browser's; without it every fragment would be an impostor.
- **The crawler exemption** (`!ua~(?i)(bot|…)`) leaves crawlers that say what they are to
  your keyword lines; a crawler is a `bot` either way, and its user agent often contains
  `Chrome/`.
- **`impostor-no-hints` is for an HTTPS site only** — browsers send client hints only in a
  secure context — and the least certain of the four: drop it if its count surprises you.
- **`like bot`** gives an impostor the bot cache profile, which is what it is.

Then look before acting: `frontcache_visitor_requests_total{type="impostor"}` is the share of
pages the type took, and the request log's last column names it. **If the type is most of
your traffic, something in front of the node strips the headers** — a proxy or CDN that
forwards only the headers it knows — and the rules must go until it does not. When the
count looks right, a guard rule decides what an impostor gets, dry run first:

```
impostor-limit | client-type:impostor ; rate:20/1m | reject:429 Too Many Requests | dry-run
```

A scraper that copies a browser's headers passes all four; this catches the many that do
not bother. Rate limits (§5) and a honeypot (§4.4) catch others — and so does the TLS
fingerprint, below.

#### A fifth signal: the TLS fingerprint (`ja4:`, since 2.16.0)

Headers are text a client chooses. The TLS handshake mostly is not: it is built by the TLS
library the client links, so python-requests, Go, Java, Node and a headless browser each say
what they are in the ciphers, extensions and ALPN they offer — whatever their `User-Agent`
says. **JA4** (FoxIO's TLS-client fingerprint) condenses that handshake into 36 characters,
`a_b_c`: `t13d1516h2` (TLS over TCP, version 1.3, a domain in SNI, 15 ciphers, 16 extensions,
`h2` offered first), then a hash of the ciphers and a hash of the extensions. Ciphers and
extensions are sorted first, so a browser that shuffles them still has one fingerprint.

**Frontcache never computes one.** Only the hop that terminates the visitor's TLS sees the
handshake: it computes the JA4 and forwards it in a header, and the node believes that header
only from a trusted proxy, exactly as it believes `X-Forwarded-For` (§5.1):

```properties
# frontcache.properties - no default: unset, the node reads no fingerprint
front-cache.tls-fingerprint.header = X-JA4
front-cache.client-ip.trusted-proxies = 127.0.0.1/32, ::1/128
```

| in front of the node | fingerprint | how |
| --- | --- | --- |
| nginx terminates TLS | yes | nginx built with FoxIO's `ja4-nginx-module` (no distribution package carries it), and `proxy_set_header X-JA4 $http_ssl_ja4;` in every `location` — it replaces any `X-JA4` the client sent, and plain HTTP sends none. Check the variable name against your build |
| CloudFront | yes | `CloudFront-Viewer-JA4-Fingerprint`, added only by an origin request policy that names it; HTTPS viewers only |
| an AWS ALB | **no** | the ALB terminates TLS and forwards no fingerprint |
| a CDN or proxy that terminates TLS, then nginx with the module | **wrong** | nginx fingerprints the CDN — one value for every visitor |

```nginx
location / {
    proxy_set_header X-JA4 $http_ssl_ja4;   # replaces any X-JA4 the client sent
    ...
}
```

A request whose fingerprint is none of a current browser's but whose `User-Agent` names one
is the strongest cheap impostor signal there is. Classify it, and a tool you found in the
request log, the same way as above:

```
@type impostor like bot
@type tool like bot

impostor-tls | request-type:toplevel ; ua~(?i)(chrome|firefox|safari)/ ; !ua~(?i)(bot|crawl|spider|preview|monitor) ; !ja4~^[tq]13d\d{4}h[23]_ | impostor
tool         | request-type:toplevel ; ja4:@lists/ja4-tools.txt | tool
```

```
impostor-search | client-type:impostor ; uri~^/search | challenge pow else reject:403 | dry-run
tool-pace       | client-type:tool ; uri~^/(search|catalog) | pace:6/1m else reject:429 Crawl slower | dry-run
```

- **No fingerprint is no answer.** A `ja4` condition on a request without a trusted fingerprint
  — plain HTTP, a fragment, a node behind an ALB, a client that sent its own header — makes
  its rule not match, **negated or not**: `!ja4~^[tq]13d…` is "has a fingerprint, and it is
  not a browser's", never "or has none". So a terminator that stops fingerprinting switches
  these rules off rather than classifying the whole site. There is deliberately no
  `ja4:none`.
- **TLS 1.3 + SNI + `h2`/`h3` is deliberately coarse**: every current browser offers it,
  whatever its version. Matching a browser's exact stack is tighter, and breaks at its next
  release.
- **Never exempt on a fingerprint.** curl-impersonate, uTLS and a real headless browser
  produce a real browser's JA4, so an `allow` rule with a positive `ja4` condition is refused
  at load; a negated one (not a listed tool's stack) needs `| on-error=allow`, as an `ext:` one
  does (§4.3).
- **A fingerprint is a software stack, not a person**: every user of one browser version on
  one platform shares it. Challenge or pace on it; never ban it. A corporate TLS-inspecting
  proxy makes a person look like an impostor — which is why the guard rules above challenge.
- **`header:` on the fingerprint header is refused** — it would read the raw header, which a
  client reaching the node directly chooses.
- **A list under `conf/lists/` is addresses or JA4 patterns, never both** — `ja4:@lists/…`
  reads one a plugin may keep current; a list of both kinds is read as empty, with an ERROR.
- **A listed tool's stack can be counted as one client** across every address it rotates
  through: `ja4:@lists/ja4-tools.txt ; rate:60/1m key=ja4` (§5.2, since 2.16.0).

Then look before acting: `get-node-stats` (`tlsFingerprint`) and
`frontcache_tls_fingerprint_requests_total{state}` count each request's fingerprint as
`present`, `absent`, `untrusted` (sent by a peer that is not a trusted proxy — dropped) or
`malformed` (dropped), and the request log's last column is the fingerprint itself. **One
value across all your traffic means a TLS-terminating hop in front of the fingerprinting one**;
`untrusted` growing means the node is reachable around its proxy. The top values of that
column for the rows that came 300 times a minute are the fingerprints worth listing.

### 4.6 Holding a refusal: `delay:`

A refusal costs a client nothing: a scraper that is refused just gets its 403s at the speed of its
own loop. Holding the answer for a few seconds changes that for every client that **waits for an
answer before sending its next request** — most scrapers, and every crawler that slows down when a
site is slow (since 2.15.0):

```
listed      | client-ip:@lists/banned.txt                    | delay:3s..8s => reject:403
scanner     | uri~\.(php|asp|env)$                           | delay:2s..8s => reject:404
login-flood | uri~^/login\.htm$ ; method:POST ; rate:10/1m   | delay:3s => reject:429 Slow down
```

- **The duration is required**, `500ms` or `5s`, or a range `2s..8s` picked from per request.
  Use a range: a fixed hold is a fingerprint, and lets a client set its timeout just past it.
- **At most `20s`; keep it at `10s` or less.** Jetty's idle timeout and a CDN's origin timeout are
  30 s, nginx's proxy read timeout 60 s. A hold that reaches one of them becomes that proxy's 504,
  which your 5xx alarms count.
- **Only a `reject:` or a `redirect:` is held.** `delay:<d> => allow` and `delay:<d> => challenge …`
  are refused at load: an exemption has nothing to hold, and a challenge page is for the people a
  rule catches as much as for the bot — every one of them would wait. A `delay:<d>` with no answer
  is the slow lane, below.
- **Nothing else changes.** The status, body, `Cache-Control: no-store` and `Retry-After` (counted
  from when the request arrived) are what the rule sends without the delay. `dry-run` and `trap`
  work as on any rule.
- **An include is never held**, nor is a dry run: its log line's runtime column is the hold it
  *would* have applied, so you see what enforcing it costs before you switch it on.

**A held request holds no thread.** It is parked (Servlet async) and answered by one timer thread
when its time is up, so a flood of listed requests costs open connections, not the node's thread
pool. The parking lot is bounded, and **past a bound the answer is sent at once — a bound never
lets a request through**:

| Bound | Default |
| --- | --- |
| `front-cache.guard-rules.delay.max-held` — requests held on the node | `2000` |
| `front-cache.guard-rules.delay.max-held-per-client` — per client address (`trusted-proxies` decides which) | `8`, above a browser's 6 connections per host |

Each held request is also an open connection in every proxy in front of the node — two in nginx
(client and upstream). Keep `max-held` × 2 well inside nginx's `worker_connections` ×
`worker_processes`.

**In filter mode** the filter must be declared `<async-supported>true</async-supported>`, and so must
every filter in front of it; without that, a `delay:` rule answers at once and the node WARNs once per
rule. The standalone server's `web.xml` has it.

#### The slow lane: `delay:<d>` alone

With no `=>`, the request is held and then **served** — from the cache or the origin, as if the rule
were not there. It is the graduated response: an address you suspect but have not convicted still
gets its page, late, and a sequential scraper on it gets one page per hold:

```
slowed  | client-ip:@lists/slow.txt | delay:2s..4s
ai-slow | client-type:ai-crawler    | delay:1s
```

`ai-crawler` is a type `bots.conf` declares (`@type ai-crawler like bot`); `client-type:` names it, as
it names a root (§2's conditions table).

- **It answers nothing, so checking goes on past it**, as past a `dry-run` rule. A later rule may
  still answer — and then that answer is held. An `allow` rule *above* it exempts the request; one
  below it does not undo the hold.
- **A request is held once**, for the longest delay among the slow-lane rules that matched it —
  ten overlapping slow rules do not hold it ten times as long. A later `delay:<d> => reject:…` holds
  its answer for the longer of the two. A `challenge` rule's answers are never held.
- **Past a bound the request is served at once**, never refused: the slow lane is a brake on cheap
  clients, not worth refusing a person over a full parking lot.
- The request log has the request's one line, as for any served request, with the hold in its
  runtime and `<rule>:delayed` in the guard column. `trap` is refused on it (a trap answers).
- **In filter mode** the held request comes back through the filter by an `ASYNC` dispatch, so map
  `FrontCacheFilter` for it — `<dispatcher>REQUEST</dispatcher>` and `<dispatcher>ASYNC</dispatcher>`
  in its `<filter-mapping>` ([install-guide.md](install-guide.md)). Without it the node notices the
  first held request that does not come back, WARNs, and serves every later one at once. The
  standalone server needs nothing.

What a delay buys, honestly: a client that waits one answer at a time is held to about one request
per hold. A client with many connections is slowed per connection, and only up to the bounds; a
botnet rotating addresses hardly notices. Those are what `rate:` (§5), `challenge` (§4.2) and a ban
list are for.

### 4.7 An enforced crawl rate: `pace:`

A `rate:` rule with `reject:429` *polices*: a crawler over budget gets a burst of 429s and carries
on. `pace:` *shapes* (since 2.15.0): requests within the rate are served at once, requests over it
wait for their turn, and only a request whose turn is too far away is refused. It is the guard's
`Crawl-delay` that cannot be ignored — and nginx's `limit_req … burst= delay=`, with the guard's
vocabulary (`client-type:` — a root or a declared type —, address lists, `cookie-hmac:`):

```
bot-pace    | client-type:bot                                               | pace:10/1s burst=30
search-pace | uri~^/search\.htm ; client-ip:@bot-networks/cloud.txt          | pace:1/3s max-wait=10s else reject:429 Crawl slower
```

```
pace:<n>/<window> [burst=<n>] [max-wait=<d>] [bucket=<name>] [key=<key>] [else <reject:…|redirect:…>]
```

| Field | Meaning | Default |
| --- | --- | --- |
| `<n>/<window>` | the rate: one request every `window / n` per client address. The window is read as `rate:`'s (`s`, `m`, `h`, at most `1h`); the spacing is at least 1 ms | — |
| `burst=<n>` | requests that may arrive ahead of the rate without waiting | `0` |
| `max-wait=<d>` | the longest a request is held for its turn (`500ms`, `5s`, at most `20s` — the reason is §4.6's) | `10s` |
| `bucket=<name>` | rules naming the same bucket share one schedule | the rule name |
| `key=` | what a schedule is kept for: `ip` each address, `prefix` each network, `ip-ua`, `header:<name>`, `cookie:<name>`, `ja4` (beside a positive `ja4` condition) — as `rate:`'s `key=` (§5.2, since 2.16.0) | `ip` |
| `else <answer>` | what a request whose turn is past `max-wait` gets, at once — a `reject:` or a `redirect:`, never held | `reject:429 Too Many Requests` |

- **A sequential client is served at exactly the rate.** Each client address has one number, when
  its next request is due; a request arriving early waits until then. A crawler 2× over the rate waits
  a little; one 20× over reaches `max-wait` and gets the `else`. The penalty follows the client's own
  excess, with nothing to tune. A crawler that adapts to latency settles at the rate by itself.
- **A refused request takes no turn**, and its `Retry-After` is when its turn would have been — so a
  client that backs off has its turns back at once.
- **It is not terminal**: a paced request is held, then checking goes on as past the slow lane, and a
  later rule may still answer — held for the longer of its own delay and the turn. A request held by
  slow-lane and pace rules is held once, for the longest. A pace's turn is taken when the request
  reaches the rule, so put it below the `allow` rules that exempt your own traffic.
- **Past a bound** (§4.6's `max-held`, `max-held-per-client`) a paced request gets the `else`, not the
  page: a pace that let the excess through when the node is full would reward the concurrent client it
  is for. A container that cannot hold at all (filter mode without async) serves it at once and WARNs.
- **A rule paces or counts, not both**: `pace:` beside a `rate:` predicate is refused. `trap` is
  refused on it (a trap answers). An include is never paced and takes no turn.
- **`dry-run` takes turns as if enforcing** — on its own schedule (the bucket is the rule's name) — and
  holds nothing; its log line's runtime is the turn it would have waited for. A client that is not
  actually slowed runs ahead of a dry-run schedule, so a dry run overstates what enforcing refuses.
- The request log has the request's one line, with the wait in its runtime and `<rule>:paced` in the
  guard column; a request served at once does not name the rule, and a refused one reads
  `<rule>:rejected` (or `redirected`). `frontcache_guard_pace_refused_total{name}` counts the requests
  refused past `max-wait`.
- **Per node**, like `rate:`: a fleet of N nodes behind a load balancer paces a client at N times the
  rate. Divide `n` and `burst` by the node count (the portal renders it so).

The schedules are fixed slot arrays, like the rate limiter's: `front-cache.guard-rules.pace.slots`
per bucket (§9), counted against `rate-limit.max-total-slots`. They survive `reload-guard-rules`
unless the rate (`n` or the window) or the key changed. Two addresses sharing a slot do not share a schedule —
the arriving one starts from its own arrival — so undersizing lets a client wait less, never more.
`front-cache.guard-rules.delay.enabled=false` turns every pace off: served at once, never refused.

### 4.8 Weak signals in pairs: `score`

Some signals are worth something only together. A datacenter address is a person on a VPN as often as
a scraper; a missing `Accept-Language` is a privacy browser as often as a library. Refusing on either
alone locks people out, and ignoring both lets through the client that has both. A **score** says it
(since 2.16.0): `score` rules add a weight to the request's score and decide nothing, and a rule reading
`score:<name>>=<n>` decides on the sum.

```
# signals - each adds its weight to this request's score 'suspicion', and answers nothing
s-impostor | client-type:impostor                   | score suspicion +3
s-dc       | client-ip:@bot-networks/cloud.txt      | score suspicion +2
s-no-lang  | !header:Accept-Language                | score suspicion +2
s-404s     | rate:5/1m count-if=status:404          | score suspicion +2
s-pass     | cookie-hmac:fc_pass                    | score suspicion -4

# the decision - weak alone, strong in pairs
suspicious | score:suspicion>=4                     | challenge pow
```

A datacenter address alone is 2, and is served; with no `Accept-Language` too it is 4, and is
challenged. An impostor (§4.5) with either is over. A visitor who solved a challenge (`fc_pass`) is
4 lower. The score is a sum of rules you wrote — there is no model and no hidden input — and every
decision names them (below).

```
score <name> [+<n>|-<n>]        weight 1..100 either way, default +1; a bare <n> is +<n>
score:<name>>=<n>               <n> is 1..10000; negate for "below": !score:suspicion>=4
```

- **Per request.** A score is this request's alone: nothing is remembered between requests, so one
  weak signal never adds up to a refusal however often it fires. A score over a window — "how much
  suspicious traffic has this client sent" — is `rate:<n>/<window> cost=score:<name>`
  ([rate-limit-howto.md](rate-limit-howto.md) §4.14): each request adds its score instead of 1.
- **Signals above, readers below.** Rules run top to bottom, so every rule reading a score must sit
  below every rule adding to it. The parser checks: a reader with no signal above it (a misspelt name,
  usually) and a signal below a rule that already read its score are refused at load, each line on its
  own, saying which rule to move. A score nothing reads loads, with a WARN — adding the signals first
  and watching their hits is how a score is built. A file names at most 16 scores.
- **A negative weight is a discount** — give it only to evidence a client cannot forge:
  `cookie-hmac:`, a crawler verified by address. On `cookie:` or a header it is a discount any client can
  claim by sending it.
- **A signal answers nothing and says little.** It counts a hit (`get-guard-rules`, the console's Guard
  screen, `frontcache_guard_actions_total{result="scored"}`) — how often it fires, the first thing to
  look at when choosing weights — and writes no log line and fires no event: a signal fires on much of
  your normal traffic. An include and a load-time probe are scored by nobody. A signal whose condition
  fails to evaluate adds nothing (for a negative weight: no discount).
- **A decision names its signals.** When a rule reading a score matches — acting or dry-run — the
  request log's guard column names the signals that added to it, before the rule:
  `s-dc:scored,s-no-lang:scored,suspicious:challenged`. The failed-requests line's reason has the total:
  `suspicious#score:suspicion=4`. A request whose score no rule acted on names no signal, so ordinary
  lines do not grow.
- **Rolling out.** A new score: signals enforced (they decide nothing), the reader `| dry-run`, and read
  its lines. A new signal for a score already enforced: the signal `| dry-run` — it counts its hits and
  adds nothing — until its hit rate looks right.
- **`allow` rules above the signals exempt from them**, as from every rule — keep the health check and
  the management paths there (§3): a GSLB polling from a cloud range scores as a datacenter address.
  `trap` is refused on a signal, and so is holding one (`delay:<d> => score …`).
- `score:` is a guard-rules.conf condition only — `bots.conf` runs before any score exists.

### 4.9 Telling a plugin, and nothing else: `mark`

A plugin that observes the node — an alert, a ban list — hears of a guard rule only when the rule
answers a request or matches as a dry run. Some matches are worth telling and nothing else: a path
nobody should refuse, but somebody wants to watch. Before 2.16.0 the only way was a `| dry-run` rule
left on for ever, which writes a failed-requests line per match and reads, on the console's Guard
card, as a rollout nobody finished. `mark` says it plainly (since 2.16.0):

```
# a plugin hears of every request to the admin area that is not from the office
admin-outside | uri~^/admin ; !client-ip:198.51.100.0/24 | mark
```

- **It answers nothing**, so checking goes on past it, as past a `score` rule: a rule below may still
  answer the request, and an `allow` above exempts it.
- **It writes no failed-requests line.** It counts a hit (`frontcache_guard_actions_total{result="marked"}`,
  the console's hit count), the request log's guard column names it (`admin-outside:marked`), and a
  plugin listening for `guard.matched` gets one event, disposition `marked`, status 0. On a node
  where no plugin listens, nothing is built.
- **A client's own request only**: an `<fc:include>` and the node's load-time probes are marked by
  nobody, as they are scored by nobody.
- `| dry-run` on a mark makes it a dry run like any other — its failed-requests line, its event as
  `dry-run`. `trap`, a held mark (`delay:<d> => mark`) and a mark as a challenge's or pace's `else`
  are refused: there is nothing to answer, hold or fall back to.

### 4.10 A page of your own, carrying the request id: `reject:<status> @pages/<file>`

A refused person sees `403 Rejected` and your support has nothing to search for. A page of your own
can say *show this code to support* — and the code is the request id every log line of the request
starts with (§7), so the ticket can be answered (since 2.17.0):

```
# guard-rules.conf
listed     | client-ip:@lists/banned.txt   | reject:403 @pages/blocked.html
api-burst  | uri~^/api/ ; rate:60/1m       | reject:429 @pages/slow-down.json
honeypot   | uri~^/no-crawl/               | reject:404 Not Found | trap      # a trap stays plain
```

```html
<!-- conf/pages/blocked.html -->
<!doctype html>
<html lang="en"><head><meta charset="utf-8"><title>Access denied</title>
<meta name="viewport" content="width=device-width,initial-scale=1">
<style>body{font:16px/1.5 system-ui,sans-serif;max-width:36em;margin:4em auto;padding:0 1em;color:#222}
code{background:#f3f3f3;padding:.1em .3em}</style></head>
<body><h1>We could not serve this page</h1>
<p>Our protection refused this request. If you think that is a mistake, contact support and quote:</p>
<p><code>${request-id}</code> &middot; ${time}</p>
</body></html>
```

| Placeholder | Becomes |
| --- | --- |
| `${request-id}` | the request id — empty when the id is not of a safe shape (letters, digits, `.`, `_`, `-`, at most 64); every id a node makes is |
| `${time}` | the answer's time, UTC, to the second: `2026-12-18T14:03:07Z` |
| `${status}` | the rule's status |
| `${retry-after}` | the seconds `Retry-After` carries (a `rate:` rule's); empty without one |
| `${node}` | the node's `front-cache.id` — which node's log to search |

- **The file**: under `conf/pages/`, ending in `.html` / `.htm`, `.txt` or `.json` (the extension is the
  content type), UTF-8, at most **32 KiB** — keep it under 8: the page goes to everyone the rule refuses,
  floods included. Every value is escaped for the page's type. Anything else in `${…}` is left as written,
  with a WARN at load naming it.
- **Who gets it**: a person's request — a top-level request, not `HEAD`, and for an `.html` page one whose
  `Accept` names `text/html` (a browser's navigation). An `<fc:include>`, `fetch()`, `curl` and most
  scanners get `"<status> Rejected"`. A `.txt` or `.json` page goes to every top-level request: it is
  written for code. Every guard answer, page or not, carries the request id in `x-frontcache-request-id`.
- **Self-contained**: every asset the page loads is the refused client's next request, which the same rule
  refuses. Inline the CSS, use `data:` images; the load WARNs on a `src=`, `<link href=` or CSS `url(…)`
  that points at your own site. An image on another host works, and tells that host who was refused.
- **Read at load**: an edited page is served after `reload-guard-rules` (or the console's reload). The load
  logs each page — `Guard rule 'listed': page conf/pages/blocked.html: 412 bytes, placeholders request-id,
  time` — so you can see which version is live.
- **A page that cannot be read never lifts the block**: missing, empty, over 32 KiB or not UTF-8, the rule
  still refuses and answers `"<status> Rejected"`, with an ERROR at every load; `get-guard-rules` (the
  console's Guard tab) shows it in the action, `(page unreadable: … - answering in text)`. Saving a rules
  file through the console refuses a page the node cannot read.
- Anywhere a reject is written: a rule's action, a held answer (`delay:2s => reject:403 @pages/blocked.html`),
  a challenge's or a pace's `else`.
- **Not on a trap**: a honeypot's answer should look like nothing is there — a page says the scanner was
  caught. It is accepted, with a WARN.
- **Not offered**: the rule's name (the request id gives it to whoever reads the log; on the page it would
  tell the client which signal to change) and the client's address.
- **An older node** reads `@pages/blocked.html` as the text of the body and sends it as it is — upgrade the
  node before the rules file.

---

## 5. Rate limiting: how often, not what

New in **2.8.0**. One predicate, usable in any rule, alongside every condition above:

```
rate:<limit>/<window> [bucket=<name>] [scope=<toplevel|all>] [key=<key>] [count-if=<outcome>] [cost=request|origin-time]
```

It is true once **one client IP** — or, with `key=`, one network, one API key, one session — has sent
`<limit>` requests inside the current `<window>`, and for every further request until the window
rolls over. With `count-if=` it counts the client's **answers** of one kind instead, once each was
served — and is true once the client has had `<limit>` of them (§5.2, since 2.16.0).

A step-by-step walkthrough of this predicate — motivation, a worked scenario per abuse shape,
and a five-minute version you can run locally — is in
[rate-limit-howto.md](rate-limit-howto.md). This section is the reference.

| Field | Meaning | Default |
| --- | --- | --- |
| `<limit>` | requests one IP may send inside a window, integer > 0 | — |
| `<window>` | `<n>s`, `<n>m` or `<n>h`; a bare unit means 1, so `/s` is `/1s`. Max 1h | — |
| `bucket=<name>` | counter namespace; rules sharing a name share one counter | the rule name |
| `scope=` | `toplevel` counts client requests only; `all` also counts includes | `toplevel` |
| `cost=` | what a counted request adds: `request` 1; `origin-time` the milliseconds the origin spent on it, its includes summed — the limit is then a time, `500ms`, `20s` or `2m`, at most `17m28s`. Refuses `scope=all`; rules sharing a `bucket=` must share it. See §5.2 (since 2.16.0) | `request` |
| `count-if=` | count a request after it was served, by its answer: `status:<s>[,<s>…]` — codes 200–499 or a class `4xx` / `3xx` / `2xx` (a 5xx is refused) — or `miss`, a page the cache keeps for the client type and did not have. Refuses `scope=all`; rules sharing a `bucket=` must share it. See §5.2 (since 2.16.0) | every request, on arrival |
| `key=` | what is counted: `ip` each address; `prefix` each network — an IPv4 `/24`, an IPv6 `/64`; `prefix:<v4>,<v6>` other widths (IPv4 16–32, IPv6 32–128); `ip-ua` each address and User-Agent; `header:<name>` each value of a request header; `cookie:<name>` each value of a cookie; `ja4` each TLS fingerprint, only in a rule with a positive `ja4` condition (§4.5). A request without the header, cookie or fingerprint is counted by its address. The last four refuse `scope=all`. See §5.2 (since 2.16.0) | `ip` |

Both numbers live in the rule, so `reload-guard-rules` changes them without a restart.

```
# exemptions FIRST, as always - monitoring polls fast, and from one address
ping-by-ip      | uri~^/fc-ping\.jsp$            | allow
mgmt-by-ip      | uri~^/frontcache-io            | allow
fc-metrics      | uri~^/fc-metrics$              | allow
dash-stream     | uri~^/fc-dashboard\.stream     | allow

# 1. blanket per-IP brake: 100 requests per 10-second slot. Ship it dry-run and watch.
ip-flood        | rate:100/10s                   | reject:429 Too Many Requests | dry-run

# 2. tighter, on the expensive uncacheable path only
search-flood    | uri~^/search\.htm ; rate:20/10s | reject:429 Too Many Requests

# 3. credential stuffing: only POSTs to that one page feed the counter
login-flood     | uri~^/login\.htm$ ; method:POST ; rate:10/1m | reject:429 Slow down

# 4. a misbehaving crawler gets slowed, not blocked; guests never touch the counter
bot-flood       | client-type:bot ; rate:100/10s | reject:429 Crawl slower
```

Nothing else about guard rules changes. `allow` rules above are still how you exempt a
path, `| dry-run` (§6) is still how you ship one safely, the rejection still writes one
line to `frontcache-failed-requests.log` with the rule name as the reason, and the
console renders a rate rule and its hit count like any other.

### 5.1 The one thing you must configure

**`front-cache.client-ip.trusted-proxies`.** Read this before you enable a rate rule.

Frontcache never reads `X-Forwarded-For` — or any other forwarding header — from a peer
you have not declared trusted. It cannot: those headers are client-supplied, so a client
sending its own would mint itself a fresh counter on every request and defeat the limiter
completely, while passing any test that did not try it.

The consequence: with this key **empty**, the limiter keys on the socket peer — and if
something terminates TLS in front of Frontcache and proxies to `127.0.0.1:9080`, that is
`127.0.0.1` for every visitor on earth. **Your whole site would count as one client.**
Frontcache `WARN`s at startup and on every reload when a `rate:` rule is loaded and this
key is empty; it does not refuse to start, because a guard misconfiguration should degrade
to "Frontcache as usual" rather than to an outage.

```properties
# whatever actually terminates the client connection: the local nginx, your CDN's egress
# ranges, sibling Frontcache nodes
front-cache.client-ip.trusted-proxies=127.0.0.1/32,::1/128,10.0.0.0/8

# read only from a trusted peer, and walked RIGHT TO LEFT - the leftmost entry is whatever
# the client wrote; the rightmost non-trusted one is what the last proxy we trust observed
#front-cache.client-ip.header=X-Forwarded-For
```

The client-IP column of the request logs is resolved separately and is **unchanged**, so
your ELK pipeline and saved Kibana searches are untouched. The two resolutions can
legitimately disagree, which is why a rate-limit rejection logs its reason as
`<rule>#<address>` (§7): *which address was actually counted* is the first question anyone
debugging a 429 asks.

### 5.2 What the numbers mean

- **The window is a fixed slot, not a rolling period.** `100/10s` permits 100 requests in a
  slot and resets at the boundary — so up to 200 across one boundary, by construction. It
  still stops a client sending thousands per second, which is the job. If burst tolerance
  matters more than the average, shorten the window rather than lowering the limit: `20/2s`
  is the same sustained rate with a tenth of the burst.
- **The limit is per node, not per fleet.** Each node counts what it sees, in memory.
  Behind *N* edges, `100/10s` is a fleet limit of roughly `100 × N` for a client whose
  requests spread — so configure `limit ≈ fleet_target / N`, and re-check it when you
  resize the fleet. There is no shared counter, deliberately: a network hop on the request
  path of a component whose purpose is surviving the origin being down is a bad trade.
- **One address is one counter — unless the rule says `key=prefix`.** By default there is no
  subnet grouping, so a shared-NAT office is never limited because of one user behind it. The
  cost, plainly: an IPv6 client holding a `/64` can rotate addresses and evade the limit, and so
  can a rotating IPv4 pool. `key=prefix` (since 2.16.0) counts the network instead — a `/64` *is*
  one subscriber, so on IPv6 it closes the gap outright:

  ```
  ip-flood  | rate:100/10s              | reject:429 Too Many Requests
  net-flood | rate:1000/10s key=prefix  | reject:429 Too Many Requests
  ```

  An IPv4 `/24` is **not** one subscriber — it may be an office, or a mobile carrier's gateway
  with thousands of people behind it. Give `key=prefix` a second, looser rule beside the
  per-address one, as above, never instead of it. `key=prefix:<v4>,<v6>` sets other widths
  (`prefix:24,48` for a provider handing out `/48`s). Rules sharing a `bucket=` must share its
  key — a rule naming a bucket another rule counts by another key is refused at load. The
  `ratelimit.exceeded` event still names the address that crossed the limit, with the network
  beside it; the log line's `<rule>#<address>` is the address too. `delay:` and `pace:` holds
  stay bounded per address (`max-held-per-client`), whatever the key.
- **A key can be something the client sends** (since 2.16.0): `key=header:X-Api-Key` gives
  each API key one budget, whichever addresses it comes from — what an API behind a shared NAT,
  or one called from a fleet of servers, needs; `key=cookie:<name>` does the same per session;
  `key=ip-ua` gives each browser behind one address its own budget. Three things to know:
  - **The client chooses the value, so it can rotate it.** A key means something only for a
    value your origin validates — keep a per-address rule beside it, so a client inventing a
    new value per request is still counted. A client cannot spend someone else's budget unless
    it knows their value, which for an API key or a session id is the credential itself.
  - **A request without the header or the cookie** (or with an empty one) is counted by its
    address, in the same bucket — leaving the header off is never the way out of the rule.
  - **The value is never written anywhere**: not the log, the event, a metric or the console —
    it is hashed into the counter and dropped. `key=header:` on the node's TLS-fingerprint
    header is refused (write `ja4:` there). These keys count client requests only:
    `scope=all` is refused with them.
- **A key can be a TLS stack** (since 2.16.0): `key=ja4` counts each fingerprint as one
  client — a tool behind a proxy pool that rotates its address with every request, but not its
  TLS stack ([rate-limit-howto.md](rate-limit-howto.md) §4.11). **Only in a rule that names
  the stacks with a positive `ja4` condition** — refused at load otherwise: everyone on one
  browser build shares one fingerprint, so alone it would count every Chrome user as one
  client.

  ```
  tool-budget | ja4:@lists/ja4-tools.txt ; rate:60/1m key=ja4 | reject:429 Too Many Requests
  ```

  A request without a trusted fingerprint is not counted: the `ja4` condition has no answer,
  so the rule does not match (§4.5). The log line and the event name the address, as for
  every key.
- **A counter can be fed by the answer** (since 2.16.0): `count-if=status:404` counts the 404s
  a client was served, `count-if=status:401,403` its refused logins, `count-if=miss` the pages
  it made the cache fetch — a crawler defeating the cache with a random query string per URL
  ([rate-limit-howto.md](rate-limit-howto.md) §4.12):

  ```
  scanner      | rate:20/1m count-if=status:404                 | reject:403 Forbidden | trap
  cache-buster | client-type:bot ; rate:60/1m count-if=miss     | delay:2s
  ```

  The condition reads the counter when the request arrives — true once the client has had
  `<limit>` such answers in the window, so its next request is answered by the rule whatever
  it asks for — and the request is counted after it was served. **Only answers the client was
  served count**: a refusal, redirect or challenge the guard wrote (the rule's own included) and
  a fallback served while the origin fails are never counted, and a 5xx is refused at load —
  counting the origin's failures against its clients would refuse everyone in an outage. A miss
  is a page the cache keeps for the client type and did not have: a hit, a stale page served
  while it refreshes, a page dynamic for the client and a request the cache never stores are
  not. The requests already in flight when a client reaches the limit are served, so keep an
  arrival rule beside an answer rule. A `bucket=` counts one thing: rules sharing one must have
  the same `count-if=` (or none) — refused at load otherwise. Client requests only.
- **A counter can add what a request cost the origin** (since 2.16.0): `cost=origin-time` adds the
  milliseconds the origin spent on each request — its own fetch and its includes, summed; a cache
  hit adds nothing — and the limit is then a time
  ([rate-limit-howto.md](rate-limit-howto.md) §4.13):

  ```
  heavy | uri~^/search ; rate:20s/1m cost=origin-time | reject:429 Slow down
  ```

  It is counted after the request was served, as `count-if=` is, and combines with it
  (`count-if=miss cost=origin-time`). An async include, a soft refresh, a `delay:` hold and a
  fallback add nothing. The limit is at most `17m28s`; a bare number with `cost=origin-time`, and a
  time without it, are refused at load.
- **Includes do not spend a visitor's budget.** A page stitched from twelve `<fc:include>`
  fragments costs its visitor one request, not thirteen — that is what the default
  `scope=toplevel` is for. Use `scope=all` only on a node fronted by another Frontcache,
  which sees include traffic and nothing else.
- **Counts survive `reload-guard-rules`.** Editing an unrelated rule during an attack does
  not hand every attacker a fresh window. They reset on restart, and when a rule's limit,
  window or key changes.
- **`bucket` defaults to the rule name**, so a dry-run copy of a rule measures a stricter
  limit against real traffic without disturbing the live one:
  `ip-flood-tighter | rate:50/10s | reject:429 | dry-run` beside
  `ip-flood | rate:100/10s | reject:429`.

### 5.3 The 429

A rate rejection carries **`Retry-After`** — the seconds until that client's window rolls
over, which RFC 6585 expects and a well-behaved crawler acts on. All guard rejections, rate
rules or not, also carry `Cache-Control: no-store`: a cached 429 would pin a client to a
rejection long after its window ended.

### 5.4 Two rules the parser enforces

- **`rate:` is always evaluated last within its rule**, whatever order you wrote the
  conditions in. Written as `rate:5/10s ; uri~^/search`, a naive left-to-right evaluation
  would count the whole site's traffic and then report hits against a URI it never matched.
  Frontcache moves it to the end so the counter only ever sees the requests the rest of the
  condition selected.
- **It cannot be negated, and there can be only one per rule.** `!rate:` would count on the
  allowed path and read as admission control; two rate predicates AND-ed would consume both
  budgets on every request, which is not what anyone means by it. Both are refused at load
  with an explanatory error — write the rule around the over-limit case, and use `allow`
  rules above it for exemptions.
- **An include is a Frontcache's, never a client's** (since 2.17.0). A rule's `rate:` counts a
  client's own requests (`scope=toplevel`, the default) - and challenges, holds, paces, scores,
  marks and traps skip an `<fc:include>` too. A client can no longer claim to be one by sending
  `x-frontcache-request-id`: the node believes it only from a node of its chain (the edge token, its
  own token, an include proof), and otherwise serves the request as the client's. In a chain of
  nodes, set `front-cache.edge-token` on every one (security.md §5).

### 5.5 What this is not

Not a WAF, not bot management, and not a defense against a distributed botnet. Under
`100/10s`, ten thousand hosts are still permitted a hundred thousand requests per ten
seconds. It stops **one loud client** — the scraper walking your catalogue, the credential
stuffing loop, the client re-requesting an uncacheable search URL until your origin thread
pool fills. That is the traffic it exists for.

Size it with `dry-run` first (§6), always.

---

## 6. Roll a rule out safely

Append `| dry-run` and the rule watches without acting:

```
anon-analytics | uri~^/[a-z]{2}/ccc/va/ ; !cookie:hruc | redirect:302 https://www.example.com/login.htm | dry-run
```

1. Add the rule with `dry-run`, reload.
2. Watch what it *would* have caught — the console shows a hit count, and the Kibana
   dashboard has a **"Dry-run rules — what they WOULD have caught"** table with the
   client IPs and URLs behind it (§7).
3. Happy? Drop `| dry-run`, reload again.
4. Not happy? Delete the line, reload. Nothing was ever sent to a visitor.

To switch everything configured off at once — leaving the two built-ins active —
comment out the rules (or empty the file) and reload. That takes effect immediately.
The `front-cache.guard-rules.enabled=false` property does the same thing permanently,
but properties are read at startup, so it needs a restart.

## 7. See what your rules are doing

**Console** — *Guard* in the top menu (`http://<console>:7080/guard-rules`). One tab
per edge, rules in evaluation order, with a **Hits** column and an `active` / `dry-run`
badge. A rule with no hits is doing nothing; a rule you did not expect at the top
explains why a later one never fires.

**Command line** — same data, per node:

```bash
curl -H "Authorization: Bearer <your-api-key>" "http://<edge>/frontcache-io?action=get-guard-rules"
```

**Logs** — every guard action writes one line to
`FRONTCACHE_HOME/logs/frontcache-failed-requests.log`, with the rule name and the
status sent:

```
2026-08-18T10:49:14,638-0600 5606c79f … direct redirected 0 -1 "127.0.0.1/whatever.htm" "160.202.254.65" fc-us-1 guest "curl/8.7.1" "ip-access" 301
```

The second field is the **request id** — what a block page shows (§4.10) and what every guard answer
carries in `x-frontcache-request-id`. A ticket quoting one is answered by `grep <id>
frontcache-failed-requests.log` on each node; `${node}` on the page says which.

### 7.1 "Why was this visitor refused?" — `guard-lookup`

As of 2.17.0 a node remembers its own recent guard answers - every reject, redirect and challenge it sent, at once or
held, and every challenge result - and answers for a request id or an address without a shell:

```bash
curl -H "Authorization: Bearer <your-api-key>" "http://<edge>/frontcache-io?action=guard-lookup&request-id=8e1c4b0a-…"
curl -H "Authorization: Bearer <your-api-key>" "http://<edge>/frontcache-io?action=guard-lookup&address=203.0.113.7"
```

- **`entries`** - the answers: time, rule, disposition and status, host and **path without its query** (a query can
  carry a token; the log keeps the whole URL), client and visitor type, user agent, whether the block page was shown.
  By request id: the page's own answer, its includes' and its challenge results; by address: its newest 200.
- **`addresses`** - for the address asked, or each address the id's entries name, what holds it **now**:
  - `lists` - every list under `conf/lists/` holding it, with its owner (`plugin:<id>` from a plugin's first line,
    else `operator`), the rules that read the list (none: the list refuses nobody), and each entry with the comment
    line directly above it - which is where a plugin or a feeder writes why (`# until … - listed-ratelimit`);
  - `namedBy` - every guard and `bots.conf` rule whose `client-ip:` predicate names it, as written. *Named by* is not
    *matches*: the rule may need its other predicates too;
  - `buckets` - every `rate:`, `cost=score:` and `pace:` bucket, with this window's count for the address, `over`, and
    the seconds until it may pass. A bucket keyed `ip-ua` is `readable: false` (the user agent is part of the key); one
    keyed `header:`, `cookie:` or `ja4` reads the count of the requests **without** that header, cookie or fingerprint
    (`addressFallback`). Reading never counts;
  - `trustedProxy` - the address is one of `front-cache.client-ip.trusted-proxies`: an answer to it refused everyone
    behind it, and the fix is the proxy configuration (§5.1), not the rule.

**An empty `entries` is not "never refused".** The journal is in memory and bounded: two rings, one for browser
navigations (a top-level request whose `Accept` names `text/html` - the requests a person sees a block page for) and
challenge results, one for everything else, so a flood of scripted requests cannot push a person's entry out. Each
answer carries `coverage` - per ring its size, whether it has wrapped, and its oldest entry's time - and `since`, when
the node started. A ticket older than that is answered by the failed-requests log. Not journaled: a dry-run match (it
changed nothing for the visitor) and a `delay:` alone (served, only slower - the request log says `<rule>:delayed`).

| property | default | |
|---|---|---|
| `front-cache.guard-rules.journal.navigations` | `4096` | entries of the navigations ring; `0` - off |
| `front-cache.guard-rules.journal.other` | `4096` | entries of the other ring; `0` - off |

Each entry is a few hundred bytes (path and user agent are cut at 256 and 200 characters); the defaults stay under a few
MiB. Read at start. The lookup is a read of the management API like `get-guard-rules`, and its answer holds client
addresses, paths and user agents - keep the management path behind the API key.

**Older than the journal: `day=`.** With a request id, `day=<yyyy-MM-dd>` also searches that day's failed-requests log
on the node - the ticket's date, in the time zone the archives are named in (the node's, unless `%d{…, <zone>}` says
otherwise):

```bash
curl -H "Authorization: Bearer <your-api-key>" "http://<edge>/frontcache-io?action=guard-lookup&request-id=8e1c4b0a-…&day=2026-12-18"
```

The answer's **`log`** says what was read and what was found:

- `state` - `searched`; `busy` (another search was running on the node - ask again); `not-searchable`, with a `reason`.
- `files` - the day's files, oldest first: each rolled archive of the day (`.zip` and `.gz` are read; `.xz` is named
  and not read) and the active file when its first line is not after the day - after a quiet midnight it still holds
  the day before's last lines. Per file: its name, size, `scanned` (bytes, uncompressed), `complete`. No file at all is
  "the node has no log of that day" - `maxHistory` deleted it, or the node did not run.
- `scanned` / `limit` / `stopped` - a search stops at the read budget (`limit`), at 10 seconds (`time`) or at 50 lines
  (`matches`); **nothing found in a search that stopped is not "never refused"**.
- `entries` - the lines whose second column is the id, newest first, in the journal's shape: path without its query,
  user agent cut at 200. `kind` is `answer` for a guard answer, `dry-run` for a dry-run match, `failed` for a fallback
  or a failed plugin-served answer (`outcome` is its reason: `timeout`, `plugin:<id>`). The log does not say whether
  the block page was shown (`page` is false). A line's `address` is its client-IP column, or the address its reason
  names (`<rule>#<address>`, below) - the one the rules used.

Each address the lines name is explained in `addresses`, as for the journal's. **Where the files are comes from the
node's logging config, never from a parameter**: the logback appender of the logger `frontcache.failed-requests`
(looked up through an `AsyncAppender`), its `File` and its rolling policy's `FileNamePattern`. The shipped
`conf/fc-logback.xml` is searchable as it is. `not-searchable` means the config gives no day to go by: another
logging backend, no file appender on that logger, a `FixedWindowRollingPolicy`, archives rolled weekly or monthly (or
more often than hourly - daily, half-daily and hourly are read), a date in the archives' directory rather than their
name.

| property | default | |
|---|---|---|
| `front-cache.guard-rules.journal.log-scan-mib` | `512` | MiB one search may read, uncompressed; `0` - `day=` off |

One search runs at a time per node, on the management request's thread. A day of a busy site's failed-requests log
can be hundreds of MiB - the reason for the budget - and the call can take up to 10 seconds: `FrontCacheClient`'s
`guardLookup(id, null, day)` waits that long, where every other call gives up after 5 seconds.

For a **rate rule** the reason field carries the address that was counted, as
`<rule>#<address>` — `"ip-flood#203.0.113.7"` — because the limiter's resolved address
(§5.1) and the log's own client-IP column can legitimately differ, and telling them apart
is the whole of debugging a 429. A **trap** (§4.4) records its address the same way, dry-run
included (`"honeypot:dry-run#203.0.113.7"`). A Kibana pipeline aggregating on `reason` should split it
on `#` so the by-rule panels keep counting rules rather than one term per client.

As of 2.14.0 **`frontcache-requests.log` names the rules too**, in its last column, on every request they matched:
`"<rule>:<disposition>"`, comma separated when several did, `"-"` when none - `dry-run`, `allowed` (an `allow` rule
ended evaluation), `rejected`, `redirected`, `challenged`. A request a rule answered has a line there as well, so one
file shows a rule's whole catch beside the rest of the traffic: before switching a dry-run rule on, watch what it would
have caught and how each of those requests was served -

```bash
tail -f logs/frontcache-requests.log | grep -E '[",]presence-gate:'
```

An include logged by the page that pulled it reads `"-"`: the guard ran for the page.

**Metrics** — with `front-cache.metrics.export` on
([console-dashboards.md](console-dashboards.md)), every guard rule is a series, so "is this
rule firing?" and "would my new dry-run rule refuse real visitors?" can be alerted on
instead of grepped for:

```
frontcache_guard_actions_total{name="ip-flood", result="rejected"}
frontcache_guard_actions_total{name="ip-flood", result="dry-run"}
frontcache_guard_ratelimit_takeovers_total{name="ip-flood"}
```

`result` uses the log's own vocabulary — `rejected` / `redirected` / `dry-run`, plus
`allowed` for exemption rules — so a Grafana panel and a Kibana panel name the same event
with the same word. Sizing a limit before it acts is then a query:

```promql
sum(rate(frontcache_guard_actions_total{result="dry-run"}[5m])) by (name)
```

**No series is labelled by client address** — that is unbounded cardinality, and the address
belongs in the log, where retention bounds it. The one sizing signal to watch is
`frontcache_guard_ratelimit_takeovers_total` rising with traffic: it means
`front-cache.guard-rules.rate-limit.slots` is too small for the address space being seen.
Counters reset when `reload-guard-rules` rebuilds the rules, which Prometheus reads as the
counter reset it is.

**Kibana** — pull the logs into the [log-analytics example](../log-analytics)
and open the **Frontcache Rejected Requests** dashboard:

```bash
cd log-analytics
./start-fc-elk.sh
./pull-logs.sh "fc-us fc-eu"
# http://localhost:5601/app/dashboards#/view/fc-rejected
```

It breaks everything down by rule, HTTP status, node, domain, country, client IP, URL
and user agent, and separates *rejected* / *redirected* / *dry-run* / circuit-breaker
fallbacks; that example's
[README](../log-analytics/README.md) covers the setup and every parsed field.

Hit counts are in memory: they reset when the node restarts or when you reload the
rules. The logs and dashboard are the durable record.

---

## 8. When something does not work

**"My rule does nothing."** Check the console's Hits column. Zero hits means the
condition never matched — remember regexes are unanchored, so `uri~/admin` matches
`/x/admin` too, and `uri~^/admin` is usually what you want. Hits but no visible
effect means an earlier `allow` rule matched first, or the rule is still `dry-run`.

**"The rule vanished after a reload."** One bad line is skipped, not the whole file.
Look in `logs/error.log` for:

```
Skipping guard rule (guard-rules.conf:20): <what was wrong>
```

Common causes: an invalid regex, an unknown condition name, a missing action, or a
redirect status that is not a redirect.

**"Redirect target host is not allowed."** Open-redirect protection. Absolute targets
must point at a host listed in `front-cache.guard-rules.allowed-redirect-hosts` — and that
is the *only* source of allowed hosts, so **your own site is not implicitly allowed**. Add
the host, or use a relative target.

**"…redirects to a URL its own condition matches."** A redirect loop, caught at load
time. Add an `allow` exemption for the destination above the rule (as in §4).

**"Health checks started failing."** An `ip-access`-style rule without the exemptions
from §3. Frontcache warns about this at startup:

```
Guard rule 'ip-access' would redirect:301 … the GSLB health check (/fc-ping.jsp) - add an 'allow' rule for it ABOVE that rule
```

**"My rate rule refuses everybody at once."** Or: the whole site counts as one
client. `front-cache.client-ip.trusted-proxies` is empty while something proxies to
Frontcache, so every request keys on the proxy's address — §5.1. Frontcache warns about
this at startup whenever a `rate:` rule is loaded and the key is empty. Set it, restart,
and check a rejection's log reason: `ip-flood#127.0.0.1` is the symptom, a real client
address is the fix landing.

**"My rate rule was skipped at load."** `logs/error.log` names the reason. The parser
refuses a non-positive limit, an unparseable window, a window over an hour, an unknown
attribute, a negated `!rate:`, and two rate predicates in one rule (§5.4). As always the
line is skipped and the rest of the file keeps working.

**"Everything looks broken and I need it off now."** Empty `guard-rules.conf` (or
comment every line) and reload:

```bash
curl -H "Authorization: Bearer <your-api-key>" "http://<edge>/frontcache-io?action=reload-guard-rules"
```

Every configured rule stops instantly; the two built-ins stay. Use
`front-cache.guard-rules.enabled=false` for a permanent switch-off — it is read at
startup, so it applies at the next restart, not on reload. To disable **only** rate
limiting while keeping every other rule, `front-cache.guard-rules.rate-limit.enabled=false`
makes every `rate:` predicate false — the rules stay visible in the console.

A rule that throws an unexpected error is logged and ignored for that request —
Frontcache keeps serving as if the rule were not there.

---

## 9. Settings reference

In `FRONTCACHE_HOME/conf/frontcache.properties`. **These are read at startup** — a
change needs a node restart, unlike `guard-rules.conf`, which `reload-guard-rules`
re-reads live:

| Property | Default | Meaning |
| --- | --- | --- |
| `front-cache.guard-rules.enabled` | `true` | load `guard-rules.conf` at all |
| `front-cache.guard-rules.allowed-redirect-hosts` | *(empty)* | every host an absolute redirect may target (comma-separated). Nothing is allowed implicitly — not even `front-cache.default-domain` |
| `front-cache.guard-rules.bad-request.enabled` | `true` | the built-in 400 rule |
| `front-cache.max-request-uri-length` | `4096` | the built-in 414 rule; `0` or less disables it |
| `front-cache.client-ip.trusted-proxies` | *(empty)* | CIDRs whose forwarding headers are believed. **Required behind a proxy or CDN before any `rate:` rule means anything** — §5.1 |
| `front-cache.client-ip.header` | `X-Forwarded-For` | which header to read, when the peer is trusted |
| `front-cache.tls-fingerprint.header` | *(empty)* | the header the TLS terminator puts the visitor's JA4 in, believed only from a trusted proxy. Unset, the node reads no fingerprint and every `ja4` condition has no answer (§4.5) |
| `front-cache.guard-rules.rate-limit.enabled` | `true` | emergency off switch for rate limiting only; every `rate:` predicate returns false and the rules stay visible |
| `front-cache.guard-rules.rate-limit.slots` | `262144` | counter slots per bucket, 8 bytes each — 2 MB. Undersizing costs accuracy, never a wrongly refused visitor |
| `front-cache.guard-rules.rate-limit.max-total-slots` | `4194304` | ceiling across all buckets; a rule that would exceed it is skipped with an error |
| `front-cache.guard-rules.delay.max-held` | `2000` | requests `delay:` and `pace:` rules may hold on the node at once; past it the answer is sent at once, a slow-lane request served at once, and a paced one gets its `else` (§4.6, §4.7) |
| `front-cache.guard-rules.delay.max-held-per-client` | `8` | the same, per client address |
| `front-cache.guard-rules.delay.enabled` | `true` | emergency off switch for holds only; every `delay:` rule answers (or serves) at once, and every `pace:` serves at once |
| `front-cache.guard-rules.pace.slots` | `262144` | schedule slots per `pace:` bucket, 8 bytes each — 2 MB; counted against `rate-limit.max-total-slots`. Undersizing lets a client wait less, never more (§4.7) |
| `front-cache.visitor.cookie-secret` | *(empty)* | the key `cookie-hmac:` verifies with and a plugin's passes are signed with — at least 32 characters, the same on every node. Without it `cookie-hmac:` rules are skipped and `challenge` rules act as a dry run (§4.1). Read per request, so a reload is not needed — but `cookie-hmac:` rules refused for its absence load only at the next `reload-guard-rules` |
| `front-cache.visitor.cookie-secret.previous` | *(empty)* | accepted, never signed with — the overlap while a fleet rotates the secret |

Management actions (both need the `Authorization: Bearer <api-key>` header when an api key is
configured):

| Action | Purpose |
| --- | --- |
| `get-guard-rules` | list the rules this node is running, in order, with hit counts |
| `reload-guard-rules` | re-read `guard-rules.conf` without a restart (resets hit counts) |

Counters are a fixed array sized at startup, not a map keyed by client address: the key
space is attacker-chosen, so a map would be a memory-exhaustion primitive.

Guard rules work the same in both deployment modes — standalone reverse proxy and
servlet-filter — because both enter Frontcache through the same request path.
