# The hit ratio dropped

**Symptom**: the cache answers less than it did - a dashboard's hit ratio fell, the origin is busier, pages are
slower.

## Ask first

- **Since when**, on which edges, and **what changed then**: an origin deploy, a Frontcache upgrade, a config change,
  a restart, a marketing campaign, an invalidation.
- **The number they saw** and where (a Grafana panel, the console) - so you compare like with like.

## Steps

**0. Each edge's release and uptime** (SKILL.md, rule 1):

```bash
for e in $FRONTCACHE_EDGES; do fc "$e" get-node-stats | jq -c --arg e "$e" '{edge: $e, version, up_h: (.uptimeMillis / 3600000 | floor),
  cachedEntries, l1Entries, l1Evictions, l2Entries, heap_pct: (100 * .heapUsedBytes / .heapMaxBytes | floor)}'; done
```

A node up for minutes has an empty memory tier (L1); its disk tier (L2) survives a restart unless `cache/` is not on a
persistent volume - then `l2Entries` is small too, and the drop is a cold cache that fills by itself. `-1` is "not
tracked by this cache processor", never zero.

**1. The ratio now, by tier** - `/fc-metrics` twice, a minute apart (it needs `front-cache.metrics.export=prometheus`;
a `404` says it is off - skip to step 2):

```bash
m() { curl -sS --max-time 10 -H "Authorization: Bearer $FRONTCACHE_API_KEY" "${1%/}/fc-metrics" | grep -E '^frontcache_cache_(reads|evictions)_total'; }
m "$e" > m1.txt; sleep 60; m "$e" > m2.txt
awk 'NR == FNR { a[$1] = $2; next } { d = $2 - a[$1]; print d, $1; if ($1 ~ /result="hit"/) hit += d; if ($1 ~ /reads_total/) all += d }
     END { if (all) printf "hit ratio over the minute: %.1f%% of %d reads\n", 100 * hit / all, all; else print "no cache reads in the minute" }' m1.txt m2.txt
```

The two tiers hold different entries - L1 (memory) only those the origin marks
`x-frontcache-component-cache-level: L1`, L2 (disk) everything else - and an entry never moves between them. So
`frontcache_cache_evictions_total{tier="L1"}` climbing beside the misses means the L1 entries are pushed out before they
are asked for again: L1 is too small for what the origin puts there.

**2. Where the misses are** - the request log, per request type and path prefix, an hour before the drop beside an
hour after (an hour is the time column's first 13 characters):

```bash
LOG=logs/frontcache-requests.log      # the day of the drop: unzip -p logs/frontcache-requests-<yyyy-MM-dd>.log.zip
BEFORE=2026-12-18T09; AFTER=2026-12-18T14
awk -v a="$BEFORE" -v b="$AFTER" 'function pct(x, y) { return y ? 100 * x / y : 0 }
  { h = substr($1, 1, 13) } (h == a || h == b) && ($8 == "from-cache" || $8 ~ /^dynamic/) {
    split($0, q, "\""); u = q[2]; sub(/^[^\/]*/, "", u); sub(/\?.*/, "", u); split(u, s, "/"); k = $6 " /" s[2]
    keys[k]; n[h, k]++; if ($8 == "from-cache") hit[h, k]++; if ($7 == "direct") d[h, k]++ }
  END { for (k in keys) printf "%8d hit %5.1f%% direct %5.1f%%  |  %8d hit %5.1f%% direct %5.1f%%  %s\n",
          n[a, k], pct(hit[a, k], n[a, k]), pct(d[a, k], n[a, k]), n[b, k], pct(hit[b, k], n[b, k]), pct(d[b, k], n[b, k]), k }' "$LOG" \
  | sort -rn | head -25
```

Each line: the hour before (requests, hit share, share passed uncached), then the hour after, then the request type
and prefix. Look for a prefix whose hit share fell, a prefix that is new, and a `direct` share that rose (requests the node no
longer caches at all).

**3. Ask the cause, by what step 2 showed:**

- **A prefix stopped being cached** (its hit share went to 0, `cacheable` still): the origin stopped telling the node to
  cache it. Ask the origin directly - not through the edge - for one of its pages and read the
  [cache headers](https://raw.githubusercontent.com/eternita/frontcache/main/docs/http-headers.md):
  `curl -sS -D - -o /dev/null http://<origin>/<path> | grep -i '^x-frontcache-component'`. No
  `x-frontcache-component-maxage` is the answer.
- **A prefix went `direct`**: a pattern in `dynamic-urls.conf` now matches it (`get-dynamic-urls`), or the requests are
  no longer GETs.
- **Many distinct URLs per path**: a query string that varies per request (a tracking parameter, a cache-buster)
  makes every request a new cache key -

  ```bash
  awk '$6 == "toplevel" { split($0, q, "\""); u = q[2]; p = u; sub(/\?.*/, "", p); n[p]++; if (!(u in seen)) { seen[u]; v[p]++ } }
       END { for (p in v) if (v[p] > 1) printf "%8d requests %8d URLs  %s\n", n[p], v[p], p }' "$LOG" | sort -k3,3 -rn | head -15
  ```

- **The whole node at once**: an invalidation (`grep -h 'Invalidation for filter' logs/info.log`, and `unzip -p` an earlier day's
  `info-<yyyy-MM-dd>.log.zip`, names each with its filter and time; `*` emptied the node), a restart (step 0), or a release - read the note of the release the node
  moved to (the upgrade playbook's step 1).
- **One client type's misses grew**: a crawler walking the long tail - [crawler-on-the-origin.md](crawler-on-the-origin.md).
  `sum(rate(frontcache_visitor_requests_total[5m])) by (type)` shows the shares of traffic by visitor type.

## What it means, what to propose

| cause | evidence | proposal |
|---|---|---|
| cold cache | uptime small, `l2Entries` low | nothing; it fills. If `cache/` is not persistent, a volume for it |
| invalidation | an `Invalidation for filter` line at the drop | nothing for this one; who invalidates what, and a tag instead of `*` (the origin sets `x-frontcache-component-tags`) |
| memory tier too small | L1 evictions climbing, misses on the paths the origin marks `cache-level` L1 | raise `maxElementsInMemory` in `conf/fc-l1-ehcache-config.xml` - a count of entries, and heap: check `heap_pct` first; a restart applies it |
| the origin stopped asking to be cached | no `x-frontcache-component-maxage` on a prefix | an origin fix - not a Frontcache change |
| a new uncached path | `direct` rose on a prefix | the `dynamic-urls.conf` pattern, if the path should be cached; a change with its own yes |
| cache-busting queries | many query strings per path | the origin's links; a `rate:` with `count-if=miss` ([rate-limit-howto.md §4.12](https://raw.githubusercontent.com/eternita/frontcache/main/docs/rate-limit-howto.md)) for a client that does it on purpose |
| a crawler | one client type's misses | [crawler-on-the-origin.md](crawler-on-the-origin.md) |

Report the cause with its numbers - both hours' ratios for the prefix, the tier shares - and the file, node and time
range they came from (rule 6).

## Undo

Each proposal is a config or origin change with its own undo: the file as it was (`set-config`, SKILL.md), the
property's old value and a restart.
