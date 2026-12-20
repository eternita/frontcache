# Guard and bots grammar — the reference

Every condition, action, flag and attribute `conf/guard-rules.conf` and `conf/bots.conf` accept, on one page: what
it means, which file takes it, one example, and the first release whose parser reads it. The recipes, the reasoning
and the rollout are in [guard-getting-started.md](guard-getting-started.md); `rate:` in depth is
[rate-limit-howto.md](rate-limit-howto.md); why the guard is built this way is
[security-concept.md](security-concept.md).

**Since** is the first release whose parser accepts the form. A node of an older release refuses the line at load,
logs an `ERROR` naming it, and runs the rest of the file without it - so check a fleet's oldest node before writing a
line (`action=get-node-stats` answers `version` as of 2.17.0). `2.6.0` means "already in 2.6.0", the oldest release
with a note. Every example on this page is parsed by the node's own parser in the build (`GuardGrammarDocTest`); a
form missing here fails that test.

## 1. Line formats

```
# guard-rules.conf
<name> | <condition> ; <condition> ... | <action> [| dry-run] [| on-error=allow] [| trap]

# bots.conf
<user-agent substring>
<name> | <condition> ; <condition> ... | <bot|guest|declared type> [| dry-run]
@type <name> like <bot|guest> [no-store]
```

- **name** - a slug; what the console, the logs and the metrics call the rule. Renaming one restarts its counters.
- **conditions** are AND-ed, separated by `;`. A `!` in front negates one (not `rate:`). A rule needs at least one.
- **`|`** separates fields; one inside a regex group `(a|b)` or class `[|]` does not.
- **`#`** starts a comment line; blank lines are ignored.
- **Order**: `guard-rules.conf` runs top to bottom after two built-in rules, and the first rule that answers wins -
  `allow` stops checking; `delay:<d>` alone, `score` and `mark` answer nothing and checking goes on past them.
  `bots.conf` runs top to bottom, before the guard, and its first matching line sets the visitor's type (default
  `guest`).

## 2. Conditions

| written | true when | files | example condition | since |
|---|---|---|---|---|
| `host:ip` | the request was addressed to an IP, not a host name | both | `host:ip` | 2.6.0 |
| `host~<regex>` | the host name matches | both | `host~^static\.` | 2.6.0 |
| `uri~<regex>` | the path matches (no query string) | both | `uri~^/admin/` | 2.6.0 |
| `query~<regex>` | the query string matches, `?` included | both | `query~[?&]debug=` | 2.6.0 |
| `url~<regex>` | the whole URL matches | both | `url~^https?://[^/]+/feed` | 2.6.0 |
| `method:<METHOD>` | the HTTP method is that one | both | `method:POST` | 2.6.0 |
| `ua~<regex>` | the User-Agent matches; `(?i)` for any case | both | `ua~(?i)python-requests` | 2.9.0 |
| `ua-contains:<text>` | the User-Agent contains the text, any case | both | `ua-contains:curl/` | 2.9.0 |
| `header:<name>[~<regex>]` | the header is present / matches; refused on the TLS fingerprint's header (write `ja4` there) | both | `header:Sec-Fetch-Mode` | 2.6.0 |
| `cookie:<name>` | the cookie is present - its value is never read, so any client can claim it | both | `cookie:JSESSIONID` | 2.6.0 |
| `cookie-hmac:<name>` | the cookie's value was signed with `front-cache.visitor.cookie-secret` and has not expired - evidence a client cannot forge; refused on a node without the secret | both | `cookie-hmac:fc_pass` | 2.13.0 |
| `client-ip:<block>[,<block>…]` | the client's address, resolved through `front-cache.client-ip.trusted-proxies`, is in one of the blocks | both | `client-ip:10.0.0.0/8,192.0.2.7` | 2.9.0 |
| `client-ip:@<file>` | the address is in a list under `conf/`, one address or CIDR per line, read at load | both | `client-ip:@office.txt` | 2.9.0 |
| `client-ip:@lists/<file>` | the same, from `conf/lists/`, re-read while the node runs (a plugin or a job may write it) | both | `client-ip:@lists/banned.txt` | 2.13.0 |
| `client-type:<bot\|guest>` | how `bots.conf` classified the visitor | guard-rules.conf | `client-type:bot` | 2.6.0 |
| `client-type:<declared type>` | a type `bots.conf` declares with `@type`; a declared type also matches its base | guard-rules.conf | `client-type:customer` | 2.13.0 |
| `request-type:<toplevel\|include\|include-async>` | a client's own request, or an `<fc:include>` fragment re-entering the engine | both | `request-type:toplevel` | 2.8.0 |
| `edge-token` | the request carries this node's `front-cache.edge-token` - it came through the chain's edge; `!edge-token` is "reached me directly"; refused on a node without a token | guard-rules.conf | `!edge-token` | 2.11.0 |
| `ext:<name>[:<argument>]` | a plugin's condition, answered by a `decide` plugin the node runs; no answer is no match | both | `ext:geo:country=DE` | 2.13.0 |
| `ja4:<pattern>[,<pattern>…]` | the visitor's TLS fingerprint (`front-cache.tls-fingerprint.header`, from a trusted proxy) matches; `*` is a wildcard. No fingerprint is no match, negated or not | both | `ja4:t12*` | 2.16.0 |
| `ja4:@<file>` | the fingerprint is in a list under `conf/` (`@lists/<file>` re-read while running) | both | `ja4:@ja4-tools.txt` | 2.16.0 |
| `ja4~<regex>` | the 36-character fingerprint matches | both | `ja4~^t12` | 2.16.0 |
| `rate:<limit>/<window> [attributes]` | the client (or what `key=` names) already sent `<limit>` requests in this window (§5); never negated, one per rule, evaluated after the rule's other conditions | guard-rules.conf | `rate:100/10s` | 2.8.0 |
| `score:<name>>=<n>` | the score the `score` rules above added up for this request is at least `<n>`; `!` is "below" | guard-rules.conf | `score:suspicion>=3` | 2.16.0 |

