# Frontcache — release notes

Docs index: [../doc-index.md](../doc-index.md) · Downloads: [../downloads.md](../downloads.md) ·
Install: [../install-guide.md](../install-guide.md)

Newest first. Each note is written to be read **before** you upgrade: what breaks, what you have to
do, and what deliberately kept its old name so you do not have to do anything.

| Release | What is in it | Do you have to do anything? |
| --- | --- | --- |
| **[2.16.0](2.16.0.md)** | A guard rule can match the visitor's **TLS fingerprint** (`ja4:`, read from `front-cache.tls-fingerprint.header`); `rate:` can count **a network, an API key, a session or a TLS stack** (`key=`), **the answers a client got** (`count-if=status:404`, `count-if=miss`) and **the origin time it cost** (`cost=origin-time`); weak signals add up to a **score** (`score` rules, `score:`, `cost=score:`); a **`mark`** rule tells a plugin and does nothing else; a plugin can report itself **`degraded`**; the **reputation-feeder** plugin keeps datacenter and Tor lists; in filter mode an **error page keeps the visitor's connection**; the console's **JVM CPU** says how many cores it is a share of | **No, unless a log parser anchors on the last column** of `frontcache-requests.log` or `frontcache-failed-requests.log` — both gain a TLS-fingerprint column at the end (deploy `log-analytics/` before the nodes). Upgrade the nodes before rules using the new grammar: an older node refuses those lines. A `plugin-down` alert may fire after the upgrade for a plugin that was already `degraded` |
| **[2.15.0](2.15.0.md)** | A guard rule can **hold its answer** (`delay:<d> => reject:…`), **slow a client down and still serve it** (`delay:<d>` alone, the slow lane) or **enforce a crawl rate** (`pace:<n>/<window>`); the guard's **arrivals and outcomes are counted** (a **Guard** card on the realtime monitor, `frontcache_guard_requests_total`); `Input-Request` / `Include-Request` are renamed **`Cache-Input` / `Cache-Include`**; a plugin that cannot write its list is **`degraded`**; a client's `X-Forwarded-Proto` no longer picks the origin's scheme (**`front-cache.origin-scheme`**); the console's menu has **dropdowns** | **Yes, if a Prometheus query, alert or Grafana panel names `command="Input-Request"` or `"Include-Request"`** — it matches nothing on a 2.15.0 node. Behind a TLS-terminating proxy not listed in `trusted-proxies`, with an https-only origin, set `origin-scheme = https`. Filter mode: `async-supported` for `delay:` / `pace:`, and an app's 5xx now serves the fallback. `resilience.properties` needs no edit. No cache flush |
| **[2.14.0](2.14.0.md)** | The standalone server **no longer lets `X-Forwarded-For` choose the client's address**; `dump-keys` and `get-cached-keys` **stream** (a large L2 index no longer runs out of memory) and `get-cached-keys` **can page**; the request log **names the guard rules that matched** and logs every request a rule answered; a plugin's static files may be **cached by browsers**; the examples and plugin template **moved to their own repositories** | **Yes, if a server-mode node sits behind a proxy with `front-cache.client-ip.trusted-proxies` empty** — set it before upgrading, or per-IP rules see the proxy as one client and refuse the whole site. ELK users deploy the new `log-analytics` pipeline first (the request log gains a last column). No cache flush |
| **[2.13.0](2.13.0.md)** | **Plugins** - a plugin API, events after the fact, a path of their own under `/fc-x/`, plugins dropped into a directory, `ext:` conditions in guard rules; **declared visitor types** in `bots.conf`; a **`challenge`** guard action, a **`cookie-hmac:`** predicate and **honeypot rules** (`\| trap`); the console calls some edges **with a key of their own** | **No, unless your site serves pages under `/fc-x/`** (the node answers it now) **or `guard-rules.conf` names a `client-type:` the node does not know** (refused at load). The request logs gain a last column. No cache flush |
| **[2.12.0](2.12.0.md)** | The console can be served **under a path** and **bound to one address**; its edge list can be made **read-only** (`edge-editing = false`); its sign-in, permissions, edge access and an audit hook are a **documented extension point** for plugins; two edges on **one host name** are no longer merged | **No, unless your console config has a `users`, `sso`, `tenants`, `tenants-file` or `audit` block without the plugin that reads it** — such a console now refuses to start. Console sessions from an older build sign in again. Nothing changed on the wire, on a node or in the cache |
| **[2.11.0](2.11.0.md)** | Frontcache is **open source, Apache-2.0**; an **edge token** lets a second-layer node refuse traffic that skipped its edge; `action=reload` **no longer takes the node down**; a guard redirect can target **the same path on another host**; the **cache warmer** and the console's **cluster rate** left the Community bundles | **No, unless you use the cache warmer or `frontcache.console.clusters`** — both are gone from the Community bundles. Nothing changed on the wire or in a config file, and there is no cache flush |
| **[2.10.0](2.10.0.md)** | A **cache warmer** on the node, run from the console's new **Cache → Cache Warmer** screen; the realtime monitor shows a **cluster's total rate** on every card; the request log **names the `bots.conf` rule** behind each client type; the per-platform bundles report **JVM CPU** again; the console acts only on **its own edges** | **No, unless you parse the request logs by position.** One column is inserted after the client type, so the user-agent and everything after it move right by one. No cache flush, no config change on any node |
| **[2.9.0](2.9.0.md)** | The management API's key is renamed `site-key` → `api-key`; the **console authenticates**; `conf/bots.conf` takes **rules**, not just keywords; **a TTL per visitor type**; includes are fetched from the **origin**, not back through the edge | **Yes, and two of them are silent.** Rename `front-cache.site-key` to `front-cache.api-key` on every node and **flush the cache once**. The console fails loudly until its `siteKey` becomes `apiKey`; a node with the old key name just runs with no key at all. Pages using `browser` as a client type need `guest` |
| **[2.8.0](2.8.0.md)** | Apache HttpClient 5; **per-IP rate limiting** as a guard rule; **combining `<fc:include>` fragments into one origin call** | Drop-in for a stock deployment. Two behaviour changes apply to everyone (guard rejections now send `Cache-Control: no-store`; a bypassed response in filter mode keeps its status). One source edit per method if you implement `CacheProcessor`, `IncludeProcessor` or `FallbackResolver` |
| **[2.7.0](2.7.0.md)** | The Hystrix *names* are gone — package, config file and endpoint; cache metrics in the export; the console's realtime monitor is Frontcache's own code; the dashboard stream no longer costs a thread per viewer | One config file to edit by hand (`conf/fc-logback.xml`), two lines if you maintain your own `web.xml`, and one method signature if you wrote your own `FallbackResolver` |
| **[2.6.0](2.6.0.md)** | The server image is Frontcache alone — **no nginx**, plain HTTP on 9080; **multi-domain configuration retired** (one node serves one site); Netflix Hystrix replaced by Resilience4j | **Two breaking changes.** Read it before upgrading if you run the container on 80/443, or if `front-cache.domains` is set anywhere — a node with those keys refuses to start |

