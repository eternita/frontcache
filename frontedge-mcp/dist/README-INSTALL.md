# frontedge-mcp — install

The Frontcache management API as MCP tools: a program that an MCP client (Claude Code, Gemini CLI, any other) starts as
a subprocess, so an AI agent can look at your Frontcache nodes. It only reads unless you start it with a switch.

```
bin/frontedge-mcp         the launcher
lib/                      its libraries
conf/frontedge-mcp.conf   a sample config: node names, a key per node, what may be changed
```

## 1. Prerequisites

A **Java 25** runtime: `JAVA_HOME`, or `java` on the path. Without one, use the container image
`pavlikovskiy/frontedge-mcp`. There is no Windows launcher; use the container there.

## 2. Make a key that can only read

```bash
KEY="fck_$(openssl rand -hex 32)"; echo "$KEY"; printf %s "$KEY" | sha256sum
```

Put the hash into `conf/management-keys.conf` of each node (2.17.0 or later):

```
mcp-ops | read | sha256:<the hash printed above>
```

With this key the node refuses every change, whatever the agent does. Give the agent this key, not the node's
`front-cache.api-key`, which can change everything.

## 3. Connect a client

```bash
export FRONTCACHE_EDGES="http://10.0.1.5:9080 http://10.0.2.5:9080"   # each node's own address
export FRONTCACHE_API_KEY=fck_...                                     # the secret from step 2
claude mcp add frontedge -- "$PWD/bin/frontedge-mcp"
```

Or name the nodes in a file: edit `conf/frontedge-mcp.conf`, keep it readable by you alone, and add
`--config /full/path/to/frontedge-mcp.conf`.

Then ask the agent to list your edges. `enforcedBy: node` means that the node itself keeps it read-only.

## 4. Allow a change

`--allow invalidate,config` offers the tools that remove cached pages and write rule files. The key needs the same
scopes. Everything else - the tools, the switches, other clients, troubleshooting - is in
https://github.com/eternita/frontcache/blob/main/docs/mcp.md

---

License: Apache-2.0 - see LICENSE, NOTICE and THIRD-PARTY-NOTICES.txt in this bundle.