Regexes are Java regexes matched with `find()` (anywhere in the value; anchor with `^`), over at most the first 8,192
characters of the value.

## 3. Actions (`guard-rules.conf`)

| written | does | example rule | since |
|---|---|---|---|
| `allow` | stops checking and lets the request through - how an exemption is written, above the rules it exempts from | `office \| client-ip:@office.txt \| allow` | 2.6.0 |
| `reject:<status> [text]` | answers a 4xx/5xx with the text (default `<status> Rejected`) and `Cache-Control: no-store` | `scanners \| uri~\.php$ \| reject:404` | 2.6.0 |
| `reject:<status> @pages/<file>` | answers a person's request with a page from `conf/pages/` carrying the request id; anyone else gets the text | `listed \| client-ip:@lists/banned.txt \| reject:403 @pages/blocked.html` | 2.17.0 |
| `redirect:<301\|302\|303\|307\|308> <target>` | sends `Location`; a target on another host must be in `front-cache.guard-rules.allowed-redirect-hosts`; placeholders in §6 | `by-ip \| host:ip \| redirect:301 https://www.example.com${uri}` | 2.6.0 |
| `challenge <provider> [else <reject:…\|redirect:…>]` | sends the visitor to the provider's page, served by a plugin under `/fc-x/`; without such a plugin acts as a dry run, or as the `else` | `no-pass \| uri~^/search ; !cookie-hmac:fc_pass \| challenge pow else reject:403` | 2.13.0 |
| `delay:<d> => <reject:…\|redirect:…>` | the same answer, held for `<d>` first | `held \| uri~^/wp-login \| delay:5s => reject:404` | 2.15.0 |
| `delay:<d>` | the slow lane: holds the request for `<d>`, then serves it; checking goes on | `slow-lane \| client-ip:@lists/slow.txt \| delay:2s..8s` | 2.15.0 |
| `pace:<n>/<window> [attributes] [else <reject:…\|redirect:…>]` | an enforced rate: within it served at once, over it held for its turn, past `max-wait` the `else` (§5) | `crawl \| client-type:bot \| pace:2/1s burst=5 max-wait=10s else reject:429` | 2.15.0 |
| `score <name> [+<n>\|-<n>]` | adds the weight (default `+1`) to the request's score `<name>`; answers nothing, checking goes on | `no-fetch-mode \| !header:Sec-Fetch-Mode \| score suspicion +2` | 2.16.0 |
| `mark` | tells observing plugins the rule matched (`guard.matched`); answers nothing, checking goes on | `admin-seen \| uri~^/admin/ ; !client-ip:@office.txt \| mark` | 2.16.0 |

