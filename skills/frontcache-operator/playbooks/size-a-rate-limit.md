# Size a rate limit from the log

**Symptom**: the person wants a `rate:` rule - against one loud client, a scraper, credential stuffing - and asks how
high the limit should be, or whether a rule they have would refuse real visitors.

The question is never "is 100 a good number"; it is **how many real clients 100 would have refused**. The log answers
it.

## Ask first

- **What it guards**: the whole site, or one path (a search, a login form, an API). A path's limit is sized on that
  path's requests only.
- **Who must never be refused**: monitoring, the office, a partner's API client, the site's own crawlers - they get
  `allow` rules above the limit, not a higher limit.
- **How many edges** serve the site behind the load balancer. A limit is **per node**: each node counts what it sees.
- **A busy, normal day** to size on - not the day of the attack.

## Steps

**0. Each edge's release** (SKILL.md, rule 1): `rate:` since 2.8.0; `key=`, `count-if=` and `cost=` since 2.16.0.

**1. Whose address a rule will count.** A rule counts the address the node resolves through
`front-cache.client-ip.trusted-proxies`. Behind a proxy with that setting empty, **every request is the proxy's**, and a
per-address limit refuses the whole site at once. Ask the person for the setting, and check the hop count of the
client column ([logs.md](../logs.md#networks-not-addresses)): one hop count on every line, and the leftmost entry is the
address the rule will count.

**2. The busiest window of each address**, on **each node's own** log (the limit is per node, so is the count) - here
a 10-second window over a path, client requests only:

```bash
LOG=logs/frontcache-requests.log; W=10; PATH_RE='^/search'      # PATH_RE='' for the whole site
awk -v w="$W" -v re="$PATH_RE" '$6 == "toplevel" {
    split($0, q, "\""); u = q[2]; sub(/^[^\/]*/, "", u); if (re != "" && u !~ re) next
    split(q[4], a, ","); t = substr($1, 12, 2) * 3600 + substr($1, 15, 2) * 60 + substr($1, 18, 2)
    n[a[1] " " substr($1, 1, 10) "-" int(t / w)]++ }
  END { for (k in n) { split(k, p, " "); if (n[k] > m[p[1]]) m[p[1]] = n[k] } for (ip in m) print m[ip], ip }' "$LOG" \
  | sort -rn > busiest.txt
sort -n busiest.txt | awk '{ v[NR] = $1 } END { printf "%d addresses;", NR; c = split("50 90 99 99.9 100", p, " ")
    for (i = 1; i <= c; i++) { k = int(NR * p[i] / 100 + 0.999); if (k < 1) k = 1; printf " p%s=%d", p[i], v[k] } print "" }'
```

`busiest.txt` is one line per address: the most requests it sent in one window, busiest first. The second command is
the distribution - the p99 is what one address in a hundred reached at its busiest. The windows are the node's fixed
grid, read in the log's time zone; for a window that does not divide an hour, read the result as approximate.

**3. Who the busiest are.** The top of `busiest.txt` - by network and user agent, not by address (rule 6):

```bash
head -15 busiest.txt | while read c ip; do
  ua=$(awk -F'"' -v ip="$ip" '{ split($4, a, ","); if (a[1] == ip) { print substr($8, 1, 50); exit } }' "$LOG")
  printf '%6d  %s…  %s\n' "$c" "${ip%[.:]*}" "$ua"
done
```

Sort them with the person into the ones that must pass (they get an `allow` above the rule), the ones the rule is for,
and the ones nobody knows.

**4. What a limit would have refused** - for a candidate `L`, the addresses that would have met it at least once and the
requests refused:

```bash
L=50
awk -v l="$L" '$1 > l { a++; r += $1 - l } END { printf "limit %d per window: %d addresses refused at least once, at least %d requests\n", l, a, r }' busiest.txt
```

That count is a lower bound (it counts each address's busiest window only). Choose `L` above the busiest client that
must pass, with headroom for a browser opening tabs and a page loading its parts at once
([rate-limit-howto.md §7](https://raw.githubusercontent.com/eternita/frontcache/main/docs/rate-limit-howto.md)).

## What to propose

The rule, `| dry-run`, below the exemptions - one per node is what the log measured, so the same line on every node:

```guard-rules.conf
# exemptions first - monitoring polls fast, from one address
monitoring  | client-ip:192.0.2.10 | allow
search-limit | uri~^/search ; rate:50/10s | reject:429 Too Many Requests | dry-run
```

State the numbers with it: the day and node it was sized on, the distribution, and step 4's count for the chosen `L`.
Then, after the reload, read what it **would** have refused over a day, on each node:

```bash
awk -F'"' '$10 ~ /^search-limit:dry-run/ { split($4, a, ","); if (!(a[1] in n)) u++; n[a[1]]++; t++ }
  END { printf "%d requests, %d addresses\n", t, u }' logs/frontcache-failed-requests.log
```

`frontcache_guard_actions_total{name="search-limit",result="dry-run"}` counts the same on a dashboard. Enforcing it -
dropping `| dry-run` - is a second change with a second yes; once it refuses, each refusal's reason ends with the
address the rule counted (`search-limit#<address>`), the node's own resolution - compare a few with the client column
to confirm step 1.

Rules of thumb from [rate-limit-howto.md](https://raw.githubusercontent.com/eternita/frontcache/main/docs/rate-limit-howto.md):
answer `429`, not `403`; a short window catches bursts, a long one a steady drain; a client rotating through a network
is counted with `key=prefix` (2.16.0); a crawler is better shaped with `pace:` than policed with `rate:`
([crawler-on-the-origin.md](crawler-on-the-origin.md)).

## Undo

`| dry-run` back on, or the line removed (`set-config`, SKILL.md). Counts survive a reload; they restart when the
rule's limit or window changes.
