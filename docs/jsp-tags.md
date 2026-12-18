# Frontcache — JSP Tags

Concepts: [cache-concept.md](cache-concept.md) · Header equivalents: [http-headers.md](http-headers.md) · Batching includes: [include-combining.md](include-combining.md)

These tags manage Frontcache's behaviour from a Java app: a convenient way to set its HTTP
headers from a JSP rather than writing them by hand.

        <%@ taglib prefix="fc" uri="http://frontcache.org/core" %>

Tag | Description
--- | --- 
fc:component | sets caching strategy for page / include
fc:include | defines policy for processing server-side includes

## A page, worked

Each JSP sets its own policy with `fc:component`, and the page pulls the others in with `fc:include`. The edge caches
each one on its own and stitches them together, so one page can mix a long-lived fragment with a per-visitor one:

        <%-- /example/index.jsp: the page itself, 1 minute for everyone --%>
        <%@ taglib prefix="fc" uri="http://frontcache.org/core" %>
        <fc:component maxage="1m" tags="home"/>
        <html><body>
          <fc:include url="/example/header.jsp"/>
          <main>... the page's own content ...</main>
          <fc:include url="/example/footer.jsp"/>
        </body></html>

        <%-- /example/header.jsp: 3 minutes, and it includes the visitor's own box --%>
        <%@ taglib prefix="fc" uri="http://frontcache.org/core" %>
        <fc:component maxage="3m"/>
        <header>... navigation ... <fc:include url="/example/user-profile.jsp"/></header>

        <%-- /example/user-profile.jsp: rendered for every visitor, cached 3 minutes for bots --%>
        <%@ taglib prefix="fc" uri="http://frontcache.org/core" %>
        <fc:component maxage="bot:3m"/>
        <div>Signed in as ...</div>

        <%-- /example/footer.jsp: 5 minutes --%>
        <%@ taglib prefix="fc" uri="http://frontcache.org/core" %>
        <fc:component maxage="5m"/>
        <footer>...</footer>