## 4. Flags (`guard-rules.conf`)

| written | means | example rule | since |
|---|---|---|---|
| `dry-run` | the rule is evaluated, counted and logged (`dry-run` in the failed-requests log), and the request is left alone - every new refusing rule starts here | `ip-flood \| rate:100/10s \| reject:429 \| dry-run` | 2.6.0 |
| `on-error=allow` | required on an `allow` rule naming `ext:` or a negated `ja4`, and only there: says the exemption may not apply when the condition has no answer | `partners \| ext:geo:country=DE \| allow \| on-error=allow` | 2.13.0 |
| `trap` | a honeypot: matches a client's own requests only, and its log line names the resolved address; not on `allow`, `delay:<d>` alone, `pace:`, `score` or `mark` | `honeypot \| uri~^/no-crawl/ \| reject:404 \| trap` | 2.13.0 |

## 5. Attributes of `rate:` and `pace:`

`rate:<limit>/<window>` and `pace:<n>/<window>`: a window is `<n>s`, `<n>m` or `<n>h`, from 1 unit to 1 hour.
Attributes follow, space separated, each once.

| written | means | example rule | since |
|---|---|---|---|
| `bucket=<name>` | rules naming one bucket share one counter (one budget over several paths); a bucket has one key | `api \| uri~^/api/ ; rate:60/1m bucket=api \| reject:429` | 2.8.0 |
| `scope=<toplevel\|all>` | `toplevel` (default) counts a client's own requests; `all` counts includes too | `all-hits \| rate:600/1m scope=all \| reject:429 \| dry-run` | 2.8.0 |
| `key=<key>` | what is counted: `ip` (default), `prefix` or `prefix:<v4>,<v6>` (the network), `ip-ua`, `header:<name>`, `cookie:<name>`, `ja4` (needs a `ja4` condition in the rule) | `per-key \| uri~^/api/ ; rate:600/1m key=header:X-Api-Key \| reject:429` | 2.16.0 |
| `count-if=<outcome>` | count only requests answered `status:<code>[,<code>…]` (`404`, `4xx`) or `miss` (sent to the origin) | `probing \| rate:20/1m count-if=status:404 \| reject:429` | 2.16.0 |
| `cost=<request\|origin-time\|score:<name>>` | what each request adds: 1 (default), the time it cost the origin (the limit is then a time, `20s`, at most `17m28s`), or the request's score | `heavy \| uri~^/search ; rate:20s/1m cost=origin-time \| reject:429` | 2.16.0 |
| `burst=<n>` (pace) | requests served at once above the steady rate, 0 to 100,000 | `crawl-burst \| client-type:bot \| pace:2/1s burst=10` | 2.15.0 |
| `max-wait=<d>` (pace) | the longest a request is held for its turn (default 10s, at most 20s), then the `else` | `crawl-wait \| client-type:bot \| pace:2/1s max-wait=5s else reject:429` | 2.15.0 |
| `bucket=<name>` (pace) | rules naming one bucket share one schedule | `crawl-shared \| client-type:bot \| pace:5/1s bucket=crawlers` | 2.15.0 |
| `key=<key>` (pace) | what is paced, as for `rate:` | `crawl-net \| client-type:bot \| pace:5/1s key=prefix` | 2.16.0 |

## 6. Values

