# Frontcache — Security concepts

<img src="images/edge-how-it-works.svg" alt="Edge = Guard + Frontcache" width="820"/>

How the edge protects the site behind it. Securing the node itself — the api key, the console's sign-in,
who may call the management API — is [security.md](security.md).

## 1. What the guard is

The guard is the half of the edge that decides **what a request deserves before it costs anything**.
It runs in the request path in front of the cache, so a request it answers never reaches a cache
lookup, an origin connection or include stitching. It:

- classifies every visitor — a `bot`, a `guest`, or a type you declare — so the cache and the rules
  can treat them differently;
- matches each request against an ordered list of rules and gives it one verdict: let it through,
  refuse it, redirect it, challenge it, or slow it down;
- counts how often a client arrives, and what its requests cost, without a map an attacker can grow;
- checks evidence a client cannot forge — a signed cookie, a TLS fingerprint from a proxy you trust,
  a token only your own edge holds.

Like caching, it is language-agnostic: the rules see HTTP, not the application.

## 2. Where it sits

The guard is part of `FrontCacheEngine`, so it behaves identically in both entry modes — as a servlet
filter inside a Java app, or as a standalone reverse proxy in front of an app in any language
([cache-concept.md §2](cache-concept.md#2-the-two-entry-modes)). Every request goes through the same
steps, in this order:

1. **Classify** — `bots.conf` decides the client type (and the visitor type, §3).
2. **Guard rules** — `guard-rules.conf`, top to bottom, first match wins (§4).
3. **Plugin paths** — a request under `/fc-x/<plugin>/` is answered by that plugin: a challenge page,
   say. Being after the guard, a `rate:` rule protects it like any other path.
4. **Cache, includes, origin** — everything [cache-concept.md](cache-concept.md) describes.

The order matters twice: a rule can read the classification (`client-type:bot`), and nothing the guard
refuses is ever cached, because it never got as far as the cache.

An `<fc:include>` fragment re-enters the engine, and the guard sees it as `request-type:include`. The
actions that only make sense for a visitor — a honeypot, a challenge, a hold, a pace, a score, a mark —
leave a fragment alone: it is the origin's page asking, not the visitor. A cache warmer's own requests
skip the guard altogether.

## 3. Two files, two questions

| File | Asks | Answers |
|---|---|---|
| `bots.conf` | *who is this?* | a client type, `bot` or `guest`, and optionally a visitor type declared on one (`@type impostor like bot`) |
| `guard-rules.conf` | *what does this request get?* | one verdict per request |

Classification is **not a judgement**. The client type selects a behaviour profile — which TTL a page
is cached for, whether an include is resolved — and the guard is one consumer of it among several. A
crawler is a `bot` whether you welcome it or not; what it gets is the guard's call.

Both files share one grammar, the same conditions and the same rule format, so a condition learned in
one works in the other. `bots.conf` also still accepts bare user-agent keywords, one per line. A visitor
type is its base wherever it is not named: `client-type:guest` keeps matching a `customer` declared
`like guest`. That is what lets you add a type without revisiting every rule.

## 4. A rule

```
<name> | <condition> ; <condition> … | <action> [| dry-run]
```

All conditions must hold; `!` negates one. Rules run top to bottom after two built-ins (`uri-too-long`,
414, and `bad-request`, 400), and the **first rule that answers wins** — so exemptions (`allow`) go first.

**Conditions** read what the request *is*, or how it *behaves*:

| Kind | Conditions |
|---|---|
| what it asks for | `uri~`, `query~`, `url~`, `host~`, `host:ip`, `method:` |
| what it says it is | `header:`, `cookie:`, `ua~` / `ua-contains:`, `client-type:`, `request-type:` |
| where it comes from | `client-ip:<cidr>`, `client-ip:@lists/<file>` |
| what it can prove | `cookie-hmac:`, `ja4:` / `ja4~`, `edge-token` (§6) |
| how it behaves | `rate:` (how often, or what it costs), `score:` (how many weak signals agree) |
| what a plugin knows | `ext:<name>` — a `decide` plugin's condition (§9) |

**Actions** fall in two groups. A *verdict* answers the request and ends evaluation; a *signal* records
something and lets evaluation go on:

| Group | Action | Effect |
|---|---|---|
| verdict | `allow` | let it through — an exemption |
| verdict | `reject:<status>` | refuse it: `403`, `429`, `404` … |
| verdict | `redirect:<3xx> <target>` | send it elsewhere — a login page, the public hostname |
| verdict | `challenge <provider>` | send the visitor to a plugin's challenge page; passing it earns a signed cookie |
| verdict | `delay:<d> => reject…` | the same refusal, held first — a brake on a client that waits for each answer |
| signal | `delay:<d>` | the slow lane: hold the request, then serve it |
| signal | `pace:<n>/<window>` | an enforced rate: within it served at once, over it held for its turn — and past `max-wait` its `else` answers, a verdict |
| signal | `score <name> <weight>` | add a weight to the request's score, for a later `score:` rule |
| signal | `mark` | tell the plugins the rule matched, and nothing else |
| — | `\| trap` | a honeypot: a path no visitor is sent to, so a hit names the client |

A redirect never becomes an open redirect: an absolute target must name a host listed in
`front-cache.guard-rules.allowed-redirect-hosts`, checked again after placeholders such as `${url:enc}`
expand. The full grammar, with a recipe per feature, is
[guard-getting-started.md](guard-getting-started.md).

## 5. Whose address

Almost every protection keys on the client's address, and the address the socket reports is the
nearest proxy's — your nginx, your CDN. **`front-cache.client-ip.trusted-proxies` is the one setting
the guard needs** behind anything: forwarding headers are believed only from those peers, walked right
to left, so a client cannot put an address of its choosing in `X-Forwarded-For` and land inside an
exemption. Leave it empty behind a proxy and the whole site counts as one client; the node warns at
startup when a `rate:` rule is loaded without it.

What a counter counts by is `key=`: the address (default), its network (`prefix` — an IPv4 `/24`, an
IPv6 `/64`, for a client rotating addresses), or something the client presents — an API key header, a
session cookie, its TLS fingerprint. A key's value goes into a hash and nowhere else, never into a log
or an event. [rate-limit-howto.md](rate-limit-howto.md) walks through each.

## 6. Evidence a client cannot forge

A header or a cookie's presence is a claim. Four conditions read evidence instead:

| Condition | The evidence | Set up with |
|---|---|---|
| `cookie-hmac:<name>` | a cookie value signed with the node's secret, unexpired, optionally bound to the visitor's address or user agent | `front-cache.visitor.cookie-secret` (≥ 32 characters, the same on every node; the origin can sign the same format) |
| `challenge` → `cookie-hmac:` | the pass a challenge plugin signs once the visitor solved its page | the secret, plus a plugin that offers the provider |
| `ja4:` / `ja4~` | the visitor's TLS fingerprint, computed by the hop that terminated TLS | `front-cache.tls-fingerprint.header`, believed from a trusted proxy only |
| `edge-token` | a secret only your own edges send, so a second-layer node can tell its edge from a client that skipped it | `front-cache.edge-token`, the same on every node of the chain |

Each one fails closed: **no evidence is no answer, in both polarities**. A request with no fingerprint
matches neither `ja4:…` nor `!ja4:…`; a node with no cookie secret refuses `cookie-hmac:` rules at load
rather than treat every cookie as invalid and challenge everyone forever; a challenge nobody can pass is
never issued — with no provider the rule acts as a dry run, or as its `else`.

## 7. What it will not do to you

The guard faces traffic an attacker chooses, so its design is mostly about what it refuses to become:

- **Not a memory sink.** Counters and pace schedules are fixed arrays sized at startup
  (`front-cache.guard-rules.rate-limit.slots`), never a map keyed by address. Undersizing costs
  accuracy, never a wrongly refused visitor.
- **Not a thread sink.** A held request (`delay:`, `pace:`) holds no thread: it waits in Servlet async
  and one timer releases it. Past a bound (`delay.max-held`, and `max-held-per-client` per address) the
  answer is sent at once — **a bound never turns into an allow**.
- **Not an outage.** A rule that throws is logged and ignored for that request; a bad line in the file
  is skipped with the rest kept; a plugin with no answer makes its rule not match, never match by
  accident. Every off switch (`guard-rules.enabled`, `rate-limit.enabled`, `delay.enabled`) is a
  property, and emptying the file with a reload is the instant one.
- **Not an oracle.** The response trace header any client can request never names the rules a request
  matched.

## 8. Configuration lives in `FRONTCACHE_HOME`

The same home as the cache ([cache-concept.md §7](cache-concept.md#7-configuration-lives-in-frontcache_home)):

| File | Owns | Live reload |
|---|---|---|
| `conf/guard-rules.conf` | the rules | `action=reload-guard-rules` |
| `conf/bots.conf` | classification and visitor types | `action=reload-bots` |
| `conf/lists/*.txt` | address and JA4 lists a rule names with `@lists/…`; a plugin may keep one current | a plugin's write at once; a hand edit at the next `reload-guard-rules` |
| `conf/frontcache.properties` | trusted proxies, the cookie secret, the TLS-fingerprint header, the edge token, bounds and off switches | restart |

Both rule files ship with nothing active, so installing Frontcache changes nothing until you decide it
should. The console edits them too (*Configs → Guard Configs / Bot Configs*), and refuses a file with
any line the node would skip.

## 9. Rolling a rule out

Every rule can be appended `| dry-run`: it is evaluated and logged, and the request is left alone. Add
it dry, watch what it *would* have caught, then drop the flag and reload. The request log names every
rule a request matched, with its disposition — `dry-run`, `allowed`, `rejected`, `redirected`,
`challenged` — so one file shows a rule's catch beside how those requests were otherwise served.

`mark` is the quieter sibling: a rule that only tells observing plugins, writing no failed-requests line,
for a signal you want to watch for good.

**Plugins** extend the guard without touching the engine: an *observe* plugin hears its events (a rule
matched, a client crossed a rate), a *serve* plugin answers under `/fc-x/` (a challenge page), a
*decide* plugin offers an `ext:` condition (a country, a reputation), and a *manage* plugin keeps a
`lists/` file current. None of them runs on the request path except a `decide` plugin, which is held to
a time budget and switched off when it misses it. The template and examples are in
[eternita/edge-plugins](https://github.com/eternita/edge-plugins).

## 10. Observability

| Where | What it says |
|---|---|
| console, *Guard Rules* | the rules each edge parsed, in evaluation order, with a hit count — a zero means shadowed or never matched |
| console, realtime Guard card | arrivals and what became of them: passed, plugin, rejected, challenged, slowed |
| `logs/frontcache-failed-requests.log` | one line per request a rule answered, with the rule name and status; a rate rule or trap adds the counted address (`ip-flood#203.0.113.7`) |
| `logs/frontcache-requests.log` | the rules each request matched, in its last-but-one column, and its visitor type |
| `/fc-metrics` | `frontcache_guard_requests_total{outcome}`, `frontcache_guard_actions_total{name,result}`, `frontcache_visitor_requests_total{type}` — never labelled by address |

The [log-analytics example](../log-analytics) indexes the logs into Elasticsearch + Kibana, with a
*Rejected Requests* dashboard and a table of what dry-run rules would have caught;
[console-dashboards.md](console-dashboards.md) covers the console and the metrics.

---

### Where to go next

- Write the first rules, one recipe per feature: [guard-getting-started.md](guard-getting-started.md)
- Stop one loud client: [rate-limit-howto.md](rate-limit-howto.md)
- Find the network behind a misbehaving crawler: [search-cidr-howto.md](search-cidr-howto.md)
- Lock down the node itself — api key, console, management API: [security.md](security.md)
- See it work: [Edge Supply](https://github.com/eternita/edge-examples/tree/main/shop), whose tutorial has
  chapters on bots and visitor types

---

Caching: [cache-concept.md](cache-concept.md) ·
Topologies: [deployment-usecases.md](deployment-usecases.md) ·
Install: [install-guide.md](install-guide.md) ·
Licensing: <https://www.eternita.co/frontcache.html>
