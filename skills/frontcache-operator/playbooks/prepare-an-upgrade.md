# Prepare an upgrade

**Symptom**: the person plans to move the fleet to a newer release and asks what changes, what to do first, and in
which order.

**You prepare; you never upgrade.** The output is a checklist the person runs - file by file, node by node - not a
command you run on a node.

## Ask first

- **The target release.** Never assume the newest; ask, and check it exists in the release-notes index.
- **How the nodes are installed** - container image, archive or installer, or the servlet filter inside their Java
  application ([install-guide.md](https://raw.githubusercontent.com/eternita/frontcache/main/docs/install-guide.md)
  has an upgrade and a rollback for each).
- **What reads the nodes' output**: the console (and its release), a log pipeline that parses the logs by position
  (the `log-analytics` stack, a SIEM), Prometheus alerts on Frontcache's series, plugins the nodes run.

## Steps

**0. Each edge's release** (SKILL.md, rule 1):

```bash
for e in $FRONTCACHE_EDGES; do fc "$e" get-node-stats | jq -c --arg e "$e" '{edge: $e, version: (.version // "before 2.17.0"), releaseDate,
  plugins: [.plugins[]? | "\(.id) \(.version) \(.state)"]}'; done
```

`before 2.17.0` - the node does not say. On the node: the installed directory's name (`frontcache-server-<version>`),
the container image's tag, or the core jar in the server's war -
`unzip -l server/frontcache-base/webapps/ROOT.war | grep -o 'frontcache-core-[0-9.]*'`. A mixed fleet is the
starting point to plan from: the oldest node decides what every rule may use until the last one is upgraded.

**1. Every note between the oldest release and the target.** The
[release-notes index](https://raw.githubusercontent.com/eternita/frontcache/main/docs/release-notes/README.md) has one
row per release with *Do you have to do anything?*, and its *Upgrading across several releases* section; each note is
`https://raw.githubusercontent.com/eternita/frontcache/main/docs/release-notes/<version>.md`. Read every note **after**
the oldest node's release up to and including the target - whole, in order: each release's grace periods are written
against the one before it, and nothing supports skipping one blind. From each, keep what applies to this fleet:

- what to do **before** upgrading (a property renamed or removed, a setting to add, a cache flush);
- a changed **default** - a behaviour that changes with no config change;
- a **log column** added or moved - a pipeline deployed before the nodes;
- an **ordering** rule - nodes before pages, nodes before the console, or the reverse;
- what the release **refuses at load** that it did not before.

**2. This fleet's config, against those notes** - on each node, without printing a secret (`frontcache.properties`
holds the API key and other secrets: list its keys, never its values):

```bash
grep -oE '^[a-z0-9][a-z0-9.-]*' conf/frontcache.properties | sort       # the keys this node sets
ls conf/ conf/lists/ 2>/dev/null                                          # the files it has
```

and over the management API, `get-guard-config`, `get-bots-config` and each plugin's `get-plugin-config` with
`redacted=true` - used only when the answer says `redacted: true`; an older node answers the file with its secrets, so
there ask the person to look. Match every key and file a note names.

**3. Lines the node skips today.** A rule line an older node refused at load is in its `error.log` since its last start:

```bash
grep -hE 'Skipping (guard rule|bot rule|type declaration)' logs/error.log | sort | uniq -c
```

**A line the new release accepts starts acting the moment the node is upgraded** - a rule written ahead of its release,
forgotten since. Each such line is either removed before the upgrade or rolled out like a new rule: with `| dry-run`
(SKILL.md, rule 3). And the reverse: a line the new release refuses is named in its note.

**4. The grammar, for rules written after it.** Rules using the target release's grammar (the grammar page's "since")
wait until **every** node runs it: an older node refuses the line and runs the rest of its file without it.

## What to propose

The checklist, in the order it is run - for this fleet only, each item naming its file, node or system and the note it
comes from:

1. **Before**: config edits the notes require (each a change with its own yes); the log pipeline or the console first,
   where a note says so; the backup the install channel's rollback needs.
2. **One node first** - out of the balancer or the least loaded - upgraded by the install guide's steps for its channel.
3. **Its check** before the next: `get-node-stats` answers the target `version`; `error.log` has no new `Skipping`
   line; `get-guard-rules` lists as many rules as before the upgrade; the hit ratio and the failed-requests log look as
   they did (the hit-ratio playbook's step 1). Any change is a reason to stop and roll back that node.
4. **The rest**, one at a time or in small groups, the same check after each.
5. **After**: rules that wait for the new grammar (step 4), each `| dry-run` first.

Say what you did not check: a note you could not fetch, a node you could not reach, a config you did not see.

## Undo

The install guide's rollback for the channel - the previous release beside the new one, `conf/` carried across, never
overwritten by a new bundle's.