| what | written |
|---|---|
| a duration (`delay:`, `max-wait=`) | `<n>ms` or `<n>s`, at most `20s`; `delay:` also takes a range `2s..8s` (the shorter first) |
| a score name (`score`, `score:`, `cost=score:`) | lower case letters, digits and `-`, starting with a letter, at most 31 characters; a weight is 1 to 100 either way; a score is read only below a rule that adds to it |
| a challenge provider | the same shape as a score name: `pow`, `turnstile`, `presence` - offered by a plugin's manifest |
| a list file (`@<file>`) | under `conf/` (`@lists/<file>`: `conf/lists/`), one entry per line, `#` comments and blank lines skipped |
| a redirect placeholder | `${uri}` the path, `${query}` the query string with its `?`, `${url}` the full URL, `${url:enc}` the full URL URL-encoded, `${host}` the host name |
| a reject page (`@pages/<file>`) | `conf/pages/<file>`, at most 32 KiB, UTF-8, read at load and on `reload-guard-rules` |

## 7. `bots.conf` lines

| written | means | example line | since |
|---|---|---|---|
| `<substring>` | a bare line: the User-Agent contains it, any case, and the visitor is a `bot` | `bingbot` | 2.6.0 |
| `<name> \| <conditions> \| <bot\|guest>` | a rule: the conditions of §2 marked "both" | `headless \| ua~(?i)headlesschrome \| bot` | 2.9.0 |
| `<name> \| <conditions> \| <declared type>` | a rule naming a type declared above it | `customers \| cookie-hmac:fc_login \| customer` | 2.13.0 |
| `… \| dry-run` | the rule is counted and logged, and classifies nobody | `fake-googlebot \| ua~(?i)googlebot ; !client-ip:@googlebot.txt \| bot \| dry-run` | 2.9.0 |
| `@type <name> like <bot\|guest> [no-store]` | declares a visitor type, which is its base everywhere it is not named; `no-store` keeps its responses out of the cache | `@type customer like guest no-store` | 2.13.0 |

## 8. What the parser refuses

Each line is skipped at load with an `ERROR` naming it; the rest of the file loads. A node also refuses
`cookie-hmac:` without a cookie secret and `edge-token` without an edge token - `!` of either would match everyone.

| refused line | file | why |
|---|---|---|
| `t \| !rate:10/1m \| reject:429` | guard-rules.conf | `rate:` is never negated - write the rule around the over-limit case, exemptions above it |
| `t \| rate:10/1m ; rate:100/1h \| reject:429` | guard-rules.conf | one `rate:` per rule - give the other its own rule |
| `t \| rate:30/1m key=ja4 \| reject:429` | guard-rules.conf | `key=ja4` counts a browser build as one client unless a `ja4` condition names the stacks counted |
| `t \| uri~^/x \| allow \| trap` | guard-rules.conf | a trap answers the request; an `allow` records nothing |
| `t \| uri~^/x \| allow \| on-error=allow` | guard-rules.conf | the flag is for an `allow` naming `ext:` or `ja4` only |
| `t \| ext:geo:country=DE \| allow` | guard-rules.conf | an exemption on a plugin's condition must say `on-error=allow` |
| `t \| ja4:t13* \| allow \| on-error=allow` | guard-rules.conf | an exemption on a fingerprint - anyone can present a browser's |
| `t \| header:X-JA4 \| reject:403` | guard-rules.conf | the fingerprint's header is read with `ja4`, never `header:` |
| `t \| client-type:robot \| reject:403` | guard-rules.conf | a type `bots.conf` does not declare |
| `t \| score:other>=2 \| reject:403` | guard-rules.conf | a score no rule above adds to |
| `t \| host:ip \| redirect:301 https://elsewhere.example.net/` | guard-rules.conf | a redirect to a host the node does not serve |
| `t \| uri~^/x \| reject:302` | guard-rules.conf | `reject` is 4xx/5xx; a 3xx is `redirect` |
| `t \| uri~^/x \| delay:30s` | guard-rules.conf | a delay is at most 20s |
| `t \| rate:10/1m \| bot` | bots.conf | classification runs for every include too; counting belongs in the guard |
| `t \| client-type:bot \| bot` | bots.conf | circular - classification computes the type |
