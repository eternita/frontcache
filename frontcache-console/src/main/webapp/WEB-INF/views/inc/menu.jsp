<%@ taglib prefix="c" uri="jakarta.tags.core"%>
<%@ taglib prefix="fn" uri="jakarta.tags.functions"%>

<!-- highlight (bold + underline) the top menu item matching the current page.
     Spring forwards to the JSP, so request.requestURI is the JSP path; the original
     client URL (e.g. /cache-view) is preserved in the standard forward request attribute. -->
<c:set var="uri" value="${empty requestScope['jakarta.servlet.forward.request_uri'] ? pageContext.request.requestURI : requestScope['jakarta.servlet.forward.request_uri']}"/>
<%-- a console plugin's tabs first (fcPlugins - org.frontcache.console.plugin.ConsolePlugins.View), then the core's --%>
<c:forEach var="nav" items="${fcPlugins.topNav}">
	<c:forEach var="match" items="${nav.activeWhen}">
		<c:if test="${empty topActive and fn:contains(uri, match)}"><c:set var="topActive" value="${nav.id}"/></c:if>
	</c:forEach>
</c:forEach>
<%-- a plugin's screens in the Guard dropdown (NavEntry.GUARD) are Guard's --%>
<c:forEach var="nav" items="${fcPlugins.guardNav}">
	<c:forEach var="match" items="${nav.activeWhen}">
		<c:if test="${empty topActive and fn:contains(uri, match)}"><c:set var="topActive" value="guard"/></c:if>
	</c:forEach>
</c:forEach>
<c:if test="${empty topActive}">
<c:choose>
	<c:when test="${fn:contains(uri, 'realtime')}"><c:set var="topActive" value="realtime"/></c:when>
	<%-- the Edges screen is a Configs screen (inc/config_menu.jsp); add-edge / remove-edge redirect to it.
	     save-config is in this list because the Configs screens render their POST result in place
	     rather than redirecting (as cache-invalidation does), so the forward URI is /save-config and
	     the top menu would otherwise lose its highlight on exactly the page that just did something. --%>
	<c:when test="${fn:contains(uri, 'fallbacks') or fn:contains(uri, 'bot-configs') or fn:contains(uri, 'dynamic-urls') or fn:contains(uri, 'resilience') or fn:contains(uri, 'hystrix') or fn:contains(uri, 'guard-configs') or fn:contains(uri, 'plugin-configs') or fn:contains(uri, 'save-config') or fn:contains(uri, 'edges')}"><c:set var="topActive" value="configs"/></c:when>
	<%-- plugins-reload re-renders the Plugins screen in place, as save-config does a Configs screen --%>
	<c:when test="${fn:contains(uri, 'plugins')}"><c:set var="topActive" value="plugins"/></c:when>
	<c:when test="${fn:contains(uri, 'cache-')}"><c:set var="topActive" value="cache"/></c:when>
	<%-- Visitor Types is in the Guard dropdown --%>
	<c:when test="${fn:contains(uri, 'guard') or fn:contains(uri, 'visitor-types')}"><c:set var="topActive" value="guard"/></c:when>
</c:choose>
</c:if>

<style>
	#top .navbar-nav > li > a.active-top { font-weight: bold; text-decoration: underline; }
	/* the identity block below: a one-button form has to sit on the navbar's baseline without
	   Bootstrap's form margins pushing the row taller */
	#top .fc-signed-in { padding-right: 6px; }
	#top .fc-signout { margin: 0; padding: 0; display: inline; }
	#top .fc-signout button { border: 0; background: none; }
	/* Configs, Cache and Guard list their screens on hover, and on keyboard focus; the item itself still opens the
	   first screen, so there is no data-toggle. Bootstrap's navbar dropdown has no gap below the item, so the
	   pointer can move into the list without it closing. Not in the collapsed (phone) navbar: no hover there. */
	@media (min-width: 768px) {
		#top .fc-hover-menu:hover > .dropdown-menu,
		#top .fc-hover-menu:focus-within > .dropdown-menu { display: block; }
	}
</style>

