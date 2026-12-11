<%@ taglib prefix="c" uri="jakarta.tags.core"%>
<%-- The Cache screens, one <li> each: the pills of inc/cache_menu.jsp and the top menu's Cache dropdown
     (inc/menu.jsp) are this one list. ${fcActiveItemClass} is the class the current screen's item gets there
     ('active' in the pills, none in the dropdown); ${activeCache} names the current screen. --%>
<li role="presentation" class="${activeCache == 'view' ? fcActiveItemClass : ''}"><a href="cache-view">Cache view</a></li>
<li role="presentation" class="${activeCache == 'invalidation' ? fcActiveItemClass : ''}"><a href="cache-invalidation">Cache Invalidation</a></li>
<!--
<li role="presentation" class="${activeCache == 'replication' ? fcActiveItemClass : ''}"><a href="cache-replication">Cache Replication</a></li>
-->
<%-- a console plugin's cache screens - org.frontcache.console.plugin.NavEntry, section "cache" --%>
<c:forEach var="nav" items="${fcPlugins.cacheNav}">
<c:if test="${empty nav.permission or fcPermits[nav.permission]}">
<li role="presentation" class="${activeCache == nav.id ? fcActiveItemClass : ''}"><a href="<c:out value='${nav.href}'/>"><c:out value="${nav.label}"/></a></li>
</c:if>
</c:forEach>
<li role="presentation" class="${activeCache == 'other' ? fcActiveItemClass : ''}"><a href="cache-other">Other</a></li>
