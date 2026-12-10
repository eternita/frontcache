<%@ taglib prefix="c" uri="jakarta.tags.core"%>
<%-- The Configs screens, one <li> each: the pills of inc/config_menu.jsp and the top menu's Configs dropdown
     (inc/menu.jsp) are this one list. ${fcActiveItemClass} is the class the current screen's item gets there
     ('active' in the pills, none in the dropdown); ${activeConfig} names the current screen. --%>
<li role="presentation" class="${activeConfig == 'fallbacks' ? fcActiveItemClass : ''}"><a href="fallbacks">Fallback Config</a></li>
<li role="presentation" class="${activeConfig == 'bot' ? fcActiveItemClass : ''}"><a href="bot-configs">Bot Configs</a></li>
<li role="presentation" class="${activeConfig == 'dynamic' ? fcActiveItemClass : ''}"><a href="dynamic-urls-configs">Dynamic URLs Config</a></li>
<li role="presentation" class="${activeConfig == 'resilience' ? fcActiveItemClass : ''}"><a href="resilience-configs">Resilience Configs</a></li>
<li role="presentation" class="${activeConfig == 'guard' ? fcActiveItemClass : ''}"><a href="guard-configs">Guard Configs</a></li>
<li role="presentation" class="${activeConfig == 'plugin' ? fcActiveItemClass : ''}"><a href="plugin-configs">Plugin Configs</a></li>
<li role="presentation" class="${activeConfig == 'edges' ? fcActiveItemClass : ''}"><a href="edges">Edges</a></li>
