# Frontcache — Security

Notes on what protects what. Current as of **2.17.0**.

The model is small, and worth stating plainly because two of its three parts are weaker than
their names suggest:

| | What it is | What it actually gives you |
| --- | --- | --- |
| `front-cache.api-key` | a shared secret on management requests | **the access control.** This is the one that decides *who may* |
| `conf/management-keys.conf` (2.17.0) | named keys, each with scopes, stored as hashes | *what* each caller may do - the CMS invalidates, Prometheus scrapes, neither writes config |
| `front-cache.management.port` | **removed in 2.9.0** | nothing — it was a routing hint, never a boundary; see below |
| the console | the UI for all of it | **no authentication of its own** |

Three management surfaces exist, and as of 2.9.0 they are protected alike. The management API
(`/frontcache-io`), the dashboard stream (`/fc-dashboard.stream`, `/hystrix.stream`) and the
Prometheus scrape (`/fc-metrics`) all require the api key. There is nothing else in front of
them — the management port that used to be described here is gone (§2).

---

## 1. The keys

```properties
front-cache.api-key=CHANGE_ME        # guards the management API - the "master" key, every scope
```

Callers send a key as a header:

```sh
curl -H "Authorization: Bearer YOUR_API_KEY" \
  "http://<edge>/frontcache-io?action=get-cache-state"
```