<nav class="navbar navbar-default navbar-static-top" id="top">
	<%-- the realtime monitor runs full-width (see .container.fc-wide in fc-dashboard.css);
	     the navbar follows so the logo stays aligned with the content below it --%>
	<div class="container ${topActive == 'realtime' ? 'fc-wide' : ''}">
		<div class="navbar-header">
			<button aria-controls="bs-navbar" aria-expanded="false"
				class="collapsed navbar-toggle" data-target="#bs-navbar"
				data-toggle="collapse" type="button">
				<span class="sr-only">Toggle navigation</span> <span
					class="icon-bar"></span> <span class="icon-bar"></span> <span
					class="icon-bar"></span>
			</button>
			<a href="index" class=""><img alt="Brand" style="padding-top: 5px; " src="static/images/frontcache-logo.png" width="150px"></a>
		</div>
		<nav class="collapse navbar-collapse" id="bs-navbar">
			<ul class="nav navbar-nav">
				<li><a href="realtime" class="${topActive == 'realtime' ? 'active-top' : ''}">Realtime monitor </a></li>
				<%-- the dropdowns mark no item current: the pills below the menu do (fcActiveItemClass) --%>
				<c:set var="fcActiveItemClass" value=""/>
				<li class="dropdown fc-hover-menu">
					<a href="guard-rules" class="${topActive == 'guard' ? 'active-top' : ''}" aria-haspopup="true">Guard <span class="caret"></span></a>
					<ul class="dropdown-menu">
						<li><a href="guard-rules">Guard</a></li>
						<li><a href="visitor-types">Visitor Types</a></li>
						<%-- a console plugin's guard screens - NavEntry, section "guard"; a permission it names is the principal's --%>
						<c:forEach var="nav" items="${fcPlugins.guardNav}">
						<c:if test="${empty nav.permission or fcPermits[nav.permission]}">
						<li><a href="<c:out value='${nav.href}'/>"><c:out value="${nav.label}"/></a></li>
						</c:if>
						</c:forEach>
					</ul>
				</li>
				<li class="dropdown fc-hover-menu">
					<a href="cache-view" class="${topActive == 'cache' ? 'active-top' : ''}" aria-haspopup="true">Cache <span class="caret"></span></a>
					<ul class="dropdown-menu">
						<%@ include file="/WEB-INF/views/inc/cache_menu_items.jsp"%>
					</ul>
				</li>
				<li class="dropdown fc-hover-menu">
					<a href="fallbacks" class="${topActive == 'configs' ? 'active-top' : ''}" aria-haspopup="true">Configs <span class="caret"></span></a>
					<ul class="dropdown-menu">
						<%@ include file="/WEB-INF/views/inc/config_menu_items.jsp"%>
					</ul>
				</li>
				<li><a href="plugins" class="${topActive == 'plugins' ? 'active-top' : ''}">Plugins </a></li>
				<%-- an entry naming a permission only for a principal holding it (fcPermits - ConsoleSecurity) --%>
				<c:forEach var="nav" items="${fcPlugins.topNav}">
				<c:if test="${empty nav.permission or fcPermits[nav.permission]}">
				<li><a href="<c:out value='${nav.href}'/>" class="${topActive == nav.id ? 'active-top' : ''}"><c:out value="${nav.label}"/> </a></li>
				</c:if>
				</c:forEach>
			</ul>
			<%-- Who is signed in, and the only way to stop being signed in.

			     Rendered from the session attribute, so the block is absent for exactly the two
			     cases where it would lie: authentication off (nothing to sign out of) and a
			     Basic-authenticated caller, whose browser re-sends the credential whatever the
			     server does. POST, not a link: a GET /logout is prefetchable and embeddable, and
			     POST is what SameOriginFilter covers. --%>
			<c:if test="${not empty sessionScope['fc.user']}">
				<ul class="nav navbar-nav navbar-right">
					<%-- the principal's choice of edge scopes, when its edge scope offers one (fcScopeMenu -
					     ConsoleSecurity.scopeMenu): what a scope is, and what its links do, is the edge scope's --%>
					<c:if test="${not empty fcScopeMenu}">
					<li class="dropdown fc-scope-menu">
						<a href="#" class="dropdown-toggle" data-toggle="dropdown" role="button" aria-haspopup="true"
							aria-expanded="false"><c:out value="${fcScopeMenu.label}"/> <span class="caret"></span></a>
						<ul class="dropdown-menu">
							<c:forEach var="entry" items="${fcScopeMenu.entries}">
							<c:choose>
							<c:when test="${entry.heading}"><li class="dropdown-header"><c:out value="${entry.label}"/></li></c:when>
							<c:otherwise><li class="${entry.current ? 'active' : ''}"><a href="<c:out value='${entry.href}'/>"
								style="${entry.nested ? 'padding-left: 30px;' : ''}"><c:out value="${entry.label}"/></a></li></c:otherwise>
							</c:choose>
							</c:forEach>
						</ul>
					</li>
					</c:if>
					<%-- the role, when the identity provider gives one (the single user has none) - fcRole, from the
					     request's principal, which the identity provider may have changed since sign-in. Not
					     fc.principal.role: the principal is a record, which EL cannot read. --%>
					<li class="navbar-text fc-signed-in"><c:out value="${sessionScope['fc.user']}"/><c:if
						test="${not empty fcRole}"> <span class="text-muted">(<c:out value="${fcRole}"/>)</span></c:if></li>
					<li>
						<form class="fc-signout" method="post" action="<c:url value='/logout'/>">
							<button type="submit" class="btn btn-link">Sign out</button>
						</form>
					</li>
				</ul>
			</c:if>
		</nav>
	</div>
</nav>
