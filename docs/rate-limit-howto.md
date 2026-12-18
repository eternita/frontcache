# Rate limiting one loud client — a how-to

A walk from "we are being hammered by one address" to a rule that stops it, with the
request-by-request behaviour of each rule spelled out, and a five-minute version you can run
on your laptop (§5).

Per-IP rate limiting shipped in **2.8.0** and everything here is current as of 2.10.0. It is a
single condition — `rate:100/10s` — usable in any guard rule, so nothing else about guard
rules changes. [guard-getting-started.md](guard-getting-started.md) is the reference for the
rest of the grammar; this page is the tutorial for this one predicate.

---

## 1. Why you would want this

A cache is a very good answer to *many people asking for the same thing*. It is no answer at
all to *one client asking too fast*, and the three shapes below are what is usually left after
the cache is working:

- **The scraper walking the catalogue.** 200 requests per second through every product page.
  Each one is a legitimate URL, so the cache serves most of them — but it is still your
  bandwidth, your threads, and your cache being churned by one client who is not going to buy
  anything. When it walks pages nobody else has requested, it is also a cache miss and an
  origin render every time.
- **The uncacheable path.** `/search?q=…` has a different query on every request, so every
  request is a unique cache key, a miss, and an origin call. One client in a loop here fills
  the origin thread pool while the rest of the site is served from cache and looks fine —
  right up until it isn't.
- **The credential-stuffing loop.** Thousands of POSTs to `/login.htm`. Every one of them is
  an origin round trip, a database lookup, and a failed login your application has to handle.

All three are *one address behaving unlike a person*. Nothing about the request tells you
that — the URI is valid, the method is valid, the user agent may well be a real browser
string. The only distinguishing feature is **how often it arrives**, which is exactly what the
`rate:` condition measures.

**Why at the edge.** The rule runs in the guard pipeline, which is **before the cache and
before the origin**. A refused request costs a hash and an array read: no cache lookup, no
origin connection, no include stitching, no log pipeline noise beyond one line. That is the
whole point of doing it here rather than in the application — by the time your app can say
"too fast", it has already paid for the request.

**What you get, stated honestly.** This stops *one loud client*. It is not a WAF, and against
ten thousand hosts a `100/10s` limit still permits a hundred thousand requests every ten
seconds. §9 is the full list of what it cannot do — read it before you rely on it for
anything.

---

## 2. The rule, in thirty seconds

```
ip-flood | rate:100/10s | reject:429 Too Many Requests | dry-run
```

`<name> | <condition> | <action> [| dry-run]`, like every guard rule. The new part is the
condition:

```
rate:<limit>/<window> [bucket=<name>] [scope=<toplevel|all>] [key=<key>] [count-if=<outcome>] [cost=request|origin-time|score:<name>]
```

| Field | Meaning | Default |
| --- | --- | --- |
| `<limit>` | requests one IP may send inside a window | — |
| `<window>` | `<n>s`, `<n>m`, `<n>h`; a bare unit means 1, so `/s` is `/1s`. Max `1h` | — |
| `bucket=<name>` | counter namespace — rules naming the same bucket share one counter | the rule name |
| `scope=` | `toplevel` counts client requests only; `all` also counts `<fc:include>` fragments | `toplevel` |
| `key=` | what one counter is: an address, a network, a header's value… (§4.9–§4.11) | `ip` |
| `count-if=` | count a request by **its answer**, after it was served: `status:<codes>` or `miss` (§4.12) | every request, on arrival |
| `cost=` | what a counted request adds: `request` 1, `origin-time` the milliseconds the origin spent on it — the limit is then a time, `20s/1m` (§4.13) — or `score:<name>` the request's score, a sum of weighted signals (§4.14) | `request` |

It is true on the request that would be the **`limit`+1-th** inside the current window, and on
every further request until the window rolls over. The window is a fixed slot on a grid, not a
rolling period: the count resets at the boundary (§4.7).

Both numbers live in the rule, so changing a limit is an edit plus
`action=reload-guard-rules` — no restart.

---

## 3. Setup, step by step

### Step 1 — tell Frontcache whose address to believe (do this first)

**This is the one step that is silent when you get it wrong**, and getting it wrong takes the
site down with the first rule you enable.

Frontcache never reads `X-Forwarded-For` — or any other forwarding header — from a peer you
have not declared trusted. It cannot: those headers are client-supplied, so a client sending
its own would mint a fresh counter on every request and defeat the limiter completely, while
passing any test that did not try it.

So with no trusted proxies configured, the limiter keys on the **socket peer**. If anything
sits in front of Frontcache — nginx, a CDN, a load balancer, a sibling Frontcache node — that
peer is the proxy, and **every visitor on earth counts as one client**.

In `FRONTCACHE_HOME/conf/frontcache.properties`:

```properties
# whatever actually terminates the client connection: the local nginx, your CDN's egress
# ranges, sibling Frontcache nodes. Comma-separated CIDRs.
front-cache.client-ip.trusted-proxies=127.0.0.1/32,::1/128,10.0.0.0/8

# read only from a trusted peer, and walked RIGHT TO LEFT - the leftmost entry is whatever
# the client wrote; the rightmost non-trusted one is what the last proxy we trust observed
#front-cache.client-ip.header=X-Forwarded-For
```

**Properties are read at startup**, so this one needs a node restart — unlike the rules
themselves. Frontcache logs a `WARN` at startup and on every reload when a `rate:` rule is
loaded while this key is empty; it warns rather than refuses, because a guard misconfiguration
should degrade to "Frontcache as usual", not to an outage.

The one case where empty is correct is a node clients connect to **directly** — which is what
the laptop walkthrough in §5 uses.

