<%@ taglib prefix="c" uri="jakarta.tags.core"%>
<!-- sub menu to switch between cache screens; ${activeCache} marks the current one -->
<ul class="nav nav-pills" role="tablist">
  <c:set var="fcActiveItemClass" value="active"/>
  <%@ include file="/WEB-INF/views/inc/cache_menu_items.jsp"%>
</ul>
