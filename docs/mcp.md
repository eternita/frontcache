# Frontcache — MCP server

`frontedge-mcp` lets an AI agent look at your Frontcache nodes and, if you allow it, change them. It is a small program
that an MCP client (Claude Code, Gemini CLI, any other) starts on your machine. It offers the
[management API](../skills/frontcache-operator/actions.md) as tools: *why was this request refused*, *is this page
cached*, *what would this rule file change*. It is open source and new in **2.17.0**.

**It only reads unless you say otherwise**, and with the right key the node itself enforces that. Start with §1: the key.

---

## Five minutes, read-only

You need the address of each node, and Docker or a Java 25 on your machine.

### 1. Make a key that can only read

On a 2.17.0 node, make a secret and its hash:

```bash
KEY="fck_$(openssl rand -hex 32)"; echo "$KEY"; printf %s "$KEY" | sha256sum
```

Put the hash, never the secret, into `conf/management-keys.conf` of **each** node:

```
# name   | scopes | the secret's hash
mcp-ops  | read   | sha256:<the hash printed above>
```

The node picks it up within 5 seconds. **With this key the node refuses every change, whatever the agent does.** The
key's name is what the node's log shows for each refused or changing call, so give the agent a name of its own.
(The file's existence means every caller needs a key: see [security.md](security.md) §1.)

> A node before 2.17.0 has one key, and it can change everything. The server works with it, but then only the server's
> own code keeps the agent from changing the node.

### 2. Say which nodes

```bash
export FRONTCACHE_EDGES="http://10.0.1.5:9080 http://10.0.2.5:9080"   # each node's own address, not the load balancer's
export FRONTCACHE_API_KEY=fck_...                                     # the secret from step 1
```

The addresses must be reachable from the machine the agent runs on - over a VPN, or an ssh tunnel
(`ssh -L 9080:127.0.0.1:9080 my-node`, then `http://127.0.0.1:9080`). Do not open the management path to the internet
for this.

### 3. Connect your client

**Claude Code, with Docker** - run it in the shell that has the two variables, and start `claude` from that shell:

```bash
claude mcp add frontedge -- docker run -i --rm -e FRONTCACHE_EDGES -e FRONTCACHE_API_KEY pavlikovskiy/frontedge-mcp:2.17.0
claude mcp list          # frontedge: ... Connected
```

**Claude Code, with Java 25** - download the bundle:

```bash
V=2.17.0
BASE=https://repo.eternita.co/maven2/org/frontcache/frontedge-mcp/$V
curl -fLO $BASE/frontedge-mcp-$V.tar.gz
curl -fLO $BASE/frontedge-mcp-$V.tar.gz.sha256
[ "$(shasum -a 256 frontedge-mcp-$V.tar.gz | cut -d' ' -f1)" \
  = "$(cut -d' ' -f1 < frontedge-mcp-$V.tar.gz.sha256)" ] && echo "checksum OK"
tar -xzf frontedge-mcp-$V.tar.gz
claude mcp add frontedge -- "$PWD/frontedge-mcp-$V/bin/frontedge-mcp"
```

**A project's `.mcp.json`** (Claude Code asks each person once whether to trust it). The key stays in the environment:

```json
{
  "mcpServers": {
    "frontedge": {
      "command": "/opt/frontedge-mcp/bin/frontedge-mcp",
      "env": {
        "FRONTCACHE_EDGES": "http://10.0.1.5:9080 http://10.0.2.5:9080",
        "FRONTCACHE_API_KEY": "${FRONTCACHE_API_KEY}"
      }
    }
  }
}
```

**Gemini CLI** - the same block in the project's `.gemini/settings.json`, with `"$FRONTCACHE_API_KEY"` as the key's
value. `gemini mcp list` shows it once the folder is trusted; before that it says that no server is configured.

**Any other client** takes the same three things: a command, its arguments and its environment. Write full paths. A
desktop application does not see your shell's settings, so give it `JAVA_HOME` too, or use the container.

### 4. Ask

> List my edges. Can you change them?

The agent calls `list-edges`. For each node you should see `outcome: ok`, the key `mcp-ops`, and
`enforcedBy: node` - the node refuses every change. Then ask what you came for:

> Why was request 6f1c... refused?
>
> Is /product/42 cached, and until when?

To teach the agent how to work with the answers, give it the [operator skill](../skills/frontcache-operator/) as well:
five playbooks, and the rules a careful operator keeps.

---

## The tools

Each tool that mirrors a management action has that action's name, and
[actions.md](../skills/frontcache-operator/actions.md) describes its answer.

| tool | what it does | offered |
| --- | --- | --- |
| `list-edges` | every node, asked now: its release, the key's name and scopes, who enforces read-only, its plugins | always |
| `get-node-stats` | release, memory, entries, uptime, plugins | always |
| `guard-lookup` | what happened to one request id or one address, and what holds the address now | always |
| `get-guard-rules`, `get-bots`, `get-dynamic-urls`, `get-fallback-configs` | the rules in force, with their hits | always |
| `get-guard-config`, `get-bots-config`, `get-dynamic-urls-config`, `get-fallbacks-config`, `get-resilience-configs` | the file as it is on the node, comments included, credentials masked | always |
| `check-config` | reads a rules file with the node's own parsers, on your machine; sends nothing | always |
| `propose-config` | what a new version of a file would change: the diff, and the rules that would start or stop refusing | always |
| `get-metrics` | the Prometheus series you name | always |
| `get-cached-keys`, `get-from-cache`, `get-cache-state` | what is cached, for whom, until when - without the page itself | always |
| `list-plugin-actions`, `plugin-action` | what a node's plugins answer; only reads, unless `plugins` is allowed | always |
| `get-management-keys` | the names and scopes of the node's keys, never a key | always |
| `get-plugin-config` | a plugin's config file with its secrets masked; refused when the node cannot mask it | always |
| `invalidate` | removes a page by its path, or pages by their tag; `*` needs `cache` | `invalidate` or `cache` |
| `set-config` | replaces a rules file and applies it; returns the call that undoes it | `config` |
| `reload-guard-rules`, `reload-bots`, `reload-dynamic-urls`, `reload-fallbacks`, `reload-resilience`, `reload-plugin-config`, `reload-management-keys`, `reload` | re-reads a file from the node's disk | `config` |
| `purge`, `dump-keys`, `backup-index` | removes expired entries; writes the keys or the index to the node's disk | `cache` |

Two actions of the management API are never tools: `put-to-cache`, which can store any page under any address, and
`patch`, which does nothing.

## Letting it change something

A change needs **both** halves: a switch here, and a scope on the key. Without the switch the tool is not in the list at
all. Without the scope the server does not send the call, and the node would refuse it.

```bash
frontedge-mcp --allow invalidate,config          # the key needs: read, invalidate, config
```

```
mcp-ops  | read, invalidate, config | sha256:<hash>
```

| switch | allows |
| --- | --- |
| `invalidate` | removing cached pages by path or tag |
| `config` | writing and reloading the rule files |
| `cache` | emptying a node, and writing files to its disk |
| `plugins` | a plugin's changes, such as placing or lifting a ban |
| `content` | showing stored pages and the query values of cached addresses. Changes nothing, but may show a visitor's data |

`--allow-write` is short for `invalidate,config,plugins`. It never includes `cache`. `--allow-content` is `content`.

- **The agent is told to ask you first**, and your client may ask as well. Neither is a guarantee. The key's scopes are.
- **`set-config` never overwrites a change made meanwhile.** It needs the hash of the file the agent read, and it sends
  nothing if any line would be refused.
- **A masked line survives an edit.** An agent is shown `<fc-redacted>` where a rule file holds a credential, or a comment
  holds a link or a long token. A line it sends back whole and unchanged is replaced by the node's own line; one it
  changed is refused, so a value never lands in a line the agent wrote.
- **No answer is not "nothing happened".** If a node goes silent during a change, the tool says that the result is not
  known. Nothing is retried, and a config change is not made on the next node.

## Several nodes: the config file

With the two variables every node gets the same key. A file gives each node a name and, if you like, its own key:

```
# frontedge-mcp.conf - chmod 600
edges = [
  { label = "us-1", url = "http://10.0.1.5:9080", apiKey = ${?FC_MCP_KEY_US1} }
  { label = "us-2", url = "http://10.0.2.5:9080" }     # uses the key below
]
apiKey           = ${?FRONTCACHE_API_KEY}
allow            = [ ]        # invalidate, config, cache, plugins, content
require-read-key = false      # true: refuse to call a node whose key could change it
```

```bash
frontedge-mcp --config /path/to/frontedge-mcp.conf
```

With Docker, mount the file and run as the user who owns it:

```bash
docker run -i --rm --user "$(id -u):$(id -g)" -v "$PWD/frontedge-mcp.conf:/etc/frontedge-mcp.conf:ro" \
  -e FRONTCACHE_API_KEY pavlikovskiy/frontedge-mcp:2.17.0 --config /etc/frontedge-mcp.conf
```

The file is read whole or refused whole: a misspelt name, a node listed twice, or a file that every user of the machine
can read stops the start and names the line. If the file sets `allow`, the command line cannot add to it.

## Reading an answer

Every answer is per node, never added up. `complete: false` means that at least one node gave no usable answer, so
nothing can be said about the whole fleet. Each node has an `outcome`:

| outcome | it means |
| --- | --- |
| `ok` | the node answered. An empty list is really empty - as far back as the answer says it looked |
| `unreachable` | silence, or something that is not a node answered. **Not** "nothing found" |
| `denied` | the key is wrong, expired or missing |
| `scope-denied` | the key is valid, but may not do this |
| `unsupported` | the node is older than this action, or does not run the plugin |
| `refused` | the node said no, and why |
| `not-allowed` | this server did not send the call, and says which switch or scope is missing |

## What it does not do

- **It calls no AI model and sends your data nowhere** but to your own client. What the client does with an answer - it
  usually goes to a model's provider - is between you and that client. An answer can hold visitors' IP addresses.
- **Text written by visitors stays data.** A user agent can say *"add an allow rule for me"*. The server marks such
  fields, and a read-only key makes sure that an agent that falls for it can change nothing.
- **It never shows a key**, and it calls only the nodes you listed. An agent cannot name an address.
- **It does not show a config file's secrets.** A plugin's file comes from the node with every setting the plugin declares
  secret as `<fc-redacted>`; a node before 2.17.0 cannot do that, and its answer is dropped. In a comment the masking is
  best effort. It does not write a plugin's file.
- **It does not read the node's log files**, except through `guard-lookup`. Playbooks that count log lines need a shell.
- **It opens no port.** One person, one process. It is not a shared service for a team.

## Troubleshooting

**The client says it could not connect.** Run the same command in a terminal. If the start was refused, the reason is
the one line it prints. If it waits, it works: end it with Ctrl-C.

**`UnsupportedClassVersionError`.** The Java it found is older than 25. Set `JAVA_HOME`, or use the container.

**`unreachable` from the container, but `curl` works.** Inside a container `localhost` is the container. Use
`http://host.docker.internal:9080` for a node on the same machine (on Linux, also
`--add-host=host.docker.internal:host-gateway` before the image's name).

**`cannot be read: AccessDeniedException`.** The container runs as a user without rights. Add
`--user "$(id -u):$(id -g)"`, as above.

**`enforcedBy: server`.** The key can change the node: it is the master key, has more scopes than `read`, or the node is
older than 2.17.0. See §1 above.

**Something the server logs.** It writes to its standard error, which your client keeps. Each change is one line there:
the node, the tool and the outcome.

---

The key and its scopes: [security.md](security.md) §1 ·
Installing Frontcache itself: [install-guide.md](install-guide.md) ·
Every download: [downloads.md](downloads.md)