This does not touch the client-IP column of your request logs: that is resolved separately and
is unchanged, so your ELK pipeline and saved Kibana searches are untouched. The two can
legitimately disagree, which is why a rate rejection records the address it actually counted
(§6).

### Step 2 — exempt your own infrastructure

Your health check, your console, your metrics scrape and your cache replication all address
the node from a handful of addresses, as fast as they like. Put the exemptions **above** the
rate rules, as always — an `allow` that matches first stops evaluation, so an exempt path never
touches a counter at all:

```
ping-by-ip      | uri~^/fc-ping\.jsp$        | allow
mgmt-by-ip      | uri~^/frontcache-io        | allow
fc-metrics      | uri~^/fc-metrics$          | allow
fc-dashboard    | uri~^/fc-dashboard\.stream | allow
hystrix-stream  | uri~^/hystrix\.stream      | allow
```

### Step 3 — add the rule, in dry-run

```
ip-flood | rate:100/10s | reject:429 Too Many Requests | dry-run
```

A dry-run rule is evaluated and logged, and **it does count** — that is the whole point, since
dry-run is how you size a limit before it refuses anybody.

### Step 4 — reload, no restart

```bash
curl -H "Authorization: Bearer YOUR_API_KEY" "http://<edge>/frontcache-io?action=reload-guard-rules"
```

### Step 5 — read what it would have caught

Wait a day of real traffic, then look at the dry-run hits (§6) and answer one question: *how
many real visitors would this have refused?* Size the limit from that number, not from
intuition (§7).

### Step 6 — let it act

Drop `| dry-run`, reload again. Rollback is the same edit in reverse — comment the line out and
reload; it takes effect immediately, and the counters of any rule you left alone keep their
counts.

---

## 4. Scenarios

### 4.1 The blanket brake — a scraper walking the catalogue

```
ip-flood | rate:100/10s | reject:429 Too Many Requests
```

One client at `203.0.113.7`, 10-second slots. `t` is the start of a slot:

| Time | What arrives | Count in this slot | What Frontcache does |
| --- | --- | --- | --- |
| `t+0.0s` … `t+6.1s` | requests 1–100 | 100 | served normally — cache hit, cache miss, whatever it would have been |
| `t+6.2s` | request 101 | 101 | **429**, `Retry-After: 4`, `Cache-Control: no-store` |
| `t+6.3s` … `t+9.9s` | 400 more | 501 | **429** each — none reaches cache or origin |
| `t+10.0s` | the slot rolls over | back to 0 | — |
| `t+10.1s` | next request | 1 | served normally |

`Retry-After` is the seconds left in the slot (at `t+6.2s` of a 10 s slot: 4), so a
well-behaved client backs off exactly as long as it needs to and no longer.

**The limit applies to what actually passes through this node.** Guard rules run before the
cache, so a request served from cache counts too — and if your CSS, JS and images are proxied
through Frontcache, one page view can be thirty requests. Size for the traffic the node sees,
not for page views (§7).

### 4.2 The expensive path that can never be cached

Limit the path that hurts, and leave the rest of the site alone:

```
search-flood | uri~^/search ; rate:20/10s | reject:429 Too Many Requests
```

The same visitor, browsing and searching in one session:

| # | Request | Matches `uri~^/search`? | `search-flood` count | Result |
| --- | --- | --- | --- | --- |
| 1 | `GET /en/catalog/shoes.htm` | no | 0 | 200 — the counter is never touched |
| 2 | `GET /search?q=boot` | yes | 1 | 200 |
| … | 19 more searches | yes | 20 | 200 |
| 22 | `GET /search?q=boots+10` | yes | 21 | **429**, `Retry-After` |
| 23 | `GET /en/catalog/boots.htm` | no | 21 | 200 — browsing still works |

This is the shape to reach for first: **a tight limit on one expensive path is safer than a
loose limit on everything**, because the blast radius of getting the number wrong is one
feature, not the site.

The ordering inside the condition is not something you have to think about: whatever order you
write it in, Frontcache evaluates `rate:` **last** in its rule, so the counter is only ever fed
by requests the rest of the condition already selected.

### 4.3 Credential stuffing on the login form

```
login-flood | uri~^/login\.htm$ ; method:POST ; rate:10/1m | reject:429 Slow down
```

| # | Request | Counted? | Result |
| --- | --- | --- | --- |
| 1 | `GET /login.htm` | no — the method does not match | 200, the form renders |
| 2–11 | `POST /login.htm` ×10 | yes | 200, your app answers each one |
| 12 | `POST /login.htm` | yes | **429**, `Retry-After` up to 60 |
| 13 | `GET /login.htm` | no | 200 — a real person can still load the page |

Ten attempts a minute is generous for a human and hopeless for a stuffing script. Two things
worth knowing before you tighten it further: an office behind one NAT address shares the
budget, and Frontcache never reads a cookie's *value*, so this cannot be scoped per account —
it is per address, and only per address. If your login answers a wrong password with a 401 or
403, count those instead and leave successful logins alone (§4.12).

### 4.4 The crawler you want to slow down, not block

```
bot-flood | client-type:bot ; rate:100/10s | reject:429 Crawl slower
```

`client-type` comes from your `bots.conf` classification, so a guest's request fails the first
condition and never reaches the counter — bots and humans are not sharing a budget here.

Send **429 with `Retry-After`**, not 403: 429 is the status a well-behaved crawler acts on by
slowing down, and it does not signal "this page is gone". Remember that a big search engine
crawls from many addresses, so a per-IP limit slows one crawler thread rather than the crawl.

