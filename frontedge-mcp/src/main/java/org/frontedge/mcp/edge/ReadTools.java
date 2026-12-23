/*
 * Copyright 2018 Eternita
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.frontedge.mcp.edge;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.frontcache.guard.GuardLogSearch;
import org.frontcache.io.ConfigFile;
import org.frontcache.io.FrontcacheAction;
import org.frontedge.mcp.catalog.ToolCatalog;
import org.frontedge.mcp.catalog.ToolDefinition;

/** What each tool of {@link ToolCatalog#READS} does with its arguments. */
final class ReadTools {

	static final String PLUGINS_FILE = "a plugin's file is shown here with its secrets masked, and is not written: a person"
			+ " changes it, in the console or on the node";

	private static final Pattern METRIC = Pattern.compile("[a-zA-Z_:][a-zA-Z0-9_:]*");

	private static final Set<ToolDefinition> RULES = Set.of(ToolCatalog.GET_GUARD_RULES, ToolCatalog.GET_BOTS,
			ToolCatalog.GET_FALLBACK_CONFIGS);

	private final Fleet fleet;
	private final CachedEntries cache;

	ReadTools(Fleet fleet, CachedEntries cache) {
		this.fleet = fleet;
		this.cache = cache;
	}

	Map<String, Object> call(ToolDefinition tool, Map<String, Object> arguments) {
		if (ToolCatalog.LIST_EDGES == tool)
			return fleet.listEdges();
		if (ToolCatalog.CHECK_CONFIG == tool)
			return checkConfig(tool, arguments);
		if (ToolCatalog.PROPOSE_CONFIG == tool)
			return proposeConfig(tool, arguments);
		if (ToolCatalog.GET_PLUGIN_CONFIG == tool)
			return pluginConfig(tool, arguments);
		if (ToolCatalog.GUARD_LOOKUP == tool)
			return guardLookup(tool, arguments);
		if (ToolCatalog.GET_METRICS == tool)
			return metrics(tool, arguments);
		if (ToolCatalog.LIST_PLUGIN_ACTIONS == tool)
			return fleet.ask(tool, oneEdge(arguments), (edge, facts) -> PluginActions.list(edge));
		if (ToolCatalog.PLUGIN_ACTION == tool)
			return pluginAction(tool, arguments);
		if (ToolCatalog.GET_CACHED_KEYS == tool)
			return cachedKeys(tool, arguments);
		if (ToolCatalog.GET_FROM_CACHE == tool)
			return cachedEntry(tool, arguments);
		if (RuleFiles.isRead(tool.action()))
			return fleet.ask(tool, oneEdge(arguments), (edge, facts) -> RuleFiles.read(edge, tool.action()));
		// the one opens the index, the other's keys are one node's
		boolean oneEdge = ToolCatalog.GET_CACHE_STATE == tool || ToolCatalog.GET_MANAGEMENT_KEYS == tool;
		return fleet.ask(tool, oneEdge ? oneEdge(arguments) : oneOrAll(arguments),
				(edge, facts) -> EdgeCall.send(edge, Map.of("action", tool.action())).answering(answer -> RULES.contains(tool)
						? Masked.rules(answer) : answer));
	}

	/** A node that predates the masked view ignores the parameter and answers the file: that answer goes no further. */
	private Map<String, Object> pluginConfig(ToolDefinition tool, Map<String, Object> arguments) {
		String plugin = text(arguments, "plugin");
		if (null == plugin)
			throw new IllegalArgumentException("plugin is a plugin's id, as list-edges gives it");
		return fleet.ask(tool, oneEdge(arguments), (edge, facts) -> {
			EdgeCall call = EdgeCall.send(edge, Map.of("action", tool.action(), "plugin", plugin, "redacted", "true"));
			return null == call.answer() || call.answer().path("redacted").asBoolean() ? call
					: EdgeCall.unsupported("this node predates 2.17.0 and cannot mask the secrets of a plugin's file: its answer was"
							+ " left out");
		});
	}

	private List<Edge> oneEdge(Map<String, Object> arguments) {
		return fleet.named(text(arguments, "edge"), false);
	}

	private List<Edge> oneOrAll(Map<String, Object> arguments) {
		return fleet.named(text(arguments, "edge"), true);
	}