With `front-cache.log-to-headers=true`, the response's `x-frontcache-trace-request.*` headers show, per fragment,
which came `from-cache` and which was `dynamic`. The taglib ships in `frontcache-core`, so the dependency the
[install guide](install-guide.md) adds is all it needs. For the same idea in a whole store, any origin language, see
[Edge Supply](https://github.com/eternita/edge-examples/tree/main/shop) and its chapter 2.

## fc:component - setting caching strategy for page / include

        <fc:component maxage="bot:30d" tags="invalidation|tags" refresh="regular|soft" level="L1|L2" />

Attributes:

Attribute | Description
--- | --- 
**maxage** | amount of time page should be cached, optional, default - 0 (do not cache)
**tags** | invalidation tags used for page invalidation, optional
**refresh** | specifies refresh policy for the page after expiration time is reached, optional, default - regular
**level** | specifies cache level for cached requests, optional, default - L2


* **maxage** - amount of time page should be cached. Options:

        maxage="0" - do not cache
        maxage="-1" - cache forever
        maxage="60" - cache for 60 seconds
        maxage="60s" - cache for 60 seconds
        maxage="15m" - cache for 15 minutes
        maxage="24h" - cache for 24 hours
        maxage="30d" - cache for 30 days

Cache time can be client type specific. Page can be cached for bots and dynamic for guests (or opposite).

        maxage="15m" - cache for 15 minutes for bots and guests
        maxage="bot:15m" - cache for 15 minutes for bots and dynamic for guests
        maxage="guest:15m" - cache for 15 minutes for guests and dynamic for bots

Client types can also be listed together, comma separated, so each one gets its own cache time. A
client type the value does not name is not cached - bot:15m above is that same rule with one entry.

        maxage="bot:30d, guest:1d" - cache for 30 days for bots and 1 day for guests
        maxage="bot:forever, guest:1h" - cache forever for bots and 1 hour for guests

Whitespace around the commas and colons does not matter. A repeated client type (bot:30d, bot:1h)
warns and the first one wins.

Worth knowing before setting a split: there is one cached copy carrying an expiration per client
type, not a copy per client type, and whichever client type re-renders it resets both. So the
shortest time sets how often the origin renders, and the longer ones say which client types never
have to trigger a render - on a page with steady guest traffic bots ride along on the copy guests
already paid for, and on a long tail page with no guest traffic the entry ages to the full bot time.

Visitor types declared in `bots.conf` (`@type customer like guest`, 2.13.0) can be named the same way. A declared
type the value does not name gets its base's time - not "not cached" - so an entry written before the type existed
still serves it:

        maxage="bot:30d, guest:1h, customer:0" - customers always reach the origin, every other guest-based type gets 1 hour
        maxage="bot:30d, bot-whitelisted:forever" - verified crawlers forever, other bots 30 days, guests not cached

If the origin renders a page differently for a type, that type must have `:0` on that page: there is one cached copy
for everyone, and a customer's render stored in it would be served to every guest. Declaring the type `no-store`
(`@type customer like guest no-store`) makes that the type's rule rather than every page's: its requests never write an
entry, whatever `maxage` says, and are still served the copy other visitors stored.

Lists need 2.9.0 or later on every node. Reaching an older node, a list takes the page out of cache
entirely, so upgrade the nodes before the pages.

* **tags** - invalidation tags used for page invalidation. Page can be removed from cache by URL or by invalidation tag. Attribute is optional.

* **refresh** - specifies refresh policy for the page after expiration time is reached. Attribute is optional. Default value is "regular". Options: 

        refresh="regular" - when cache get request for expired page it performs request to origin, puts fresh data to cache and returns fresh data to client.
        refresh="soft" - when cache get request for expired page it returns expired data from cache and performs background call to origin to refresh cache data.

* **level** - specifies cache level for cached requests. L1 - level 1 cache (in-memory) - fast and small. L2 - level 2 cache - large. L2 level is default. Attribute is optional. 

        level="L1" - page is stored in L1 cache. L1 cache is fast and small and stored in memory.
        level="L2" - page is stored in L2 cache (default). L2 cache is huge and stored on hard drive.

## fc:include - setting policy for processing server-side includes.

        <fc:include url="/example/include-page.jsp" client="all|guest|bot" call="sync|async" combine="true|group-name" />

Attributes:

Attribute | Description
--- | --- 
**url** | data to be included, mandatory
**client** | the visitor types the include is resolved for, optional, default value is "all"
**call** | set if include is executed synchronously or asynchronously, optional, default is "sync"
**combine** | set if the include may be batched with its siblings into one origin call, optional, default - not combinable

* **url** - data to be included. Attribute is mandatory.

* **client** - Set if include is client type specific. Options are "guest", "bot", "all", and (2.13.0) any visitor type `bots.conf` declares, a comma-separated list of them, and a name prefixed `!` to exclude it. Attribute is optional, default value is "all".

        client="bot" include is performed for bots only (and every type declared 'like bot')
        client="guest" include is performed for guests only (and every type declared 'like guest')
        client="all" include is performed for all client types (default)
        client="customer" include is performed for customers only
        client="customer, captcha-passed" include is performed for either
        client="!customer" include is performed for everyone but customers - the generic twin of a client="customer" fragment
        client="guest, !customer" include is performed for guests who are not customers

  A name the node does not know is ignored with a warning, and a value with no known name is "all" - so update the
  nodes and `bots.conf` before the pages: an older node renders a `client="customer"` fragment for everyone.

* **call** - Set if include is executed synchronously or asynchronously. Options are "sync", "async". Attribute is optional, default value is "sync".

        call="sync" - include call is executed synchronously and include's data is inserted to the page.
        call="async" - include call is executed asynchronously, so no data is inserted to the page.

* **combine** - Set if this include may be batched with its siblings. When several combinable includes of one page miss the cache, the edge fetches them in a **single** origin request instead of one request each - so an origin that batches its data access pays its page-level query cost once. Attribute is optional; without it the include is fetched on its own, as before. Requires a handler at the origin: see [include-combining.md](include-combining.md).

        combine="true" - combinable, grouped with every other combine="true" include of the same URL path
        combine="search-cell" - combinable, grouped by path AND that name, so one endpoint can serve two sets on one page without merging them

Combining never applies to `call="async"` includes - nothing waits for them, so batching them buys nothing.