A crawler that does not honour `Retry-After` carries on after a burst of 429s. Holding the 429
makes it wait whether it reads the header or not (2.15.0,
[guard-getting-started.md §4.6](guard-getting-started.md)):

```
bot-flood | client-type:bot ; rate:100/10s | delay:2s..5s => reject:429 Crawl slower
```

A sequential crawler over the limit now gets one refusal every few seconds instead of hundreds,
and a crawler that adapts to latency slows itself down. `Retry-After` is unchanged — still counted
from when the request arrived.

Or slow every bot down without refusing any: `delay:<d>` alone holds the request and then serves it
(2.15.0, the slow lane), so a sequential crawler is served one page per hold:

```
bot-slow | client-type:bot | delay:1s..2s
```

It counts nothing, so it is not a rate — a crawler with many connections is slowed per connection,
and past `front-cache.guard-rules.delay.max-held-per-client` (8) its extra requests are served at
once. Keep a `rate:` rule below it for the crawler that does not wait.

Or give bots a rate they cannot exceed: `pace:` serves a request within the rate at once, holds one
over it until its turn, and refuses only a request whose turn is too far away (2.15.0,
[guard-getting-started.md §4.7](guard-getting-started.md)):

```
bot-pace | client-type:bot | pace:10/1s burst=30 max-wait=10s
```

A sequential crawler is served at exactly 10 pages a second, a polite one never waits, and a
crawler 20× over the rate gets 429s with `Retry-After` at its next turn — the shaping that
`reject:429 Crawl slower` was trying to do. Replace the `rate:` rule with it rather than stacking
the two: a rule may not hold both.

### 4.5 One budget shared across several paths

Two expensive endpoints, one combined allowance — a client cannot dodge the limit by
alternating between them:

```
search-flood  | uri~^/search  ; rate:30/10s bucket=expensive | reject:429 Too Many Requests
suggest-flood | uri~^/suggest ; rate:30/10s bucket=expensive | reject:429 Too Many Requests
```

| # | Request | Rule that matches | `expensive` count | Result |
| --- | --- | --- | --- | --- |
| 1–15 | `/search?q=…` | `search-flood` | 15 | 200 |
| 16–30 | `/suggest?q=…` | `suggest-flood` | 30 | 200 |
| 31 | `/search?q=…` | `search-flood` | 31 | **429** |
| 32 | `/suggest?q=…` | `suggest-flood` | 32 | **429** — the budget was already spent |

Without `bucket=`, each rule would get its own counter named after itself, and the client would
have 30 + 30.

**Every rule naming one bucket must declare the same limit and window.** They are one counter
array, sized once; a second rule asking for different numbers rebuilds it — the last one loaded
wins and the counts reset each time the rules load. The same holds for `key=` (§4.9), and that
one is checked: a rule counting a bucket by another key than the first rule naming it is refused
at load.

### 4.6 Enforce one limit while measuring a tighter one

You are running `100/10s` and suspect `50/10s` would be safe. Measure it against real traffic
without refusing anybody:

```
ip-flood-tighter | rate:50/10s  | reject:429 Too Many Requests | dry-run
ip-flood         | rate:100/10s | reject:429 Too Many Requests
```

Two counters, because `bucket` defaults to the rule name — the tighter rule measures, the live
rule enforces, and neither disturbs the other.

**Order matters here.** A dry-run rule logs and lets evaluation continue; a live rule that
matches stops it. With the dry-run rule *below* the live one, every request the live rule
refused would never reach it, and its measurement would be short exactly where it matters. Put
dry-run rules **above** the rules that act.

Read the two hit counts side by side (§6), and if the tighter rule's hits are all attackers,
swap the limits over.

### 4.7 Burst or sustained: choosing the window

`100/10s` and `20/2s` are the *same* sustained rate — 10 req/s — and behave completely
differently:

| What the client does in 10 s | `rate:100/10s` | `rate:20/2s` |
| --- | --- | --- |
| 10 req/s, evenly spread | all 100 pass | all pass — 20 per slot |
| 50 requests in the first 200 ms, then idle | all 50 pass | 20 pass, 30 refused |
| 300 requests as fast as it can | 100 pass, 200 refused | ~20 per 2 s slot pass, the rest refused |

A browser opening several tabs bursts; a scraper sustains. **If a client that bursts hard but
averages low should pass, keep the longer window. If it should not, shorten the window rather
than lowering the limit** — `20/2s` keeps the average and cuts the burst tolerance to a tenth.

**The boundary effect, stated plainly.** The window is a fixed slot, so a client can send
`limit` requests just before a boundary and `limit` more just after:

```
slot A                     | slot B
… 100 requests at t+9.9s   | 100 requests at t+10.1s   -> 200 requests in 200 ms, all allowed
```

That is inherent to counting per slot, and it is the price of the counter being two small
numbers per client. It still stops a client sending thousands per second, which is the job.

### 4.8 A node that only sees include traffic

By default `scope=toplevel`: a `<fc:include>` fragment re-entering the engine is **not**
counted. That is what you want almost always — a page stitched from twelve fragments costs its
visitor one request, not thirteen, so a page's budget does not depend on how it happens to be
built.

