# Frontcache console

A web UI for watching and managing one or more Frontcache nodes. It is a **separate process** from
the nodes (port **7080**), and talks to each node over that node's management API, authorized by the
node's `front-cache.api-key`.

![Frontcache console — realtime monitor](images/console-demo.png)

## What it does

| Screen | What you get |
| --- | --- |
| **Realtime monitor** | live per-node panels: the Guard card (requests arrived / passed / rejected / challenged / slowed) and one card per resilience command (`Cache-Input`, `Cache-Hit`, `Cache-Miss`, …) with request rate, error mix, latency percentiles and circuit state; beside them each edge's status — uptime, items cached, L1/L2 size, JVM heap and CPU |
| **Guard** | the guard rules each node parsed, in evaluation order, with hit counts; **Visitor Types** — the `bots.conf` rules and declared visitor types, with hits |
| **Cache** | look up and inspect a cached entry (per visitor type TTLs), invalidate by URL / tag / `*`, replicate between nodes, dump keys, purge expired entries, back up the L2 index |
| **Configs** | each node's config files as they sit on disk — `fallbacks.conf`, `bots.conf`, `dynamic-urls.conf`, `resilience.properties`, `guard-rules.conf`, plugin configs — **editable**: Save validates the file on the node, writes it and applies it, to one node or to all; plus the **Edges** list the console monitors |
| **Plugins** | every node's plugins — kinds, state, config status and counters — with a per-node config reload |

A console plugin can add screens and menu items of its own.

## Run it

**From a release** — the archive or the container image; the full steps (download, checksum,
configure, secure) are in the [install guide, §E](../docs/install-guide.md#e-console--realtime-stats-and-cache-management)
and in the bundle's [README-INSTALL.md](dist/README-INSTALL.md). In short:

```sh
tar -xzf frontcache-console-<version>.tar.gz
$EDITOR frontcache-console-<version>/conf/frontcache-console.conf   # node urls, apiKey, login
./frontcache-console-<version>/bin/frontcache-console               # http://localhost:7080/
```

```sh
docker run -d --name frontcache-console -p 127.0.0.1:7080:7080 \
  -e FC_NODES=http://fc-server:9080/ -e FC_API_KEY=YOUR_API_KEY \
  pavlikovskiy/frontcache-console:<version>
```

Pin an exact version — [downloads.md](../docs/downloads.md) lists them.

**From source**, on embedded Jetty 12 (JDK 25):

```sh
./gradlew :frontcache-console:appRun
```

It reads [config/frontcache-console.conf](config/frontcache-console.conf); point it at another file
with `FRONTCACHE_CONFIG`:

```sh
FRONTCACHE_CONFIG=/path/to/frontcache-console.conf ./gradlew :frontcache-console:appRun
```

**In your own servlet container** — deploy the war and pass the config file as a system property
(e.g. in Tomcat's `setenv.sh`). Without it, or `FRONTCACHE_CONFIG`, the console starts with no edges
and every screen is empty.

```
-Dorg.frontcache.console.config=/opt/frontcache/conf/frontcache-console.conf
```

## Configure

`frontcache-console.conf` is HOCON:

```hocon
frontcache {
    console {
        urls = ["https://fc-edge.example.com:443/", "https://fc-eu.example.com:443/"]
        apiKey = YOUR_API_KEY        # each node's front-cache.api-key

        user = admin                 # the console's login - change the password
        password = CHANGE_ME
    }
}
```

- `urls` — every node to monitor, with scheme and port; each must be reachable from the console.
- `apiKey` — must match `front-cache.api-key` on every node, or the nodes refuse the console's calls.
  `edges = [ { url, apiKey, label } ]` gives a node a key of its own.
- `user` / `password` — one login: a browser signs in on the login page, scripts and `curl` send the
  same pair as HTTP Basic. Remove both lines to run without authentication (the console warns on every
  startup); config editing is then switched off.
- `config-editing = false` / `edge-editing = false` — a read-only Configs tab / Edges list.
- `session-cookie-secure = true` — when the console is reached over HTTPS.

The console can invalidate cache and rewrite config across the whole fleet: **change the default
password, and do not expose it publicly** — keep it on loopback or an internal network, behind TLS.
The listen port, bind address and context path are `FRONTCACHE_CONSOLE_PORT`, `FRONTCACHE_CONSOLE_HOST`
and `FRONTCACHE_CONSOLE_CONTEXT_PATH` ([README-INSTALL.md](dist/README-INSTALL.md) §3).
