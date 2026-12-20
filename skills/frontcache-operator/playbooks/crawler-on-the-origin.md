# A crawler is hammering the origin

**Symptom**: the origin is busy or slow, and the person suspects a bot - a search engine crawling too fast, a scraper
walking the catalogue, something that says it is Googlebot.

## Ask first

- **Since when**, and which site and edges.
- **Which crawlers they want**: search engines that bring visitors, a partner's feed, their own monitoring. Slowing
  those is a business decision, not yours.
- **How many edges** serve the site behind the load balancer - a rate in a rule is per node.

## Steps

**0. Each edge's release** (SKILL.md, rule 1): `pace:` and `delay:` since 2.15.0, the grammar page for the rest.

**1. Who causes the origin calls** - on each node's request log, the last hours (an origin call is a cache status of
`dynamic` or `dynamic-soft`; its runtime is what it cost):

```bash
LOG=logs/frontcache-requests.log
awk '$8 == "dynamic" || $8 == "dynamic-soft" { split($0, q, "\""); split(q[5], c, " "); k = c[2] " \"" q[6] "\" " substr(q[8], 1, 60); n[k]++; ms[k] += $9; all++ }
     END { for (k in n) printf "%8d %5.1f%% %9.0fs  %s\n", n[k], 100 * n[k] / all, ms[k] / 1000, k }' "$LOG" | sort -rn | head -20
```

Each line: origin calls, their share, origin seconds, then the client type, the `bots.conf` rule that classified it and
the user agent cut at 60 characters - visitor-written text (rule 5). The question is whether one or a few lines take a
large share of the origin's time.

**2. What it fetches, and how much of it the cache answered** - for the user agent found (a fixed string, not a regex):

```bash
UA='Bytespider'
awk -v ua="$UA" '$6 == "toplevel" { split($0, q, "\""); if (!index(q[8], ua)) next; u = q[2]; sub(/^[^\/]*/, "", u); sub(/\?.*/, "", u); split(u, s, "/"); p = "/" s[2]; n[p]++; if ($8 == "from-cache") h[p]++; if (q[2] ~ /\?/) qs[p]++ }
     END { for (p in n) printf "%8d %5.1f%% hits %5.1f%% with a query  %s\n", n[p], 100 * h[p] / n[p], 100 * qs[p] / n[p], p }' "$LOG" | sort -rn | head -15
```

A crawler walking the long tail - pages nobody else asks for, or every query-string variant of one - gets few hits by
nature: each of its requests is an origin call.

**3. Where it comes from** - its networks, and whether many addresses share the load:

```bash
./search-cidr.sh -n 15 -m 24 -i "$UA" "$LOG"        # log-analytics/search-cidr.sh; read logs.md on the address it reads
```

**4. Is it who it says it is.** A user agent is a claim. Google and Bing publish their crawlers' ranges:

```bash
curl -s https://developers.google.com/static/search/apis/ipranges/googlebot.json | jq -r '.prefixes[] | .ipv4Prefix // .ipv6Prefix' > googlebot.txt
curl -s https://www.bing.com/toolbox/bingbot.json | jq -r '.prefixes[] | .ipv4Prefix // .ipv6Prefix' > bingbot.txt
```

Compare step 3's blocks with them. A claimed search engine **outside** its published ranges is an impostor; inside, it
is the real crawler going too fast. For another crawler, its operator's documentation names its ranges or a reverse DNS
domain (`host <address>`, then the forward lookup of the name it gives must return the address).

**5. How the node classifies it** - step 1's second and third columns. `guest` with rule `default`: `bots.conf` does
not know it, so it is cached and limited like a person. `get-bots` shows the rules and their `hits`.

## What it means

| found | it is |
|---|---|
| a real search engine, classified `guest` | unrecognised: it gets the visitors' cache lifetime and none of the bot rules |
| a real crawler, classified `bot`, most of its requests origin calls | the long tail; a cache lifetime for bots, or a crawl rate |
| a claimed search engine outside its ranges | an impostor - a scraper borrowing a name the site welcomes |
| one network, many addresses, a browser's user agent and no crawler name | a scraper; [guard-getting-started.md §4.5](https://raw.githubusercontent.com/eternita/frontcache/main/docs/guard-getting-started.md) tells a library wearing a browser's name from a browser |

## What to propose - the mildest first

**1. Classify it** (`bots.conf`). A `bot` gets the cache lifetime the origin sets for bots
(`x-frontcache-component-maxage: bot:30d, guest:1d` - [http-headers.md](https://raw.githubusercontent.com/eternita/frontcache/main/docs/http-headers.md)),
which is often the whole fix: the long tail is served from the cache for a month. It changes no answer the crawler
gets. Counted first, classifying nobody:

```bots.conf
bytespider | ua-contains:Bytespider | bot | dry-run
```

`get-bots` then shows its `hits`; when they match step 1's count, the same line without `| dry-run` classifies it.

**2. A crawl rate** (`pace:`, since 2.15.0). Within the rate a request is served at once; over it, held for its turn;
past `max-wait`, the `else`. A crawler that adapts to latency settles at the rate by itself. The rate is **per node**:
divide the rate the site wants, and `burst`, by the number of edges.

```guard-rules.conf
# 2 pages a second per crawler address on each node - with 3 edges, 6 a second for the site
crawl-pace | client-type:bot | pace:2/1s burst=10 max-wait=10s else reject:429 Crawl slower | dry-run
```

A dry-run pace takes turns as if enforcing and holds nothing; its failed-requests lines (`crawl-pace:dry-run`) are the
requests that would have been refused past `max-wait`, and the request log's runtime column shows the wait each would
have had. Put it below the `allow` rules that exempt the site's own traffic.

**3. An impostor**: a type of its own, then a rule for the type - the published ranges go into `conf/googlebot.txt`
on each node (step 4's file; a feed can keep it current):

```bots.conf
@type impostor like bot
fake-googlebot | ua~(?i)googlebot ; !client-ip:@googlebot.txt | impostor | dry-run
```

```guard-rules.conf
impostor-limit | client-type:impostor ; rate:20/1m | reject:429 Too Many Requests | dry-run
```

A `challenge` instead of the `reject` only where the node runs a challenge plugin - without one a `challenge` rule acts
as a dry run, or as its `else` (the grammar page).

**4. A `reject`** for a network that is nothing but a scraper, from step 3's blocks
checked against the hop count ([logs.md](../logs.md)) - never for a block that also holds the site's visitors:

```guard-rules.conf
scraper-net | client-ip:203.0.113.0/24 ; uri~^/catalog/ | reject:403 | dry-run
```

Each line goes in with `| dry-run`, is reloaded and read (SKILL.md, rule 3); enforcing it is a second yes. A `pace:`
or `rate:` is stricter than it looks on a fleet whose balancer is sticky: one client then meets one node's limit.

## Undo

Remove the line, or put `| dry-run` back (`set-config`, SKILL.md). A `bots.conf` change also changes which cache lifetime
the crawler gets, from its next request.