The exception is an inner node in a `browser → Frontcache edge → Frontcache filter` topology
(use case #3 in [deployment-usecases.md](deployment-usecases.md)), which may see fragment
traffic and nothing else:

```
inner-flood | rate:200/10s scope=all | reject:429 Too Many Requests
```

On that node, list the sibling edge in `front-cache.client-ip.trusted-proxies` — a Frontcache
node passes the original visitor's address on, and it is honoured only from a trusted peer, so
without it every fragment counts against the sibling's own address instead of the visitor's.

### 4.9 A client rotating addresses: count the network

A client holding an IPv6 `/64` — a normal residential or cloud allocation — owns eighteen
quintillion addresses and can send every request from a new one. Counted per address, it is
never counted twice (§9). Since 2.16.0 a rule can count the network instead, with `key=prefix`:
an IPv4 `/24`, an IPv6 `/64`.

```
ip-flood  | rate:100/10s             | reject:429 Too Many Requests
net-flood | rate:1000/10s key=prefix | reject:429 Too Many Requests
```

| # | Request from | `ip-flood` count | `net-flood` count (`2001:db8:5:6::/64`) | Result |
| --- | --- | --- | --- | --- |
| 1 | `2001:db8:5:6::1` | 1 | 1 | 200 |
| 2 | `2001:db8:5:6::2` | 1 | 2 | 200 |
| … | a new address each time | 1 | … | 200 |
| 1000 | `2001:db8:5:6::3e8` | 1 | 1000 | 200 |
| 1001 | `2001:db8:5:6::3e9` | 1 | 1001 | **429** |
| 1002 | `2001:db8:5:7::1` | 1 | 1 (another `/64`) | 200 |

**Keep the per-address rule, and make the network's looser.** On IPv6 a `/64` is one subscriber,
so the second rule could be as tight as the first. On IPv4 a `/24` is not: an office, a
university or a mobile carrier's gateway puts hundreds of people behind one network, and a `/24`
limit as tight as the per-address one refuses all of them because of one. A looser network
rule beside the per-address one stops the rotator without touching them — and ships `dry-run`
first, like every rule (§3, step 3), so the dry run shows which networks it would have caught.

**Other widths**: `key=prefix:<v4>,<v6>` — `prefix:24,48` for a provider that hands out `/48`s,
`prefix:16,64` for a much wider IPv4 brake. IPv4 takes 16 to 32 bits, IPv6 32 to 128.

What else to know:

- **`pace:` takes the same key** — `pace:2/1s key=prefix` gives a network one schedule.
- **The 429 and the log line are as for an address rule**: `Retry-After` is the network's window,
  and the log's `<rule>#<address>` names the address of the request that was refused, not the
  network (§6).
- **A plugin is told both**: the `ratelimit.exceeded` event's `clientKey` is the address that
  crossed the limit, `keyKind` is `prefix` and `keyNetwork` the network, as CIDR.
- **Changing a rule's key resets its counts** at the next `reload-guard-rules`, as changing its
  limit or window does.
- **The holds stay per address**: `delay:` and `pace:` are bounded per client address by
  `max-held-per-client`, whatever the rule counts by.

### 4.10 One budget per API key, per session, per browser

Counting by address is wrong in two opposite ways for some traffic. An API called from a
customer's fleet of servers comes from many addresses with one key; an office or a mobile
carrier puts many people behind one address. Since 2.16.0 a rule can count by something the
client sends:

```
api-budget   | uri~^/api/ ; rate:1000/1h key=header:X-Api-Key | reject:429 Too Many Requests
api-per-ip   | uri~^/api/ ; rate:3000/1h                       | reject:429 Too Many Requests
cart-session | uri~^/cart ; rate:30/1m key=cookie:JSESSIONID    | reject:429 Too Many Requests
nat-friendly | client-type:nohuman ; rate:3/10m key=ip-ua       | challenge presence
```

| # | Request | `X-Api-Key` | `api-budget` count | Result |
| --- | --- | --- | --- | --- |
| 1–1000 | from 40 servers of one customer | `k-acme` | 1000 | 200 |
| 1001 | from a 41st | `k-acme` | 1001 | **429** |
| 1002 | from the same server | `k-globex` | 1 | 200 — another key's budget |
| 1003 | without the header | — | the address's count | 200, until the address has sent 1000 |

- **`key=header:<name>`** counts each value of the header; the name is case-insensitive, the
  value exact. **`key=cookie:<name>`** each value of the cookie (the first sent under the name;
  the name is case-sensitive). **`key=ip-ua`** each address and User-Agent together.
- **A request without the value** — no header, an empty one, no cookie — is counted **by its
  address**, in the same bucket. Leaving the header off is never the way out of the rule.
- **The client chooses the value, so it can rotate it.** A new API key per request is a new
  counter per request. A key is worth counting by only when your origin validates it — refused
  keys then fail at the origin — and the per-address rule beside it (`api-per-ip` above) still
  counts the client that invents keys. A client cannot spend another's budget without knowing
  their value, i.e. their credential. A User-Agent is anyone's to choose: `ip-ua` is for being
  fair to people behind one address, never as the only rule.
- **The value is never written down.** It is hashed into the counter and nothing else: the log
  line still reads `<rule>#<address>`, the `ratelimit.exceeded` event names the address with
  `keyKind` `header` / `cookie` / `ip-ua`, and no metric is labelled by it. The console and
  `get-guard-rules` show the rule as written — the header's name, never a value.
- **Client requests only**: these keys refuse `scope=all` — an include re-enters the engine with
  a copy of its page's request, which is not something a counter should depend on.
- **Per node**, like every limit: behind *N* nodes divide the limit by *N* (§5.2 of the guard
  reference).

### 4.11 A tool rotating through a proxy pool: count its TLS stack

A scraper behind a residential proxy pool sends each request from an address in another network,
so neither `key=ip` nor `key=prefix` counts it twice. What does not change from request to request
is its TLS stack — the JA4 fingerprint your TLS terminator forwards (guard reference §4.5). Since
2.16.0 a rule can count by it, with `key=ja4`, **for the stacks the rule's own `ja4` predicate
names**:

```
# conf/lists/ja4-tools.txt - the stacks of tools you found in the request log, one pattern per line
tool-budget | ja4:@lists/ja4-tools.txt ; rate:60/1m key=ja4 | reject:429 Too Many Requests
old-tls     | ja4:t12* ; uri~^/api/ ; rate:300/1m key=ja4    | reject:429 Too Many Requests
```

| # | Request from | JA4 | `tool-budget` count | Result |
| --- | --- | --- | --- | --- |
| 1–60 | 60 addresses in 60 networks | a listed tool's | 60 | 200 |
| 61 | a 61st | the same | 61 | **429** |
| 62 | the same address | another listed tool's | 1 | 200 — another stack's budget |
| 63 | anyone | a browser's (not listed) | — | 200 — the rule does not match |

- **Only beside a positive `ja4` predicate** — `ja4:<pattern>`, `ja4:@<list>` or `ja4~<regex>`;
  a rule with `key=ja4` and none is refused at load. Everyone on one browser build shares one
  fingerprint, so `key=ja4` alone would count a site's Chrome users as one client. Name the
  stacks precisely: `ja4~^t13d` names every current browser, and would count them all as one.
- **A request without a trusted fingerprint is not counted** — the rule's `ja4` predicate has no
  answer, so the rule does not match (guard reference §4.5): a plain-HTTP request, an include, a
  node whose terminator does not fingerprint, and a client that sent the header itself to a node
  that does not trust it as a proxy.
- **The 429, the log line and the event are as for an address rule**: the log's
  `<rule>#<address>` and the `ratelimit.exceeded` event's `clientKey` name the address of the
  request that crossed the limit, `keyKind` is `ja4`. The fingerprint is in the rule, not in them.
- **Client requests only**: `scope=all` is refused, as for §4.10's keys.
- **`pace:` takes it too** — `ja4:@lists/ja4-tools.txt | pace:1/1s key=ja4` gives a listed stack one
  schedule across every address it uses; the holds stay bounded per address.
- **A tool can change its stack** — curl-impersonate and uTLS exist to present a browser's. The
  key counts a tool that does not bother; keep the per-address rules beside it.

### 4.12 Count what the answer was: 404 walks, refused logins, cache-busting

Every counter above is fed by a request **arriving**. Some clients are told apart only by what
they were **answered**: a scanner walking `/wp-admin`, `/.env`, `/backup.zip` collects 404s; a
stuffing script collects 401s; a crawler appending a random query string to every URL turns
every cached page into a cache miss. Since 2.16.0 a rule can count those answers instead:

```
scanner      | rate:20/1m count-if=status:404                                   | reject:403 Forbidden | trap
stuffing     | uri~^/login ; method:POST ; rate:10/10m count-if=status:401,403  | challenge turnstile
cache-buster | client-type:bot ; rate:60/1m count-if=miss                       | delay:2s
```

| # | Request | Answer | `scanner` count | Result |
| --- | --- | --- | --- | --- |
| 1–50 | pages that exist | 200 | 0 | 200 — a 200 is never counted |
| 51–70 | 20 paths that do not | 404 | 20 | 404, from your origin |
| 71 | `GET /` | — | 20 | **403** — refused whatever it asks for, until the window ends |

- **`count-if=status:<s>[,<s>…]`** — codes from 200 to 499, or a class: `4xx`, `3xx`, `2xx`.
  A **5xx is refused** at load: counting the origin's failures against its clients would refuse
  everyone during an outage. **`count-if=miss`** — the cache was asked for a page it keeps for
  this client type, and did not have it. A hit, a stale page served while it refreshes, and a
  page that is dynamic for the client (`maxage=0`, or cached for bots only) are never misses; a
  request that is never cached (a POST) is never one either.
- **The limit is the answers a client may have**, and the request after them is refused,
  whatever it would have been — `rate:20/1m count-if=status:404` lets a scanner have 20 404s.
  The predicate reads the counter when the request arrives; the request is counted once it was
  served.
- **Only answers the client was served count.** A refusal, redirect or challenge the guard wrote
  — this rule's own `reject:403` included — is never counted, so a refusal never extends itself.
  A fallback served while the origin fails is not counted either: that is not the client's answer.
- **A client that hangs up after the headers is still counted.**
- **The counter lags by what is in flight.** Requests already on their way when the client
  reaches the limit are served: a scanner with 50 connections open can have up to ~70 404s on a
  `20/1m` rule. Keep an arrival rule (§4.1) beside an answer rule — it caps the rate, the answer
  rule catches the client whose answers give it away.
- **A bucket counts one thing**: rules sharing `bucket=` must have the same `count-if=` (or none);
  a mismatch is refused at load, naming both rules. Changing a rule's `count-if=` resets its
  counts.
- **Client requests only** — `scope=all` is refused.
- **The rest is as for any rate rule**: `key=` applies (`count-if=status:401 key=prefix`), the
  log line reads `<rule>#<address>`, the 429 carries `Retry-After`, `dry-run` counts and refuses
  nothing, and the `ratelimit.exceeded` event names the address whose answer took it over the
  limit, with `counts` = `status` or `miss` — published after that answer was served.
- **Per node**, like every limit (§5.2 of the guard reference): a node counts the answers it
  served.

### 4.13 Charge by what a request costs the origin

A request counter treats a cached page and a ten-second search alike. Since 2.16.0 a rule can
add up what each request **cost the origin** instead, and the limit is then a time:

```
heavy         | uri~^/search ; rate:20s/1m cost=origin-time          | reject:429 Slow down
bot-budget    | client-type:bot ; rate:2m/10m cost=origin-time        | delay:2s
miss-budget   | client-type:bot ; rate:30s/1m count-if=miss cost=origin-time | reject:429 Slow down
```

| # | Request | Origin time | `heavy` total | Result |
| --- | --- | --- | --- | --- |
| 1–100 | searches served from the cache | 0 | 0 | 200 — a hit costs the origin nothing |
| 101–108 | searches that reach the origin, 2.5 s each | 20 s | 20 s | 200 |
| 109 | any search | — | 20 s | **429** until the minute ends |

- **The limit is written as a time**: `500ms`, `20s`, `2m` — at most `17m28s` (the counter counts
  milliseconds in 20 bits). A bare number with `cost=origin-time` is refused (`20` would be 20 ms),
  and so is a time without it.
- **Origin time is summed over everything the client waited for**: the page's own fetch and every
  include fetched for it — four includes taking 2 s each, in parallel, cost 8 s. A cache hit adds
  nothing; an origin call under a millisecond adds 1 ms. An async include (the client does not
  wait for it) and a soft refresh (background work any visitor would have caused) add nothing, and
  neither does the time a `delay:` held the request.
- **It is the command latency** the realtime monitor shows. Standalone, a request passed through to
  the origin (a POST, a dynamic URL) is timed to the origin's response headers; in filter mode, the
  application's whole run behind the filter.
- **With `count-if=`** only the matching answers' time is added: `count-if=miss cost=origin-time`
  is what a client's misses cost.
- **Everything else is as §4.12**: counted after the request was served, so the request after the
  limit is refused and the requests in flight are served; a fallback adds nothing (an origin timing
  out is not the client's cost); a client that hangs up is charged what it cost; client requests
  only; one kind of amount per `bucket=`. The `ratelimit.exceeded` event says `counts` =
  `origin-time`, and its `limit` is then milliseconds.

### 4.14 Count how suspicious a client's traffic is: `cost=score:`

A guard **score** (since 2.16.0, [guard-getting-started.md](guard-getting-started.md) §4.8) is
the sum of the weights of the `score` rules a request matched — signals that decide nothing on
their own. `score:<name>>=<n>` decides on one request's score. `cost=score:<name>` asks the slower
question: how much suspicious traffic has this client sent? Each request adds its score instead of 1:

```
s-impostor | client-type:impostor                 | score suspicion +3
s-dc       | client-ip:@lists/datacenter.txt      | score suspicion +2
s-no-lang  | !header:Accept-Language              | score suspicion +2

pair       | score:suspicion>=4                                     | challenge pow
suspicious | score:suspicion>=2 ; rate:40/10m cost=score:suspicion   | challenge pow
```

| # | Request (one client, on a datacenter address) | Score | `suspicious` total | Result |
| --- | --- | --- | --- | --- |
| 1–20 | pages, each with `Accept-Language` | 2 | 40 | 200 — under `pair`'s 4, and at the window's 40 |
| 21 | a page | 2 | 42 | **challenged** until the ten minutes end |
| 22 | a page with no `Accept-Language` | 4 | — | **challenged** by `pair`, on its own |

- **It counts on arrival**, like a plain `rate:` — the score is known when the request reaches the
  rule, because the parser keeps every `score` rule above every rule reading its score (a reader
  above one, or of a score nothing above it adds to, is refused at load). Over is **above** the
  limit, as for requests: 40 allowed, the request taking the total past 40 refused.
- **A request that scored nothing adds nothing** — and writes nothing to the counter, so it never
  takes another client's slot. A client over its window has every request refused until the window
  ends, as with any `rate:` — the ones that scored nothing too. To refuse only its suspicious
  requests, put `score:<name>>=<n>` before the `rate:` in the condition, as `suspicious` does: a
  request below the threshold never reaches the counter.
- **This is where one weak signal can add up** — a datacenter address browsing (2 a page) reaches
  40 on its 21st page in ten minutes. That is the question this form asks; when a signal must never
  act alone, read it only through `score:<name>>=<n>`, or start the window's condition with a
  threshold no single signal reaches.
- **`key=` works as everywhere**: `key=prefix` sums a network's score. `count-if=` is refused beside
  it (a score is known on arrival, not after the answer), and so is `scope=all` (only a client's own
  requests are scored). One counting form per `bucket=`.
- **It explains the request, not the total**: the refusal's request-log line names the signals that
  scored *this* request (`s-dc:scored,suspicious:challenged`) and its failed-requests reason the
  request's score (`suspicious#203.0.113.7#score:suspicion=2`) — the counter keeps a sum, not who
  added to it. `ratelimit.exceeded` says `counts` = `score`, and its `limit` is a score total.
- **Size it in dry-run** like any limit: the signals enforced (they decide nothing), the window
  `| dry-run`, and its lines show what it would have refused. Per node, like every limit: divide by
  the node count behind a load balancer.

---

## 5. Try it on your laptop in five minutes

The [Edge Supply](https://github.com/eternita/edge-examples/tree/main/shop) demo store is a standalone node in front
of a small shop, and it ships with a rate rule already in its
[`guard-rules.conf`](https://github.com/eternita/edge-examples/blob/main/shop/frontcache/conf/guard-rules.conf). It
needs only **Docker**.

**1.** The rule:

```
search-flood   | uri~^/search$ ; rate:10/1m | reject:429 Too many searches
```

It is scoped to one URI, the one that costs the origin most: search is never cached, and the store's origin takes
800 ms over each one. An unscoped rule would count every page and fragment your browser asks for as well.

**2.** Start it:

```bash
git clone https://github.com/eternita/edge-examples.git
cd edge-examples/shop && docker compose up -d --wait
```

**3.** Spend the budget:

```bash
for i in $(seq 1 12); do curl -s -o /dev/null -w "%{http_code} " 'http://localhost:8080/search?q=hammer'; done; echo
```

```
200 200 200 200 200 200 200 200 200 200 429 429
```

If you see an eleventh `200`, your burst straddled a slot boundary and the count reset mid-loop (§4.7): run it again.

**4.** Look at the refusal:

```bash
curl -sD - -o /dev/null 'http://localhost:8080/search?q=hammer' | grep -iE "^HTTP/|retry-after|cache-control"
```

```
HTTP/1.1 429 Too Many Requests
Cache-Control: no-store, no-cache, max-age=0, must-revalidate
Retry-After: 34
```

`Retry-After` is whatever is left of the slot, so it counts down as you repeat the command.
`no-store` is on every guard response: a cached 429 would pin a client to a rejection long
after its window ended.

**5.** See whom the edge counted, in the failed-requests log (§6):

```bash
docker compose exec edge grep search-flood /opt/frontcache-server/FRONTCACHE_HOME/logs/frontcache-failed-requests.log | tail -1
```

The reason column reads `search-flood#<address>`, and the address is not yours: it is the Docker host's side of the
container network (`192.168.65.1` on Docker Desktop), which is the socket peer the edge saw. That is the right answer
here, because the store trusts `X-Forwarded-For` only from its stand-in CDN's range, and your `curl` is not in it.
Behind a real proxy with `trusted-proxies` empty, the same column names the proxy for every visitor, which is the
first thing §8 tells you to look for.

**6.** Notice what did *not* happen. The search page pulls in the greeting, the cart badge and the product cards with
`<fc:include>`, so each of those ten page views was several passes through the engine, and the client was charged
one each time. Otherwise the budget would have run out after two or three pages. That is `scope=toplevel` doing its
job. The origin's own counters agree: `curl -s http://localhost:8000/origin/stats` shows `"GET /search": 10`.

**7.** Change the rule and pick it up without a restart, as on any standalone node (§3, step 4): edit
`shop/frontcache/conf/guard-rules.conf`, then

```bash
curl -s -H 'Authorization: Bearer CHANGE_ME' 'http://localhost:8080/frontcache-io?action=reload-guard-rules'
```

The reply says the hit counters were reset: those are the rules' Hits. The rate counters survive a reload, so a
tighter limit applies at once to what the current slot has already counted.

The store's tutorial takes this further:
[chapter 13](https://github.com/eternita/edge-examples/blob/main/shop/tutorial/13-one-loud-client.md) runs a search
flood beside ten shoppers from a traffic simulator, first with the edge trusting no proxy, so every shopper is
refused with the flood, and then through the CDN. Chapter 14 does the same for sign-ins.

---

## 6. What you see when it fires

**The client** gets `429`, a plain-text body of whatever you wrote after the status
(`Too Many Requests`), `Retry-After`, and `Cache-Control: no-store`.

**The log** — one line per action in `FRONTCACHE_HOME/logs/frontcache-failed-requests.log`:

```
2026-09-20T11:02:41,118-0600 9f3c1a20 www.example.com GET error toplevel direct rejected 0 -1 "www.example.com/search?q=boots" "203.0.113.7" fc-us-1 guest "python-requests/2.32" "search-flood#203.0.113.7" 429
```

The reason field is `<rule>#<address>` — **the address the limiter actually counted**. It is
recorded because the limiter's resolution (trusted proxies only) and the log's own client-IP
column can legitimately differ, and "which address was counted?" is the first question anyone
debugging a 429 asks. For a `key=prefix` rule (§4.9) it is the address of the refused request,
inside the network that was counted. A dry-run match writes the same line shape with the reason
`search-flood:dry-run`, disposition `dry-run` and status `0`; there the address to read is the
log's client-IP column.

**The console** — *Configs → Guard Rules* (`http://<console>:7080/guard-rules`) lists the rules
in evaluation order with the condition as written and a **Hits** column. For a rate rule, hits
are requests refused (or, for a dry-run rule, requests that would have been).

**Metrics**, with `front-cache.metrics.export` on
([console-dashboards.md](console-dashboards.md)):

```
frontcache_guard_actions_total{name="ip-flood", result="rejected"}
frontcache_guard_actions_total{name="ip-flood-tighter", result="dry-run"}
frontcache_guard_ratelimit_takeovers_total{name="ip-flood"}
```

`result` uses the log's own vocabulary — `rejected` / `redirected` / `dry-run` / `allowed` — so
a Grafana panel and a Kibana panel name the same event with the same word. Sizing a limit
before it acts is then a query:

```promql
sum(rate(frontcache_guard_actions_total{result="dry-run"}[5m])) by (name)
```

**No series is labelled by client address** — that is unbounded cardinality. Per-address detail
lives in the log, where retention bounds it.

**Kibana** — a rate rejection is a `rejected` disposition like any other, so it lands in the
**Frontcache Rejected Requests** dashboard of the
[log-analytics example](../log-analytics) with no pipeline change. One thing to adjust
there: a panel aggregating on `reason` will split one rate rule into one term per client
address, so split `reason` on `#` and keep the address as its own field.

---

## 7. Sizing the limit

1. **Measure, don't guess.** Run the rule in dry-run for a day and look at the hit count and
   the addresses behind it. The question is never "is 100 a good number", it is "how many real
   visitors would 100 have refused".
2. **Count requests through the node, not page views.** Includes do not count, but if assets
   are proxied through Frontcache, every one of them does.
3. **Leave headroom for bursts.** A browser opening tabs, a prefetching client, and a
   single-page app warming its data all arrive in a clump. Pick the window with §4.7 in mind.
4. **The limit is per node, not per fleet.** Each node counts what it sees, in memory. Behind
   *N* edges, `100/10s` is a fleet limit of roughly `100 × N` for a client whose requests
   spread — so configure `limit ≈ fleet_target / N`, **and re-check it when you resize the
   fleet**: halving the fleet doubles each client's effective allowance. There is no shared
   counter, deliberately — a network hop on the request path of a component whose purpose is
   surviving the origin being down is a bad trade.
5. **Watch the takeover counter.** Counters live in a fixed array per bucket
   (`front-cache.guard-rules.rate-limit.slots`, 262144 slots ≈ 2 MB by default), not a map
   keyed by client address — the key space is attacker-chosen, so a map would be a
   memory-exhaustion primitive. Two addresses landing in one slot make the arriving one take it
   over and **start a fresh count**, so undersizing costs accuracy, never a wrongly refused
   visitor. `frontcache_guard_ratelimit_takeovers_total` climbing with traffic is the signal to
   raise `slots`.
6. **Counters survive a reload.** Editing an unrelated rule during an attack does not hand
   every attacker a fresh window. They reset on restart, and when a bucket's own limit or
   window changes.

---

## 8. When something does not work

| Symptom | Cause | Fix |
| --- | --- | --- |
| Everyone is refused at once; log reason reads `ip-flood#127.0.0.1` | `front-cache.client-ip.trusted-proxies` is empty while something proxies to Frontcache, so the whole site keys on the proxy | Set it and restart (§3, step 1). Frontcache also `WARN`s about this at startup and on reload |
| The rule never fires | An `allow` rule above it matched first, the condition never matched (regexes are unanchored — `uri~/admin` also matches `/x/admin`), or it is still `dry-run` | Check the Hits column in the console; a rule with hits but no effect is dry-run or shadowed |
| The rule vanished after a reload | One bad line is skipped, the rest of the file keeps working | `logs/error.log`: `Skipping guard rule (guard-rules.conf:NN): …`. The parser refuses a non-positive limit, an unparseable window, a window over 1h, an unknown attribute, a negated `!rate:`, and two `rate:` predicates in one rule |
| Real visitors are being refused | The limit is too low for the burst your traffic actually has | Re-measure with a dry-run twin (§4.6), or keep the rate and lengthen the window (§4.7) |
| Hit counts reset unexpectedly | A restart, or a change to that bucket's limit or window | Expected. Prometheus reads it as the counter reset it is |
| Two rules share a bucket and the counts keep resetting | They declare different limits or windows | Make them identical (§4.5) |
| `frontcache_guard_ratelimit_takeovers_total` keeps climbing | The slot array is too small for the address space | Raise `front-cache.guard-rules.rate-limit.slots` (restart) |
| Need it off **now** | — | Comment the rule out and `action=reload-guard-rules` — instant. `front-cache.guard-rules.rate-limit.enabled=false` disables every `rate:` predicate while leaving other guard rules working, but it is a property, so it applies at the next restart |

Settings reference — all the properties, with defaults, are in
[guard-getting-started.md §9](guard-getting-started.md). The short version: **rules reload,
properties need a restart**.

---

## 9. What this does not do

Read this before you rely on it. The gap between "we have rate limiting" and what a per-IP
limiter actually buys is where people get hurt.

- **Distributed attacks.** Ten thousand hosts under a `100/10s` limit are permitted 100 000
  requests per 10 s. This stops one loud client, not a botnet.
- **Address rotation across networks.** By default one address is one counter, with no subnet
  grouping — so a shared-NAT office is never limited because of one user behind it. A client
  rotating inside its own network — an IPv6 `/64` above all — is counted once by a rule with
  `key=prefix` (§4.9, since 2.16.0), which closes the IPv6 half of what used to be the largest
  known gap. What remains: a rotating proxy pool spread over many unrelated networks is still
  many clients, each under the limit — unless its TLS stack is one a rule names, which
  `key=ja4` counts as one client (§4.11) — and a `/24` limit loose enough for an office lets a
  rotator inside it through.
- **Slow, expensive requests.** One query per second that each cost the origin two seconds is
  invisible to a request *counter*. That is a concurrency limit, and it is what the circuit
  breakers in [resilience-command-flow.md](resilience-command-flow.md) are for. What a counter
  *can* see since 2.16.0 is the answer and its cost: a client collecting 404s, refused logins or
  cache misses is counted by them (§4.12), and one whose requests are expensive by the origin time
  they took (§4.13) — a few requests late: the requests already in flight when it reaches the
  limit are served. Many slow requests at once from one client are still not limited until they
  finish.
- **Telling a bot from a person.** A counter counts; it does not judge. A score (§4.14) adds up
  signals you chose — a datacenter address, a missing header, a browser's name without a browser's
  headers — and is as good as they are: a scraper sending a real browser's headers from a home
  address scores nothing.
- **Bursts across a window boundary.** Up to `2 × limit` in a short span, by construction
  (§4.7).
- **Anything content-based** — injection, payload inspection, credential validity. Not a WAF.
- **Layer 3/4 floods.** They never reach a servlet.

Every failure path fails **open**: an address that cannot be resolved is not metered, counter
contention under-counts rather than refuses, and a predicate that throws is logged and treated
as no-match. A rate limiter that fails closed converts its own bug into the outage it exists to
prevent.

---

Guard rules in general: [guard-getting-started.md](guard-getting-started.md) ·
How a request flows: [cache-concept.md](cache-concept.md) ·
Topologies: [deployment-usecases.md](deployment-usecases.md) ·
Metrics and dashboards: [console-dashboards.md](console-dashboards.md) ·
Logs into Kibana: [log-analytics](../log-analytics)
