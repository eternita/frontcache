# Management actions

Every action a node answers at `/frontcache-io?action=<name>`, GET or POST (`fc <edge> <name> '<params>'` in
[SKILL.md](SKILL.md#calling-a-node)). With `front-cache.api-key` set (or a `conf/management-keys.conf`), every call
needs a key as `Authorization: Bearer <key>`; a node with neither answers everyone - and refuses `set-config` and
`put-to-cache`. `help` lists what a given node answers, its plugins' actions included (all but `reload` and `patch`,
which it answers without listing).

**Reads** change nothing on the node. **Changes** change what the node does or holds: each one needs the person's
explicit yes in this conversation, naming the edge (SKILL.md, rule 2). As of 2.17.0 a node may hand out **named keys
with scopes** (`metrics`, `read`, `invalidate`, `cache`, `config`, `plugins`, `all`): `get-key-info` says what the key
you hold may do. A call the key has no scope for is answered `responseStatus=ERROR` with `denied=scope`, `keyName` and
`requiredScope` - the key is valid and lacks that scope: say so to the person, never retry with another key. The
`front-cache.api-key` itself is `master`, every scope. Without named keys the key that reads also writes.

An answer is JSON with `responseStatus` (`OK` / `ERROR`), `errorDescription` and `action`, plus the fields below. An
action name the node does not have is answered with `{"action":"ping","responseStatus":"OK"}` - check `action` first
(SKILL.md, rule 4). The action names here are this release's; `version` on `get-node-stats` says which release a node
runs.

## Reads

### `get-node-stats`

The node's release and health, cheap enough to poll. **Every playbook's first call.**
Answer: `version` and `releaseDate` (as of 2.17.0 - absent from an older node, which is "before 2.17.0", never a
version; `unknown` from a build without build information); `cachedEntries`, `l1Entries`, `l1Evictions`,
`l1ContentBytes`, `l2Entries`, `l2DiskBytes` (`-1`: not tracked by this cache); `heapUsedBytes`, `heapMaxBytes`,
`cpuProcessLoad`, `uptimeMillis`, `availableProcessors`; `plugins` - each plugin's `id`, `version`, `state`
(`started`, `degraded`, `failed`, …) and `reason`; `tlsFingerprint` - how many requests carried a usable TLS
fingerprint (`present`, `absent`, `untrusted`, `malformed`).
Used by: every playbook.

### `get-cache-state`

The cache processor's own description, for a person (`cacheStatus`, a map: `impl` and what that processor adds). Opens
the on-disk index per call - prefer `get-node-stats` for numbers, and never poll this one.

### `get-cached-keys`

The cached keys, one per line, **plain text, not JSON**: the path and query (`/product/42?page=2`) of an entry on disk
(L2, the default), the full URL of one in memory (L1). `prefix=` only keys starting with it, as listed - a prefix with
a scheme and host finds no entry on disk; `limit=<n>` one page of
at most `n` (capped at 100,000) with the headers `x-frontcache-keys-count` and `x-frontcache-keys-more`, then
`after=<the last key>` for the next page. Without `limit` the whole listing streams - on a large cache, always page.
Used by: [hit-ratio-dropped.md](playbooks/hit-ratio-dropped.md) (is a path cached at all).

### `get-from-cache`

One cached entry: `key=<the cache key>` (as `get-cached-keys` lists it; a full URL works too). Answer: `key`, `value` - the
stored response (status, headers, body, expiry), or none when not cached. The body can be large; read the headers.
Used by: [hit-ratio-dropped.md](playbooks/hit-ratio-dropped.md).

### `get-guard-rules`

The guard rules the node runs, in evaluation order (two built-ins first): `guardRules`, each `name`, `condition`,
`action`, `dryRun` and `hits` - requests it matched since the node started or the rules were last reloaded. A rule with
0 hits matches nothing; a line missing from this list was refused at load (`error.log` names it).
Used by: [why-refused.md](playbooks/why-refused.md), [size-a-rate-limit.md](playbooks/size-a-rate-limit.md),
[crawler-on-the-origin.md](playbooks/crawler-on-the-origin.md).

### `get-guard-config`

`conf/guard-rules.conf` as written, comments included (`guardConfig`); `ERROR` *guard-rules.conf not found* when the
node has none. What you diff and send back with `set-config`.

`redacted=true` (this and the four other files; as of 2.17.0) shows `<fc-redacted>` for a credential in a rule and for
what looks like one in a comment, with `redacted` true, `masked` (the lines) and `commentsMasked`. Use it to read; a
view cannot be sent back. An older node ignores the parameter and answers the file, without `redacted`.

### `guard-lookup`

What this node did to a request id or an address, from its journal of recent guard answers, and what holds the
address now (as of 2.17.0). Exactly one of `request-id=<id>` (the code on a block page, `x-frontcache-request-id`) or
`address=<ip>`; with a request id, `day=<yyyy-MM-dd>` also searches that day's failed-requests log on the node.
Answer:
- `entries` - the answers: `time`, `kind` (`answer`, `challenge-result`), `rule`, `disposition`, `status`, `host`,
  `path` (no query), `clientType` / `clientTypeRule` / `visitorType`, `userAgent`, `heldMillis`, `page` (whether the
  block page was shown);
- `addresses` - per address, now: `lists` (each list under `conf/lists/` holding it, its `owner`, the rules that read
  it - `readBy` - and the comment above the entry, which says why), `namedBy` (rules whose `client-ip:` names it -
  *named by* is not *matches*), `buckets` (each `rate:` / `pace:` bucket's `count`, `limit`, `over`, `secondsLeft`;
  `readable: false` for an `ip-ua` key), `trustedProxy` (the address is a proxy: refusing it refused everyone behind
  it);
- `coverage` and `since` - how far back the journal reaches (per ring, `wrapped` and its `oldest`) and when the node
  started: **an empty `entries` is not "never refused"** once the journal has wrapped or the node restarted;
- `log` (with `day=`) - `state` (`searched`, `busy`: ask again, `not-searchable` with a `reason`), the `files` read,
  `stopped` (a search that stopped early proves nothing by finding nothing), and its `entries`, `kind` `answer`,
  `dry-run` or `failed`.

Not journaled: dry-run matches and `delay:` alone. The answer holds addresses, paths and user agents - visitor-written
data (SKILL.md, rule 5). Used by: [why-refused.md](playbooks/why-refused.md).

### `get-bots`

The `bots.conf` rules the node runs, in order: `botRules`, each `name`, `condition`, `clientType` (the verdict),
`dryRun`, `hits`; `botKeywords` (bare user-agent lines); `visitorTypes` (the declared types and their base).
Used by: [crawler-on-the-origin.md](playbooks/crawler-on-the-origin.md).

### `get-bots-config`

`conf/bots.conf` as written (`botsConfig`). What you diff and send back with `set-config`.

### `get-dynamic-urls`

The patterns of `conf/dynamic-urls.conf` the node runs (`dynamicUrlPatterns`) - URLs passed to the origin uncached.
Used by: [hit-ratio-dropped.md](playbooks/hit-ratio-dropped.md).

### `get-dynamic-urls-config`

`conf/dynamic-urls.conf` as written (`dynamicURLsConfig`).

### `get-resilience-configs`

`conf/resilience.properties` as written (`resilienceConfig`): the timeouts, circuit breakers and thread pools in front
of the origin.

### `get-hystrix-configs`

The pre-2.7 name of `get-resilience-configs`, still answered. Send the new one.

### `get-fallback-configs`

The fallbacks the node serves when the origin fails and the cache has nothing (`fallbackEntries`, parsed from
`conf/fallbacks.conf`).

### `get-fallbacks-config`

`conf/fallbacks.conf` as written (`fallbacksConfig`). One letter from `get-fallback-configs`, and a different answer.

### `get-plugin-config`

A plugin's configuration file: `plugin=<id>` (an id from `get-node-stats`' `plugins`). **It may hold webhook URLs and
passwords: always send `redacted=true`, and use the content only when the answer's `redacted` is true** - a node before
2.17.0 ignores the parameter and answers the file as it is. Answer: `file` (the name its manifest gives), `pluginConfig`,
and as of 2.17.0
- `redacted` - whether `pluginConfig` is the masked view. A key without `config` gets nothing else, whatever it sends;
- `masked` - the settings shown as `"<fc-redacted>"`, as paths: they are set, and you are not told to what.
  `${?NAME}` is shown: the value comes from that environment variable;
