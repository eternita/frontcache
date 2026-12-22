## Frontcache = [bot defense + fragment cache] x edge side

#### Get started

|                       |                                                                                                                                                                                                             |
|-----------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| **See it on YouTube** | [Concept Intro (5min)](https://www.youtube.com/watch?v=Kjyeih0d9qY),  [Demo with www.hobbyray.com (13min)](https://www.youtube.com/watch?v=5RcZPcZgwFI)                                                     |
| **Understand security** | [Security concepts](docs/security-concept.md) — classification, guard rules, verdicts, unforgeable evidence                                                                                                 |
| **Understand cache**  | [Cache concepts](docs/cache-concept.md) — fragment caching, request lifecycle, ...                                                                                                                          |
| **Bot Management**    | [Guard rules](docs/guard-getting-started.md) — reject junk traffic and rate-limit one loud client before either costs anything                                                                              |
| **Operate it with an agent** | [Operator skill](skills/frontcache-operator/) — playbooks an AI agent follows: why a visitor was refused, a dropped hit ratio, sizing a rate limit, a crawler on the origin, an upgrade
| **Connect an agent**  | [MCP server](docs/mcp.md) — ask Claude Code, Gemini CLI or any other MCP client about your nodes; read-only unless you allow more
| **Install it**        | [Downloads](docs/downloads.md) — [Install guide](docs/install-guide.md) — library, archive, installer script, or container                                                                                  |
| **Choose a topology** | [Deployment use cases](docs/deployment-usecases.md) — filter, standalone proxy, or multi-region                                                                                                             |
| **See it work**       | [Edge Supply](https://github.com/eternita/edge-examples/tree/main/shop) — a demo store and a tutorial for caching and the guard: one `docker compose up`, the origin in Node, Python, Go, Rust, PHP or Java |
| **Read more**         | [Documentation index](docs/doc-index.md) , [Release notes](docs/release-notes/)                                                                                                                             |


#### Features

* Reduce server response time for dynamic pages 

* Reduce backend load dozen times! 
   
* Increase application's resilience

* Bot Management / Defense

#### Bot management config samples

```sh
# conf/guard-rules.conf — first match wins.
# Your exemptions (monitoring, verified crawlers) go first.
banned | client-ip:@lists/banned.txt | delay:3s..8s => reject:403 Forbidden

honeypot | uri~^/no-crawl/ | reject:404 Not Found | trap

challenge-verify | uri~^/fc-x/challenge/verify ; rate:10/1m | reject:429

search-challenge | uri~^/search ; client-type:guest ; !cookie-hmac:fc_pass ; rate:30/1m | challenge pow
```


![Alt](docs/images/edge-how-it-works.png "Edge = Guard + Frontcache")

![Alt](docs/images/how-it-works-details.png "Frontcache overview")




#### Build from source

This repository is the product source as well as its documentation: `frontcache-core` (the engine),
`frontcache-server` (the standalone proxy), `frontcache-console`, `frontcache-agent`, `frontedge-mcp` (the MCP
server) and the end-to-end suite `frontcache-tests`. A JDK 25 is the only prerequisite (`node`, when present, also runs the
console's JavaScript tests).

```sh
./gradlew build      # compile, unit tests, license-header and third-party-license checks
./gradlew dist       # the server, console and MCP server bundles, under */build/distributions
./tests.sh           # the end-to-end suite (starts two embedded Jetty nodes and a console)
```

The runnable examples (the Edge Supply demo store and its tutorial, the nginx front door) live in a repository of their own,
[eternita/edge-examples](https://github.com/eternita/edge-examples), and do not build against this source:
they consume the published artifacts, exactly as an application would.


#### License

Frontcache is licensed under the [Apache License 2.0](LICENSE); see [NOTICE](NOTICE) for the
third-party material in the source tree. Frontcache Pro - additional modules that plug into the same
node and console - is available under a commercial license and is not part of this repository or of
any distribution built from it.

Commercial support and Pro features: [Eternita Edge](https://www.eternita.co/frontcache.html).