- **It ships as the literal `CHANGE_ME`.** So does `front-cache.default-domain`. Editing both is
  step one of any install. A node whose key is a published sample (`CHANGE_ME`, the bundled
  `your-key-1234-5678-90000`, the console's `default-api-key`) logs an **ERROR** at startup as of
  2.17.0; a later release refuses it (as *keyed and matching nothing* - never as un-keyed).
- **A node with no key at all is OPEN.** No `front-cache.api-key` and no `conf/management-keys.conf`
  is the one state in which the management API, `/fc-metrics` (not the dashboard stream) answer
  anyone - the historical default, kept so an upgrade does not refuse traffic. The node **WARNs at
  startup** (2.17.0). This is the single most important line on this page: an unset key is not "no
  management API", it is "an unauthenticated one". Even then it refuses `set-config`, `put-to-cache`
  (2.17.0: it stores what visitors are served) and plugins' writes.
- Comparison is constant-time, and **every comparison is made** - against the api key, its
  previous value and every named key - before the answer is assembled, so which key matched is not
  discoverable by timing.
- A wrong or missing key on the dashboard stream or `/fc-metrics` is a **401**; on `/frontcache-io`
  an `ERROR` answer ("Access denied") with HTTP 200. An edge the console cannot reach is a **502**.

### Named, scoped keys (2.17.0)

`conf/management-keys.conf` adds keys beside the api key, each with a **name**, **scopes** and the
**SHA-256 of its secret** - never the secret:

```
# name     | scopes                                   | the secret's hash | options
cms        | invalidate                               | sha256:9f2c…e1
prometheus | metrics                                  | sha256:41aa…07
console    | read, invalidate, cache, config, plugins | sha256:c3d0…5b    | previous=sha256:77e1…90 until=2027-01-05
contractor | read                                     | sha256:0b6f…d2    | expires=2027-02-01
mcp-ops    | read                                     | sha256:5e17…c8
```

Make a key with no tool of ours, and put only the second line's hash in the file:

```bash
KEY="fck_$(openssl rand -hex 32)"; echo "$KEY"; printf %s "$KEY" | sha256sum
```

(`java -cp frontcache-core-<version>.jar org.frontcache.management.MakeManagementKey cms invalidate`
does the same where there is no `openssl`.) **A named key's secret is generated, never chosen**:
the file holds a plain SHA-256, and the hash of a guessable value is guessable.

| scope | admits |
| --- | --- |
| *(any valid key)* | `ping`, an unknown action, `help`, `get-key-info` |
| `metrics` | `/fc-metrics` |
| `read` | `/fc-metrics`; the dashboard stream; every `get-*`, `guard-lookup`, the cache's content, `get-management-keys`; reaching a plugin's action |
| `invalidate` | `invalidate` with a filter other than `*` |
| `cache` | `invalidate` (any filter), `purge`, `put-to-cache`, `patch`, `dump-keys`, `backup-index` |
| `config` | `set-config`, `reload` and every `reload-*` |
| `plugins` | a plugin's writes (its `isAuthorizedToWrite`) |
| `all` | everything the table names - `front-cache.api-key` is `master`, which also reaches an action no row names |

- **An AI agent gets a key of its own, with the scope `read`** (`mcp-ops` above) - through the
  [MCP server](mcp.md) or with a shell. Whoever can run commands can read the key it was given, so what holds an agent
  back is the node refusing the key, not the program between them. Add `invalidate` or `config` when you want it to
  change something; never `cache`, `all` or the api key.
- **A key without `config` is never shown a plugin's secret** (2.17.0). A plugin's config file holds webhook URLs,
  passwords and signing keys, and `get-plugin-config` answers by the key, not by what the caller asks:

  | the caller | asks nothing | `redacted=true` | `redacted=false` |
  | --- | --- | --- | --- |
  | the api key, or a key with `config` | the file | masked | the file |
  | a key without `config` | **masked** | masked | **masked** |
  | anyone, on a node with no key | **masked** | masked | **masked** |

  Masked is `"<fc-redacted>"` in place of each setting the plugin's manifest declares secret; a value that is only
  `${?VARIABLE}` stays, as the variable's name is no secret. A plugin whose manifest does not say, and a file that cannot
  be masked with certainty, is refused rather than shown. **In comments the masking is best effort** - do not keep an old
  webhook in one, or read the file with `comments=drop`. A setting whose *name* is misspelt is not a declared one, and is
  shown.
- **The rule files are masked on request**: `redacted=true` on `get-guard-config` and the other four hides the value of a
  `header:<name>~<regex>` whose header is a credential (`Authorization`, `Cookie`, a name with `auth`, `token`, `secret`,
  `key`, `password` or `signature`), the password and credential parameters of a redirect or fallback URL, and what
  looks like a secret in a comment. Without the parameter a `read` key reads them as they are. For a secret between two
  Frontcaches use `edge-token`, which is in no rule file.
- **A masked view is never written**: `set-config` refuses any content holding `<fc-redacted>`.
- **A scope refusal** is `responseStatus=ERROR` with `denied=scope`, `keyName` and `requiredScope`
  (HTTP 200) on `/frontcache-io`, and a **403** on `/fc-metrics` and the stream. A wrong or expired
  key is a wrong key - the answer above, unchanged; the node's log names an expired key.
- **The file's existence keys the node**, whatever it parses to: a typo in it cannot open a node
  with no api key. It is **read whole or refused whole** (an unknown scope, a malformed hash, a
  duplicate name or hash - one secret is one key, the api key's included - a `previous` without
  `until`, a 33rd key). Refused at startup, no named key works; refused later, the keys already
  loaded stay. No message or response quotes a hash or a secret.
- **Revoking needs no call**: the node looks at the file (size and time) on the management path at
  most every 5 seconds and applies a change; `reload-management-keys` reads it now and says what it
  accepted or why it refused it.
- **Rotation**: put the new hash in, the old one as `previous=<hash> until=<a week on>`, ship the
  file, move the callers, and watch `get-management-keys`' `previousLastUsed` (the node also WARNs
  once when a previous secret is used, naming the key and the caller). Remove `previous`, or let
  `until` end it. A leaked key is the same edit without `previous`. `front-cache.api-key.previous`
  does the same for the api key - accepted only beside a current one, and each step a rolling
  restart, which is the reason to move remote callers onto named keys.
- **The file is safe to read and never writable through the API** - not in `set-config`, and no
  plugin may name it as its config. Whoever writes the node's `conf/` writes it.
