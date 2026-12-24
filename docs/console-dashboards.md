# Frontcache — Console and Dashboards

Notes on the console, and on the four ways to get Frontcache's numbers into software
you already run. Current as of **2.17.0**.

![Frontcache console](../frontcache-console/images/console-demo.png "Frontcache console")

---

## 1. The console

A **separate process** from the node, on **7080** (7443 HTTPS). It is not a plugin and it
is not deployed into the server — it talks to one or more nodes over the management API.

```sh
docker run -d --name frontcache-console --restart unless-stopped \
  -p 127.0.0.1:7080:7080 \
  -e FC_NODES=http://fc-server:9080/ -e FC_API_KEY=YOUR_API_KEY \
  pavlikovskiy/frontcache-console:2.17.0
```

Archive install and the `conf/frontcache-console.conf` form are in
[install-guide §E](install-guide.md#e-console--realtime-stats-and-cache-management).

Two things have to line up or every page is empty:

- `apiKey` must match each node's `front-cache.api-key`.

> **The console has no authentication of its own**, and it can invalidate cache across the
> whole fleet. Loopback, internal network, ssh tunnel, or an authenticating proxy in front.
> Never public.

### The realtime monitor's Guard card

The realtime monitor shows one row of cards per node, in the order a request travels:
`Guard | Cache-Input | Cache-Include | Warm-Request | Cache-Hit | Cache-Miss | Cache-Bypass`.
`Cache-Input` and `Cache-Include` were `Input-Request` and `Include-Request` before 2.15.0; a 2.15.0
console puts an older node's cards in the same places.
The **Guard** card (2.15.0 on both the node and the console) is the only place that shows what the
guard refused: a request a guard rule answers never reaches `Cache-Input` or any other card, so
during a scraper wave the rest of the row can look quiet.

- **Its rate is arrivals**: every top-level request that reached the guard. Includes and the cache
  warmer's requests are not counted; the node sends them to itself. Above the rate, where a circuit
  card has its error percentage, **Arrived** is how many arrived in the window and **Passed** the
  share of them passed on to `Cache-Input`.
- **Each arrival is counted once, as what became of it**: *Passed* (on to the cache and the origin,
  which is `Cache-Input`), *Plugin* (a plugin's own path, `/fc-x/<id>/`: the challenge page, its
  scripts, the presence beacon), *Rejected*, *Challenged* and *Redirected*. The table at the foot of
  the card, where a circuit card has its latency table, shows all but *Redirected*, which is in
  *Arrived* and in Prometheus.
- **Two counts in the table are not outcomes** and add to nothing. *Slowed* is every request a rule
  held: `delay:`, a `pace:` turn, or a held answer such as `delay:2s => reject:403`, whatever the
  answer was, so a held reject is both *Rejected* and *Slowed*. *Errors* are rule evaluations the
  guard skipped because a predicate failed (it fails open, rule by rule), the only figure on the
  card ever drawn red. Dry-run matches are in the stream but not on the card.
- **Two bubbles**, one inside the other, on the same scale as the circuit cards' bubbles. The outer,
  yellow one is every arrival. The inner, green one is *Passed*, so it is the size of
  `Cache-Input`'s bubble. The yellow ring around it is what never reached `Cache-Input`:
  refused, or handed to a plugin. **No bubble is ever red for refusals**: a guard turning away
  half of an attack is working. The outer bubble is red only when a rule errored.
- **Two sparklines, matching the bubbles**, on one scale: arrivals per second dashed, passed per
  second solid. A wave shows as the dashed line pulling away above the solid one.

The Guard card and `Cache-Input` should agree, over the same window:

```
Passed + Plugin + Rejected + Challenged + Redirected  =  Guard arrivals   (the Guard card's rate)
Passed                                                ≈  Cache-Input
```

The second line is close but not exact. A request held by `delay:` alone or a `pace:` turn is
counted as *Passed* when the guard decides it, and it reaches `Cache-Input` only when it is
released, up to its `max-wait` later. A difference between the two cards is therefore not a bug in
either one. On a node running the challenge plugin, *Plugin* can be as large as *Passed*.

A console and its nodes may upgrade in either order. A node before 2.15.0 sends no guard data, so
its row starts at `Input-Request` as before. A console before 2.15.0 ignores the guard data. The
same numbers are in Prometheus as `frontcache_guard_requests_total{outcome}` (`passed`, `plugin`,
`rejected`, `challenged`, `redirected`), `frontcache_guard_slowed_total` and
`frontcache_guard_rule_errors_total` (§2).

---

## 2. Prometheus + Grafana — `/fc-metrics`

**Off by default.** One property turns it on:

```properties
front-cache.metrics.export=prometheus        # none | prometheus | otlp | both
```

A node then serves the Prometheus text format at `/fc-metrics`.

```
frontcache_command_events_total{command="Cache-Hits",event="success"}        3.0
frontcache_command_latency_seconds{command="Cache-Origin-http",quantile="99"} 0.031
frontcache_threadpool_rejections_total{pool="OriginHitsPool"}                 0.0
frontcache_resilience4j_circuitbreaker_state{name="Cache-Origin-http",state="closed"} 1.0

frontcache_cache_reads_total{result="hit",tier="L1"}      24.0
frontcache_cache_reads_total{result="hit",tier="L2"}     187.0
frontcache_cache_reads_total{result="miss",tier="none"}   41.0
frontcache_cache_entries{tier="L2"}                    4021.0
frontcache_cache_disk_bytes{tier="L2"}             15463219.0
frontcache_cache_evictions_total{tier="L1"}             112.0
```

Hit ratio, and the follow-up question:

```promql
# overall hit ratio
sum(rate(frontcache_cache_reads_total{result="hit"}[5m]))
  / sum(rate(frontcache_cache_reads_total[5m]))

# ... served off disk, i.e. L1 too small for the working set
sum(rate(frontcache_cache_reads_total{result="hit",tier="L2"}[5m]))
  / sum(rate(frontcache_cache_reads_total{result="hit"}[5m]))
```

A high ratio served almost entirely from `tier="L2"` means requests are hitting, but off
disk; a rising `frontcache_cache_evictions_total{tier="L1"}` confirms it.

Traffic by visitor type (2.13.0) — the type `bots.conf` decided, counted once per page (fragments
are not counted again) and never for warm requests:

```promql
# share of pages served to each type: bot, guest, and any type bots.conf declares
sum(rate(frontcache_visitor_requests_total[5m])) by (type)
```

`bot` and `guest` there exclude the types declared on them: `customer like guest` is counted as
`customer`, not as `guest`. Every root and declared type is a series from startup, at 0 until its
first request.
`frontcache_cache_disk_bytes` answers "will the cache volume fill up", which the entry count
cannot — page sizes vary by orders of magnitude.

Before wiring a scraper:

- **`/fc-metrics` requires the api key** — the same rule as the dashboard stream. Prometheus
  cannot set an arbitrary header, so give the scrape job `authorization: Bearer <api-key>` via
  its `authorization` block.
- **If you use guard rules, allow it.** Frontcache warns at startup when a rule would block
  it, the same way it does for `/frontcache-io` and the stream.
- **A tier that is not tracked emits no series, not a zero** — the in-memory cache processor
  has no `tier="L2"` at all. Do not write alerts that assume the series exists.
- **Scraping does not start the cache**: a node whose cache has not initialised reports the
  read counters as zeros and no size series, rather than having its Lucene index opened by
  the scrape.
- **Labels are a small fixed set** — `command`, `event`, `quantile`, `pool`, `name`, `kind`,
  `state`, `result`, `tier`, `type` (the visitor types: at most 18 at a time). **Nothing is labelled by URL**, deliberately: on a page cache the
  URL space is unbounded, so a per-URL label is a way to take down a Prometheus server.

## 3. OTLP push — collectors, Grafana Alloy, vendor backends

For anything that would rather be pushed to than scraped:

```properties
front-cache.metrics.export=otlp                                  # or: both
front-cache.metrics.otlp.url=http://collector:4318/v1/metrics
front-cache.metrics.otlp.step=60s
front-cache.metrics.otlp.headers=Authorization=Bearer ...
```

Same series, same names. `otlp.url` is required — without it OTLP export stays **off**
rather than logging a delivery failure every step. Header values are treated as secrets and
never logged.

## 4. The SSE stream — external Hystrix Dashboard / Turbine

The node streams the same resilience numbers as Server-Sent Events at
**`/fc-dashboard.stream`**, and at the pre-2.7 **`/hystrix.stream`**, which is kept
indefinitely. The JSON is unchanged and pinned — including the `"type":"HystrixCommand"`
literal — precisely so an external Hystrix Dashboard or Turbine can keep reading it.
As of 2.15.0 the stream also carries one frame of a type of its own, `"type":"FrontcacheGuard"`
(the console's Guard card, §1). A Hystrix Dashboard or Turbine skips a type it does not know, so it
reads the stream as before.

- Requires the node's api key; a missing or wrong one is a `401`.
- Management-port rule applies, as above.
- **Do not buffer it** through a reverse proxy — see the nginx recipe in
  [edge-examples/front-door](https://github.com/eternita/edge-examples/tree/main/front-door).

Use this for the live per-command view. Use Prometheus (§2) for anything you want to keep,
alert on, or graph over time — the stream is a rolling window, not a store.

## 5. Logs → Elasticsearch + Kibana

Four logs under `FRONTCACHE_HOME/logs/` — `frontcache-requests.log` (one line per request
*and* per `<fc:include>` fragment: cache status, latency, bytes, client, bot flag),
`error.log`, `fallback.log`, `frontcache-failed-requests.log` (guard-rule rejections,
redirects, dry-run matches).

This is the only channel with **per-URL** data, which is exactly why it is a log and not a
metric. [log-analytics](../log-analytics) pulls them off the hosts and
indexes all four into a local Elastic stack with four ready-made dashboards.

For a one-off, `front-cache.log-to-headers=true` puts the same per-request timings into
`x-frontcache-*` response headers — no log pipeline, and readable in browser devtools.

---
