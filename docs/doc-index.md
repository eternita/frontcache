# Doc Index


| |                                                                                                                         |
| --- |-------------------------------------------------------------------------------------------------------------------------|
| **See it** | [Interactive walkthrough](demo/) — the request path, fragments, hits, invalidation, guard, topologies, cost |
| **Understand security** | [Security concepts](security-concept.md) — classification, guard rules, verdicts, evidence a client cannot forge |
| **Understand cache** | [Cache concepts](cache-concept.md) — fragment caching, request lifecycle, ...                                  |
| **Bot Management** | [Guard rules](guard-getting-started.md) — reject junk traffic and rate-limit one loud client before either costs anything |
| **Look up the grammar** | [Guard and bots grammar](guard-grammar.md) — every condition, action and flag on one page, with the release each appeared in |
| **Operate it with an agent** | [Operator skill](../skills/frontcache-operator/) — an agent skill: the management actions, the logs, and five playbooks an AI agent follows against your nodes |
| **Connect an agent** | [MCP server](mcp.md) — the management API as MCP tools for Claude Code, Gemini CLI or any other client, read-only unless you allow more |
| **See the payoff** | [Value proposition](value.md) — measured A/B: 6.1x throughput, 98.7% less origin load |
| **Measure it yourself** | [Benchmark harness](../benchmark) — replay your own request log against your own node |
| **Install it** | [Install guide](install-guide.md) — library, archive, installer script, or container                                    |
| **Download it** | [Downloads](downloads.md) — direct links to every artifact for 2.17.0 and 2.16.0, and their checksums |
| **See what changed** | [Release notes](release-notes/) — 2.7.0, 2.8.0, 2.9.0, 2.10.0, 2.11.0, 2.12.0, 2.13.0, 2.14.0, 2.15.0, 2.16.0 and 2.17.0: what breaks, what to do, what kept its old name |
| **Run it in containers** | [Docker options](docker.md) — server, console, nginx front door, or the ELK stack                            |
| **Choose a topology** | [Deployment use cases](deployment-usecases.md) — filter, standalone proxy, or multi-region                              |
| **See it work** | [Edge Supply](https://github.com/eternita/edge-examples/tree/main/shop) — a demo store and a tutorial for caching and the guard: one `docker compose up`, the origin in Node, Python, Go, Rust, PHP or Java |
| **Tell it what to cache** | [HTTP headers](http-headers.md) — the header contract an origin drives caching with, in any language                 |
| **...from a Java app** | [JSP tags](jsp-tags.md) — `fc:component` and `fc:include`, the tag form of those headers                            |
| **...for a grid or a list** | [Include combining](include-combining.md) — batch the fragments one page is missing into a single origin call |
| **Stop one loud client** | [Rate limiting how-to](rate-limit-howto.md) — per-IP `rate:` rules step by step, with the behaviour of each scenario spelled out |
| **Survive a bad origin** | [Resilience command flow](resilience-command-flow.md) — how every origin call is circuit-broken, and what serves a fallback |
| **Lock it down** | [Security](security.md) — the api key, what replaced the management port, and the blast radius                  |
| **Put it behind nginx** | [Front door](https://github.com/eternita/edge-examples/tree/main/front-door) — nginx on 80/443 in front of Frontcache, as containers or on a VM                 |
| **Watch it** | [Console and dashboards](console-dashboards.md) — the console UI, and getting metrics into Prometheus / Grafana / OTLP  |
| **Find the network behind it** | [search-cidr how-to](search-cidr-howto.md) — aggregate a request log into CIDR blocks, then feed them to `bots.conf` / `guard-rules.conf` |
| **See what it is doing** | [Log analytics](../log-analytics) — pull the logs into Elasticsearch + Kibana, with four ready-made dashboards |