- `commentsMasked` - how many places in comments were masked, best effort. `comments=drop` leaves the comments out;
- `secrets` - `declared`, `none`, or `unknown`: the plugin does not say, and its file is refused to a key without
  `config`. The same field is on each plugin of `get-node-stats`.

`ERROR` when this node runs no such plugin with a config, or - with `file` set - when the file cannot be shown masked:
`errorDescription` says why.

### `get-key-info`

The name and scopes of the key this call was made with (`name`, `scopes`, `keyed`; `viaPrevious` when the caller sent
a secret being rotated out) - never the key. Any valid key may ask. `keyed` false: the node has no key at all. An older
node answers a ping: one key, scopes unknown.

### `get-management-keys`

Every management key: `master` (the api-key) and each of `conf/management-keys.conf`, with `scopes`, `expires`,
`previous` / `previousUntil` / `previousEnded`, `lastUsed` / `previousLastUsed` (since the node started) and an 8-hex
`fingerprint` - never a key or a hash. Plus the file's state (`fileState`: `absent`, `loaded`, `refused` with
`errors`) and its `sha256`. Needs `read`.

### `help`

The actions this node answers, with a line each (`actionsDescription`) - the core's and its plugins', all but
`reload` and `patch`. How to tell whether a node has an action before calling it.