	private Map<String, Object> checkConfig(ToolDefinition tool, Map<String, Object> arguments) {
		String file = text(arguments, "file");
		if (RuleFiles.isPlugins(file))
			throw new IllegalArgumentException("only the node can check a plugin's file: the plugin does");
		ConfigFile configFile = RuleFiles.named(file);
		String content = RuleFiles.content(arguments);
		Edge edge = null == text(arguments, "edge") ? null : oneEdge(arguments).get(0);

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("tool", tool.name());
		result.put("file", configFile.getId());
		result.putAll(RuleFiles.check(configFile, content, edge, fleet));
		return result;
	}

	private Map<String, Object> proposeConfig(ToolDefinition tool, Map<String, Object> arguments) {
		List<Edge> edge = oneEdge(arguments);
		String file = text(arguments, "file");
		if (RuleFiles.isPlugins(file))
			return fleet.notSent(tool, edge, PLUGINS_FILE);
		ConfigFile configFile = RuleFiles.named(file);
		String content = RuleFiles.content(arguments);
		return fleet.ask(tool, edge, (each, facts) -> RuleFiles.propose(each, facts, configFile, content));
	}

	private Map<String, Object> guardLookup(ToolDefinition tool, Map<String, Object> arguments) {
		String requestId = text(arguments, "requestId");
		String address = text(arguments, "address");
		String day = text(arguments, "day");
		if ((null == requestId) == (null == address))
			throw new IllegalArgumentException("give exactly one of requestId and address");
		if (null != day && null == requestId)
			throw new IllegalArgumentException("day searches a day's log for a request id: give it with requestId");
		if (null != day && !isDay(day))
			throw new IllegalArgumentException("day is not a day: yyyy-MM-dd");

		Map<String, String> params = new LinkedHashMap<>();
		params.put("action", FrontcacheAction.GUARD_LOOKUP);
		params.put(null != requestId ? "request-id" : "address", null != requestId ? requestId : address);
		if (null != day)
			params.put("day", day);
		// the node reads its log for so long before it answers
		long timeout = EdgeCall.TIMEOUT_MILLIS + (null == day ? 0 : GuardLogSearch.TIME_LIMIT_MILLIS);
		return fleet.ask(tool, oneOrAll(arguments), (edge, facts) -> EdgeCall.send(edge, params, timeout));
	}

	private static boolean isDay(String text) {
		try {
			return text.equals(LocalDate.parse(text).toString());
		} catch (DateTimeException e) {
			return false;
		}
	}

	private Map<String, Object> metrics(ToolDefinition tool, Map<String, Object> arguments) {
		List<String> names = arguments.get("names") instanceof List<?> given
				? given.stream().map(String::valueOf).toList() : List.of();
		if (names.isEmpty() || !names.stream().allMatch(name -> METRIC.matcher(name).matches()))
			throw new IllegalArgumentException("names is what the wanted series' names begin with,"
					+ " e.g. [\"frontcache_cache_reads_total\"]");
		return fleet.ask(tool, oneEdge(arguments),
				(edge, facts) -> EdgeCall.metrics(edge, scrape -> Scrape.of(scrape, names)));
	}

	private Map<String, Object> pluginAction(ToolDefinition tool, Map<String, Object> arguments) {
		Map<String, String> params = PluginActions.params(text(arguments, "action"), arguments.get("params"));
		return fleet.ask(tool, oneEdge(arguments), (edge, facts) -> PluginActions.call(edge, facts, params));
	}

	private Map<String, Object> cachedKeys(ToolDefinition tool, Map<String, Object> arguments) {
		String prefix = text(arguments, "prefix");
		int limit = arguments.get("limit") instanceof Number number
				? Math.clamp(number.longValue(), 1, ToolCatalog.MAX_KEYS) : ToolCatalog.DEFAULT_KEYS;
		String after = text(arguments, "after");
		return fleet.ask(tool, oneEdge(arguments), (edge, facts) -> cache.page(edge, prefix, after, limit));
	}

	private Map<String, Object> cachedEntry(ToolDefinition tool, Map<String, Object> arguments) {
		String key = text(arguments, "key");
		if (null == key)
			throw new IllegalArgumentException("key is a key get-cached-keys listed, or a page's URL");
		return fleet.ask(tool, oneEdge(arguments), (edge, facts) -> cache.entry(edge, key));
	}

	/** The argument, or null when it is absent or blank. */
	static String text(Map<String, Object> arguments, String name) {
		Object value = null == arguments ? null : arguments.get(name);
		return value instanceof String text && !text.isBlank() ? text.trim() : null;
	}
}
