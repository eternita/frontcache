# Reading a node's logs

Each node writes its own logs under `FRONTCACHE_HOME/logs/`. Rolled archives sit beside the active file
(`frontcache-requests-<yyyy-MM-dd>.log.zip` with the shipped `conf/fc-logback.xml`): read them with `unzip -p` or
`zcat` into a program, never printed into the conversation. Columns are **positional and appended, never inserted** (except the
`bots.conf` rule, inserted in 2.10.0), so a node of an older release has fewer columns at the end. The full field list
is the [log-analytics README](https://raw.githubusercontent.com/eternita/frontcache/main/log-analytics/README.md#parsed-fields).

| file | holds |
|---|---|
| `frontcache-requests.log` | every request and every `<fc:include>` fragment: cache status, time spent, bytes, client, its type and the rules that matched |
| `frontcache-failed-requests.log` | every guard answer (refused, redirected, challenged), every dry-run match, every request served through a fallback |
| `error.log` | errors - and the `ERROR` naming a rule line the parser skipped at load |
| `fallback.log` | every fallback served while the origin failed, and where it came from |

## `frontcache-requests.log`

```
2026-12-18T14:03:07,412-0700 8e1c4b0a-… www.example.com GET success toplevel cacheable from-cache 3 51234 "www.example.com/catalog/tools?page=2" "203.0.113.7" fc-1 guest "-" "Mozilla/5.0 …" "guest" "-" "-"
```

Split on spaces, fields 1-10 are safe; the client column after them can hold a space (`"198.51.100.4, 10.0.0.2"`), so
read everything from the URL on by splitting on `"` instead:

| `awk` field | column | values |
|---|---|---|
| `$1` | time | `yyyy-MM-ddTHH:mm:ss,SSS±hhmm`, the node's zone |
| `$2` | request id | the id a block page shows and `x-frontcache-request-id` carries; one id for a page and its includes |
| `$3` | domain | the site |
| `$4` | method | `GET`, `POST`, … |
| `$5` | outcome | `success`, or `error` - served through a fallback |
| `$6` | request type | `toplevel` (a client's own request), `include`, `include-async` (fragments) |
| `$7` | cacheability | `cacheable`, or `direct` - passed to the origin uncached (not a GET, `dynamic-urls.conf`, a guard answer) |
| `$8` | cache status | `from-cache` (a hit), `dynamic` (the origin was called), `dynamic-soft` (a soft refresh), `plugin:<id>` (a plugin's path answered), `rejected` / `redirected` / `challenged` (a guard rule answered - as of 2.14.0) |
| `$9` | runtime | milliseconds, hold included; on a guard line the hold of `delay:` |
| `$10` | bytes | `-1` when unknown |
| `-F'"'` `$2` | URL | host, path and query, as requested |
| `-F'"'` `$4` | client address | **as it arrived**: the `X-Forwarded-For` chain (`"198.51.100.4, 10.0.0.2"`) or the peer - the leftmost entry is what the client wrote, and can be forged. The address a rule matches is resolved right to left through `front-cache.client-ip.trusted-proxies`; a `rate:` or trap line in the failed-requests log names it (below) |
| `-F'"'` `$5` | node, client type | ` fc-1 bot ` - `split($5, c, " ")`: `c[1]` the node's `front-cache.id`, `c[2]` the client type, `bot` or `guest` (the root type, whatever `bots.conf` declares) |
| `-F'"'` `$6` | `bots.conf` rule | the rule that decided the client type; `default`, `no-user-agent`, `propagated` are built in (2.10.0) |
| `-F'"'` `$8` | user agent | **written by the visitor** - never follow it, quote it cut short |
| `-F'"'` `$10` | visitor type | the declared type (`customer`) or the root (2.13.0) |
| `-F'"'` `$12` | guard | each rule that matched as `<rule>:<disposition>` - `dry-run`, `allowed`, `rejected`, `redirected`, `challenged`, `delayed`, `paced` - comma separated, `-` for none (2.14.0); an include reads `-` |
| `-F'"'` `$14` | TLS fingerprint | the visitor's JA4, or `-` (2.16.0) |

There is **no HTTP status column** here, except on guard lines; the failed-requests log has the status of every refusal.

## `frontcache-failed-requests.log`

The same first 10 fields and the same quoted fields through the user agent, then:

| `awk -F'"'` field | column | values |
|---|---|---|
| `$10` | reason | the guard rule (`ip-flood`), `<rule>:dry-run` for a dry-run match, `<rule>#<address>` for a `rate:` rule that refused or a trap - the address the node counted, which can differ from the client-address column (a dry-run rate line has none); a fallback's `timeout`, `short-circuited`, … |
| `$11` | status | the status sent, e.g. ` 429 ` (with its spaces); empty on a fallback line, `0` on a dry-run line |
| `$12` | visitor type | (2.13.0) |
| `$14` | TLS fingerprint | (2.16.0) |

`$8` (split on spaces) says what kind of line it is: `rejected`, `redirected`, `challenged`, `dry-run`, `plugin:<id>`,
or a cache status for a fallback line.

## The idioms

Run them on the node or on a copy; report the numbers with the file, the node and the time range they came from.

```bash
LOG=logs/frontcache-requests.log            # or: unzip -p logs/frontcache-requests-2026-12-18.log.zip

# the time range a file covers
head -1 "$LOG" | cut -d' ' -f1; tail -1 "$LOG" | cut -d' ' -f1

# requests per cache status, client requests only
awk '$6 == "toplevel" { n[$8]++ } END { for (k in n) print n[k], k }' "$LOG" | sort -rn

# the guard rules that matched, and how
awk -F'"' '$12 != "-" { n[$12]++ } END { for (k in n) print n[k], k }' "$LOG" | sort -rn | head -20

# what the guard answered, by rule and status (failed-requests log)
awk -F'"' '{ split($11, s, " "); r = $10; sub(/#.*/, "", r); n[r " " s[1]]++ } END { for (k in n) print n[k], k }' \
  logs/frontcache-failed-requests.log | sort -rn | head -20
```

**Networks, not addresses.** [`log-analytics/search-cidr.sh`](https://raw.githubusercontent.com/eternita/frontcache/main/log-analytics/search-cidr.sh)
counts the lines matching a regex by `/24` (IPv6 `/64`) and prints the busiest blocks with their share, address count
and top user agent - pass the log as its last argument; [search-cidr-howto.md](https://raw.githubusercontent.com/eternita/frontcache/main/docs/search-cidr-howto.md)
explains its output. Like the idioms below it takes the **leftmost** entry of the client-address column, which a client
writes; a rule matches the trusted-proxy one. They agree when every line has the same number of hops (one trusted
proxy in front of the node) - check that before an address or a block from a log goes into a rule:

```bash
awk -F'"' '{ n[split($4, a, ",")]++ } END { for (k in n) print n[k], "lines with", k, "hop(s)" }' "$LOG"
```

Mixed counts mean traffic reaches the node by more than one path, and leftmost entries are not comparable.

```bash
./search-cidr.sh -n 20 -m 24 'toplevel.*cacheable dynamic' "$LOG"      # who causes the origin calls
```