## Upgrading across several releases

Upgrade in order and read each note; nothing here supports skipping a step blind, because each
release's grace periods are written against the one before it. In particular:

- **2.6.x → 2.7.0** keeps `conf/hystrix.properties` working for **one release** (with a `WARN`).
  Rename it to `resilience.properties` only once you no longer intend to roll back.
- **Mixed fleets are fine** across 2.6, 2.7 and 2.8 — nothing on the wire changed, and the console
  reads a mixed fleet on purpose. **2.9.0 keeps that property between nodes and the console**, but
  adds one ordering rule of its own: **upgrade the nodes before the pages.** A page using the new
  `maxage="bot:30d, guest:1d"` form reaching a pre-2.9.0 node takes that page out of cache entirely.
- **2.8.x → 2.9.0 needs one cache flush**, because the stored client type was renamed `browser` →
  `guest` and existing L2 entries carry the old key. Without it those URLs call the origin every
  time and are never re-cached.
- **2.9.x → 2.10.0 needs nothing on the wire or in the cache** — nodes and console upgrade in either
  order. Check any positional parser of `logs/frontcache-requests.log` first.
- **2.10.x → 2.11.0 needs nothing on the wire or in the cache** either. The cache warmer screen and
  the console's cluster line are no longer in the Community bundles: decide about them first.
- **2.11.x → 2.12.0 needs nothing on the wire or in the cache** either. Only the console changed:
  check its config for a block no installed plugin reads before you restart it.
- **2.12.x → 2.13.0 needs no cache flush.** Check `/fc-x/` and `client-type:` names first, and upgrade every node
  before `bots.conf` declares a type, a page names one or a rule uses `| trap`.

What kept its pre-2.7 name indefinitely — `/hystrix.stream`, the `hystrix.command.*` /
`hystrix.threadpool.*` property prefixes, and the JSON type literals the dashboard dispatches on —
is listed in [2.7.0 § What kept its old name](2.7.0.md#what-kept-its-old-name-and-for-how-long).

2.6.1 followed 2.6.0 and has no separate note. Older releases (2.5.x and earlier) have none
either.
