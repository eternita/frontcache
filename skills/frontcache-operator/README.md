# frontcache-operator - an agent skill for operating Frontcache

Instructions an AI agent with a shell follows to operate a Frontcache node: how to reach its management API, the
rules it keeps, every management action, how to read the logs, and five playbooks -

| playbook | answers |
|---|---|
| [why-refused.md](playbooks/why-refused.md) | why a visitor got a 403, a 429, a block page or a challenge - from a request id or an address |
| [hit-ratio-dropped.md](playbooks/hit-ratio-dropped.md) | why the cache answers less than it did |
| [size-a-rate-limit.md](playbooks/size-a-rate-limit.md) | how high a `rate:` limit should be, from the request log |
| [crawler-on-the-origin.md](playbooks/crawler-on-the-origin.md) | what to do about a bot loading the origin - classify, pace, refuse |
| [prepare-an-upgrade.md](playbooks/prepare-an-upgrade.md) | the checklist for moving a fleet to a newer release |

It is plain markdown in the Agent Skills layout: [SKILL.md](SKILL.md) is what an agent
reads first (its front matter says when the skill applies), and it reads the other files when a step needs them. The
rules the agent keeps are in SKILL.md, in its own words - the important ones: it reads before anything and changes a
node only on your explicit yes, a new refusing rule goes in as `| dry-run`, and it never prints the API key.

## Install

For Claude Code, copy the directory into your skills:

```bash
git clone --depth 1 https://github.com/eternita/frontcache.git
cp -r frontcache/skills/frontcache-operator ~/.claude/skills/
```

Any other agent: point it at `SKILL.md`, or at the raw files - every link between them is relative, and every link to
the Frontcache docs is an absolute URL, so a copy works anywhere.

Then give it the edges and the key in the environment it runs commands in - never in the conversation:

```bash
export FRONTCACHE_EDGES="http://10.0.1.5:9080 http://10.0.2.5:9080"   # each node's own address, not the load balancer's
export FRONTCACHE_API_KEY=...                                          # a key with the scope `read` (below)
```

Give it a key of its own that can only read - a line in each node's `conf/management-keys.conf` (2.17.0) - and the node
refuses every change whatever the agent does; [docs/mcp.md](https://raw.githubusercontent.com/eternita/frontcache/main/docs/mcp.md)
shows how to make one. The node's `front-cache.api-key` can change everything.

An agent without a shell uses the same management API through the MCP server described there.

The skill describes the release in this repository's `main`. Each playbook starts by asking every node its release
(`get-node-stats` answers `version` as of 2.17.0) and reads each grammar feature's "since" against the oldest.

## Try it against the demo shop

[edge-examples' shop](https://github.com/eternita/edge-examples/tree/main/shop) is a store behind a Frontcache edge on
your laptop, with a traffic simulator that plays shoppers, a crawler, a scraper, a scanner and an impostor:

```bash
git clone https://github.com/eternita/edge-examples.git && cd edge-examples/shop
docker compose up -d --wait                                     # the edge on http://localhost:8080
DURATION=2m docker compose --profile traffic run --rm traffic all
export FRONTCACHE_EDGES=http://localhost:8080 FRONTCACHE_API_KEY=CHANGE_ME   # the shop's placeholder key
docker compose cp edge:/opt/frontcache-server/FRONTCACHE_HOME/logs ./edge-logs   # the logs, for the playbooks
```

Then ask the agent the playbooks' questions: *why was 203.0.113.13 refused?*, *what is loading the origin?*, *how high
should a limit on `/search` be?* The simulator's actors and the rules they meet are listed in the shop's
[traffic README](https://github.com/eternita/edge-examples/blob/main/shop/traffic/README.md). The shop pins a released
Frontcache: on one before 2.17.0 the node answers no `version` and `guard-lookup` answers a ping, which the playbooks
handle as an older node.

## Kept honest by the build

`DocsForAgentsTest` (in `frontcache-core`) fails the build when [actions.md](actions.md) does not document exactly the
actions the node answers, when any file here calls an action that is not one of them, when a rule in a
` ```guard-rules.conf ` or ` ```bots.conf ` block does not parse with the node's own parser, or when such a rule
refuses or holds a request without `| dry-run`.
