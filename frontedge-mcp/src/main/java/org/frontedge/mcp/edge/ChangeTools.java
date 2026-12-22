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

import static org.frontedge.mcp.edge.ReadTools.text;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.frontcache.io.ConfigFile;
import org.frontcache.io.FrontcacheAction;
import org.frontcache.management.ScopeTable;
import org.frontedge.mcp.catalog.ToolCatalog;
import org.frontedge.mcp.catalog.ToolDefinition;

/** What each tool of {@link ToolCatalog#CHANGES} does with its arguments. */
final class ChangeTools {

	private static final Pattern HASH = Pattern.compile("[0-9a-fA-F]{64}");

	private final Fleet fleet;
	private final CachedEntries cache;

	ChangeTools(Fleet fleet, CachedEntries cache) {
		this.fleet = fleet;
		this.cache = cache;
	}

	Map<String, Object> call(ToolDefinition tool, Map<String, Object> arguments) {
		if (ToolCatalog.PLUGIN_ACTION_CHANGING == tool)
			return pluginAction(tool, arguments);
		if (ToolCatalog.INVALIDATE == tool)
			return invalidate(tool, arguments);
		if (ToolCatalog.SET_CONFIG == tool)
			return setConfig(tool, arguments);

		Map<String, String> params = new LinkedHashMap<>();
		params.put("action", tool.action());
		if (ToolCatalog.RELOAD_PLUGIN_CONFIG == tool)
			params.put("plugin", required(arguments, "plugin", "a plugin's id, as list-edges gives it"));
		if (ToolCatalog.DUMP_KEYS == tool && null != text(arguments, "prefix"))
			params.put("prefix", text(arguments, "prefix"));
		// what touches a cache is named edge by edge; a file already on every node may be re-read on every node
		boolean one = ToolCatalog.PURGE == tool || ToolCatalog.DUMP_KEYS == tool || ToolCatalog.BACKUP_INDEX == tool;
		return fleet.change(tool, fleet.named(text(arguments, "edge"), !one), needed(tool.action(), null),
				(edge, facts) -> ToolCatalog.RELOAD == tool && EdgeFacts.RELEASE_UNKNOWN.equals(facts.release())
						? EdgeCall.notSent("a node before 2.17.0 cannot reach its origin after this, until it is restarted:"
								+ " reload the one file instead")
						: EdgeCall.change(edge, params));
	}

	private static ScopeTable.Requirement needed(String action, String filter) {
		return ScopeTable.required(action, filter, false);
	}

	private Map<String, Object> invalidate(ToolDefinition tool, Map<String, Object> arguments) {
		String filter = required(arguments, "filter", "a path, a key get-cached-keys listed, or a tag");
		// a whole fleet emptied at once is every page fetched from the origin at once
		List<Edge> edges = fleet.named(text(arguments, "edge"), !ScopeTable.isWholeNode(filter));
		return fleet.change(tool, edges, needed(FrontcacheAction.INVALIDATE, filter),
				(edge, facts) -> cache.withWhole(edge, filter, whole -> EdgeCall.change(edge,
						Map.of("action", FrontcacheAction.INVALIDATE, "filter", whole))
						// the node repeats the filter: the whole key, where its reader has the masked one
						.answering(answer -> answer.has("filter") ? answer.put("filter", filter) : answer)));
	}

	private Map<String, Object> setConfig(ToolDefinition tool, Map<String, Object> arguments) {
		List<Edge> edge = fleet.named(text(arguments, "edge"), false);
		String file = text(arguments, "file");
		if (RuleFiles.isPlugins(file))
			return fleet.notSent(tool, edge, ReadTools.PLUGINS_FILE + ", and what cannot be read is not replaced");
		ConfigFile configFile = RuleFiles.named(file);
		String content = RuleFiles.content(arguments);
		String baseHash = text(arguments, "baseHash");
		if (null == baseHash || !HASH.matcher(baseHash).matches())
			throw new IllegalArgumentException("baseHash is the hash propose-config gave for the file being replaced");
		return fleet.change(tool, edge, needed(FrontcacheAction.SET_CONFIG, null),
				(each, facts) -> RuleFiles.write(each, facts, configFile, content, baseHash));
	}

	private Map<String, Object> pluginAction(ToolDefinition tool, Map<String, Object> arguments) {
		Map<String, String> params = PluginActions.params(text(arguments, "action"), arguments.get("params"));
		return fleet.change(tool, fleet.named(text(arguments, "edge"), false),
				ScopeTable.required(params.get("action"), null, true),
				(edge, facts) -> PluginActions.change(edge, facts, params));
	}

	private static String required(Map<String, Object> arguments, String name, String what) {
		String value = text(arguments, name);
		if (null == value)
			throw new IllegalArgumentException(name + " is " + what);
		return value;
	}
}
