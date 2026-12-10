<%@ taglib prefix="c" uri="jakarta.tags.core"%>
<!-- sub menu to switch between config screens; ${activeConfig} marks the current one -->
<ul class="nav nav-pills" role="tablist">
  <c:set var="fcActiveItemClass" value="active"/>
  <%@ include file="/WEB-INF/views/inc/config_menu_items.jsp"%>
</ul>
<c:if test="${activeConfig == 'plugin'}">
  <%-- the plugins with a config that an edge of this scope runs (get-node-stats), one pill each --%>
  <c:choose>
    <c:when test="${empty pluginConfigs}">
      <p/>
      <div class="alert alert-info">No edge here runs a plugin with a config file.</div>
    </c:when>
    <c:otherwise>
      <p/>
      <ul class="nav nav-pills" role="tablist">
        <c:forEach var="pc" items="${pluginConfigs}">
          <li role="presentation" class="${pc.key == activePlugin ? 'active' : ''}"><a
              href="plugin-configs?plugin=<c:out value='${pc.key}'/>"><c:out value="${pc.key}"/>
              <small>(<c:out value="${pc.value}"/>)</small></a></li>
        </c:forEach>
      </ul>
    </c:otherwise>
  </c:choose>
</c:if>