- What the node reports: `get-key-info` (the caller's own key), `get-management-keys` (every key's
  name, scopes, ends, last use and an 8-hex fingerprint; the file's state and SHA-256), a line per
  state-changing call and per refusal on the logger `org.frontcache.management`, the plugin events
  `management.called` / `management.denied`, and `frontcache_management_requests_total{key, result}`.

`front-cache.api-key` itself stays a cleartext property: the node's own scripts read it from the
file they can already read, and whoever can read `conf/` can edit the rule files directly. What the
hashed file protects is every other place a key travels. A node may drop the api key altogether
once its keys file has a key with `all` - the file keeps it keyed.

## 2. There is no management port — removed in 2.9.0

`front-cache.management.port` **no longer exists.** If your `frontcache.properties` still sets it,
the property is simply ignored; nothing fails, and nothing it used to do is missing, because it
never did what its name suggested.

It compared `request.getServerPort()`, which the Servlet spec derives from the **Host header** — so
it reported the port the caller *addressed*, not the socket the connection arrived on. Anyone who
could reach any connector could send `Host: whatever:443` and satisfy it. It was a routing hint a
caller could satisfy at will, and never an access control.

**The api key is the only access control.** Confining management traffic to one connector is the
reverse proxy's job, not the application's: terminate TLS upstream, and route `/frontcache-io`,
`/fc-dashboard.stream` and `/fc-metrics` only from where you intend them to be reachable. A node
with no api key set has nothing enforcing anything, and says so once at startup.

`/fc-metrics` sits behind the same port rule. A scrape endpoint is unauthenticated by
convention, so at 2.7 the connector is its only control — keep it internal, and if you run guard
rules, allow it (Frontcache warns at startup when a rule would block it).

## 3. The console

- **No authentication of its own, and it can invalidate cache across your whole fleet.** Keep it
  on loopback (`-p 127.0.0.1:7080:7080`), on an internal network, behind an ssh tunnel, or behind
  an authenticating proxy. Never public.
- Its `apiKey` must match each node's `front-cache.api-key`, so the console holds a credential
  for every node it watches. Treat `conf/frontcache-console.conf` as a secret.
- **2.7 closed a real hole in the stream proxy.** It used to fetch whatever URL was passed in its
  `origin` parameter — *and attach your api key to the request*. A crafted `origin` could
  therefore aim an authenticated request at a host of the caller's choosing. It now refuses
  anything not in `frontcache.console.urls` (or added via the Edges page) and appends the stream
  path itself. If you scripted against `/resources/hystrix/proxy.stream`, it is now
  `/fc-dashboard-proxy.stream` and takes an edge URL.
- The refusal is logged at `WARN` — which means nothing if you carried a 2.6
  `conf/fc-logback.xml` over, because the shipped file filtered stdout at `ERROR`. Change the
  `STDOUT` appender threshold to `WARN` or you will not see it.

## 4. Invalidation — the blast radius

Anything holding the api key can empty the cache. That is the point of the key - and, as of 2.17.0,
the reason not to hand it out: **give the origin app and the CMS an `invalidate` key** (§1). It
invalidates a path or a tag, and nothing more: not `filter=*` or `purge` (they need `cache`), not
`put-to-cache`, not a config write. Its compromise is an invalidation storm, tag by tag, each one
logged with the key's name - never a rewritten `guard-rules.conf` or a planted page.

```java
new FrontCacheAgent("http://fc-host:9080", apiKey).removeFromCache("product-42");
cluster.removeFromCache("product-42");   // fans out to every node
```

- **`filter=*` empties the whole node**, replicated entries included. There is no confirmation
  step; it is one HTTP call.
- Cluster invalidation fans the `invalidate` action out to every node, so **one key is one
  fleet-wide blast radius** - make it the smallest key that does the job. The cluster deliberately shares a key so invalidation lines up
  everywhere — that convenience and the blast radius are the same property.
- Origin apps embed `frontcache-agent`, so the key lives in application config wherever that runs.
  It is a deploy-time secret, not a build-time constant.
- An unrecognized action returns a **ping** response rather than an error (version negotiation),
  so a typo'd action name fails quietly rather than loudly.

## 5. Guard rules — rejecting traffic before cache or origin

[guard-rules.conf](guard-getting-started.md) answers requests before they touch the cache or
your origin, which makes it the cheapest place to shed abuse. Two security-relevant details:

- **Open-redirect protection.** An absolute `redirect:` target must have its host listed in
  `front-cache.guard-rules.allowed-redirect-hosts`, and **nothing is allowed implicitly** — not
  even `front-cache.default-domain`. A rule naming an unlisted host is refused at load.
- **Do not lock yourself out.** An `ip-access`-style rule must exempt `/fc-ping.jsp`,
  `/frontcache-io`, and both dashboard-stream paths, or you redirect your own health checks,
  agents, console and replication. Frontcache warns at startup when it spots this.
- **A held answer is bounded, and holds no thread.** `delay:<d> => reject:…` (2.15.0) parks the
  request in Servlet async rather than sleeping a container thread, so a flood of held requests
  costs connections, not the thread pool. At most `front-cache.guard-rules.delay.max-held` (2000)
  are held on a node and `…max-held-per-client` (8) per address; past either the answer is sent at
  once — never the page. A hold is at most 20 s, under the 30 s timeouts in front of a node. The
  slow lane, `delay:<d>` alone, holds a request it then serves, within the same bounds; past one it
  is served at once (it refuses nobody, so there is nothing to fail closed to), and the guard is not
  run a second time when it is served. A `pace:` rule holds a request for its turn within the same
  bounds; past one, or past its `max-wait`, the request gets the rule's `else` (a 429 by default) —
  a pace never lets the excess through. Its schedules are fixed slot arrays keyed by the resolved
  address; two addresses sharing a slot never share a schedule, so no address can push another's
  turns back.
- **Only a Frontcache makes a request an include** (2.17.0). An `<fc:include>` fetch carries
  `x-frontcache-request-id`, and the guard does not challenge, count (default `rate:`), hold, pace,
  score, mark or trap an include - a fragment of a page a rule already decided. Before 2.17.0 any
  client sending that header got all of that; now the header is believed only with the chain's edge
  token (`front-cache.edge-token`), the node's own per-process token (a filter-mode node's include
  fetch, no setting needed) or, with `include-fetch-target=edge`, an include proof signed with the
  edge token. Anything else is a client's request with an id of the node's own; the attempts are
  `frontcache_forged_include_total`. **A chain of nodes needs the edge token on every node**, or its
  include fetches are served as client requests; `front-cache.include-marker=trusted-peer` believes
  a trusted proxy too, for the rollout - never behind a proxy that forwards client headers.

