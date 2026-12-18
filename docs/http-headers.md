# Frontcache — HTTP Headers

Concepts: [cache-concept.md](cache-concept.md) · JSP tag equivalents: [jsp-tags.md](jsp-tags.md)

HTTP Header | Set by | Where | Description
--- | --- | --- | ---
`x-frontcache-trace` | Client | request | when true - response headers have performance statistics for request and includes
`x-frontcache-component-tags` | Origin | response | set invalidation tags for cache, optional
`x-frontcache-component-maxage` | Origin | response | set time to live in cache
`x-frontcache-component-cache-level` | Origin  | response  | set cache level - L1 / L2, optional, default - L2 
`x-frontcache-component-refresh` | Origin | response | set refresh type for cached entry - regular / soft, optional, default - regular
`x-frontcache-combine` | Origin | response | set to 1 by an origin answering a combined include request, see [include-combining.md](include-combining.md)
`x-frontcache-id` | Frontcache | response | frontcache server id (useful in case of geo balancing e.g. R53)
`x-frontcache-request-id` | Frontcache | response | request UUID - the same value for top level request and all includes; on a guard rule's answer too, as of 2.17.0 - the code a block page shows (guard-getting-started.md §4.10). On a request it makes the request an include, and as of 2.17.0 it is believed only from a node of the chain (security.md §5) - a client's is replaced with an id of the node's own
`x-frontcache-client-ip` | Frontcache | request | set in frontcache server for origin application
`X-JA4` *(any name, configured)* | TLS terminator | request | the visitor's TLS fingerprint (JA4), named by `front-cache.tls-fingerprint.header` - read only from a trusted proxy, and only when it is a JA4; hidden from `header:` rules and plugins, which read the resolved value; forwarded to the origin unchanged. See [guard-getting-started.md](guard-getting-started.md) §4.5
`x-frontcache-trace-request` | Frontcache | response | performance statistics for request and includes
`x-frontcache-fallback-is-used` | Frontcache | response | is true when response has fallbacks included
`x-frontcache-dynamic-request` | Frontcache | request | internal use
`x-frontcache-soft-refresh` | Frontcache | request | internal use
`x-frontcache-async-include` | Frontcache | request | internal use
`x-frontcache-include-level` | Frontcache | request | internal use
`x-frontcache-self` | Frontcache | request | a node's per-process token on its own origin calls - proves a filter-mode include fetch is the node's (2.17.0); never relayed
`x-frontcache-include-proof` | Frontcache | request | an edge-mode include fetch's proof - an HMAC of its request id with the edge token, good for a minute (2.17.0); never relayed