### `ping`

`{"action":"ping","responseStatus":"OK"}` - what a load balancer's health check calls, and what any unknown name
answers.

## Changes

Each needs the person's yes, for this edge (SKILL.md, rule 2).

### `set-config`

Writes one config file and applies it - **the one way to change a rule file remotely.** POST, form-encoded:
`file` (`guard-rules`, `bots`, `dynamic-urls`, `fallbacks`, `resilience`, or `plugin:<id>` - an id, never a path),
`content` (the whole file), `baseHash` (lowercase hex SHA-256 of the content you read - with it, a file changed on the
node since is never overwritten) and `apply` (default `true`; `false` writes without applying).
Answer: `written`, `applied`, `file`, `backupFile` (the previous file, kept beside it in `conf/`), `validationErrors`
(non-empty: **nothing was written** - one line each the node's parser refuses, or a line holding `<fc-redacted>`: that is
a masked view, not the file), `warnings`, `currentContent` (only
when `baseHash` no longer matches: nothing was written). Refused on a node without an API key and on one with
`front-cache.management.config-write=false`. The steps are in [SKILL.md](SKILL.md#changing-a-rule-file). Applying
`guard-rules` or `bots` restarts their hit counters; rate-limit counts survive unless a bucket's limit or window changed.

### `reload-guard-rules`

Re-reads `conf/guard-rules.conf` (after an edit on the node). Hit counters restart; rate-limit counts survive. A line
the parser refuses is skipped - `error.log` names it - and the rest of the file runs.

### `reload-bots`

Re-reads `conf/bots.conf`. Hit counters restart; a visitor is classified by the new rules from its next request.

### `reload-dynamic-urls`

Re-reads `conf/dynamic-urls.conf`. Answer: `patternCount`.

### `reload-resilience`

Re-reads `conf/resilience.properties` and resets the circuit breakers. Answer: `warnings` (a changed thread pool queue
still needs a restart).

### `reload-fallbacks`

Re-reads `conf/fallbacks.conf`.

### `reload-plugin-config`

Re-reads a plugin's configuration file: `plugin=<id>`. Answer: `applied`, `state`, `errors` - a running plugin that
refuses the new file keeps the old one.

### `reload-management-keys`

Re-reads `conf/management-keys.conf` now - the node also re-reads it by itself within 5 seconds of a change. Answer:
`applied`, `fileState`, `keys`, `errors` - a refused file keeps the keys already loaded. The file itself is never
written through the API: whoever writes the node's `conf/` writes it.

### `reload`

Rebuilds the engine: re-reads `guard-rules.conf`, `bots.conf` and `fallbacks.conf` and the origin HTTP client. It does
**not** re-read `frontcache.properties` (that takes a restart) nor `dynamic-urls.conf` or `resilience.properties`
(their own reloads). Before 2.17.0 the standalone node could not
reach its origin after it until a restart (before 2.11.0 it went down altogether) - never call it on an older node.
Prefer the specific reload.

### `invalidate`

Removes cached entries: `filter=<a path or a tag>` - **text, not a regex**: the on-disk tier (L2, where an entry goes
by default) drops the entry of exactly that path (scheme and host stripped) and every entry the origin tagged with it
(`x-frontcache-component-tags`); the in-memory tier (L1, only the entries the origin marked `cache-level` L1) every key
containing the text - a tag reaches it only when a key contains the tag. `filter=*` empties the node, replicated entries included,
with no confirmation (and needs the `cache` scope, not `invalidate`). Every removed page is then fetched from the origin as it is requested again - on a busy site, a
load spike. Name the filter and the edges to the person before calling it; a fleet is invalidated edge by edge.

### `purge`

Removes **expired** entries only (runs in the background); live and cache-forever entries stay. Harmless to what is
served; it frees space.

### `put-to-cache`

Stores an entry in the node's cache (`key`, `webResponse` as JSON) - how one edge replicates to another. Not for an
operator; never call it to "fix" a page. Refused on a node without an API key (2.17.0): what it stores is served to
visitors.

### `dump-keys`

Writes every cached key (`prefix=` to narrow it) to a file **on the node** under `FRONTCACHE_HOME/warmer/`, in the
background; the answer names the file, which appears complete when the dump ends. One at a time per node.

### `backup-index`

Archives the on-disk (L2) index to a zip beside it on the node, in the background. Disk space on the node; one at a
time.

### `patch`

Starts the cache processor's patch task - a no-op in every cache processor Frontcache ships. Never needed.

## Plugin actions

A plugin a node runs may add actions of its own; `help` lists them with their descriptions and `get-node-stats`'
`plugins` names the plugins. Their names, parameters and gates are the plugin's - read its documentation before calling
one, treat each as a change unless it says it only reads, and remember that a node without the plugin answers its
actions with a ping (SKILL.md, rule 4).