## 6. Transport and headers

- **The container serves plain HTTP on 9080 and terminates no TLS.** That is by design — put an
  ingress, ALB, Cloudflare, or the [front-door nginx example](https://github.com/eternita/edge-examples/tree/main/front-door) in front.
- **Client-IP headers are client-controllable.** `FCUtils.getClientIP` takes the first present of
  `x-frontcache-client-ip`, `x-forwarded-for`, `Proxy-Client-IP`, … before falling back to
  `getRemoteAddr()`. So guard rules keyed on IP or country, and the `clientip` field in the logs,
  are only as trustworthy as the front door: it must **overwrite** those headers on the way in,
  not append. Note that `proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for` (what the
  front-door example uses, and the nginx idiom) *appends* — and nothing strips a
  client-supplied `x-frontcache-client-ip`, which is checked first.
- `x-frontcache-*` response headers expose cache status and timings; `front-cache.log-to-headers`
  adds per-request internals. Fine internally, worth stripping at the edge for public traffic.

## 7. Logs and the analytics stack

- The four logs under `logs/` carry **full URLs, client IPs, and user agents** — treat them as
  personal data with whatever retention that implies for you.
- The [log-analytics example](../log-analytics) runs Elasticsearch, Kibana and
  Logstash **with security disabled**. It is explicitly a workstation tool, not a deployment.
  Do not put it on a shared host as-is.

---

## Minimum checklist

1. `front-cache.api-key` is not `CHANGE_ME`, and is set on **every** node (or a
   `conf/management-keys.conf` is there - its existence keys the node).
2. **No remote caller holds `master`**: the origin app and the CMS hold an `invalidate` key,
   Prometheus a `metrics` key, a console the scopes it uses, an AI agent a `read` key (§1). The api key stays on the host.
3. Management paths (`/frontcache-io`, `/fc-dashboard.stream`, `/fc-metrics`) are reachable only
   from where you intend, enforced at your reverse proxy or firewall — not by any node property.
4. The console is not publicly reachable, and its config file is treated as a secret.
5. TLS terminates in front of Frontcache.
6. The front door overwrites client-IP headers if any rule or report depends on them.
7. Guard rules exempt `/fc-ping.jsp`, `/frontcache-io` and both stream paths.
8. `conf/fc-logback.xml` filters stdout at `WARN`, so refusals are visible.

---
