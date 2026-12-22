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
import java.util.Map;
import java.util.function.Function;

import org.frontcache.client.CachedKeysPage;
import org.frontcache.guard.GuardLogSearch;
import org.frontcache.io.ConfigFileStore;
import org.frontcache.io.FrontcacheAction;
import org.frontedge.mcp.catalog.ToolCatalog;
import org.frontedge.mcp.catalog.ToolDefinition;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** What each tool of {@link ToolCatalog#TOOLS} does with its arguments. */
public final class ReadTools {

	/** One page of keys stays well under what a result may hold; the rest is on the next page. */
	private static final int MAX_KEYS_CHARS = 160 * 1024;

	/** The part of a key that is shown; a key is a URL a visitor wrote. */
	private static final int MAX_KEY_CHARS = 512;

	/** The raw-file reads, and the field of the answer that holds the file. */
	private static final Map<String, String> FILES = Map.of(
			FrontcacheAction.GET_GUARD_CONFIG, "guardConfig",
			FrontcacheAction.GET_BOTS_CONFIG, "botsConfig",
			FrontcacheAction.GET_DYNAMIC_URLS_CONFIG, "dynamicURLsConfig",
			FrontcacheAction.GET_FALLBACKS_CONFIG, "fallbacksConfig",
			FrontcacheAction.GET_RESILIENCE_CONFIGS, "resilienceConfig");

	private final Fleet fleet;
	private final KeyCursors cursors = new KeyCursors();

	public ReadTools(Fleet fleet) {
		this.fleet = fleet;
	}

	/**
	 * @return the tool's structured result
	 * @throws IllegalArgumentException when the arguments ask for nothing this tool can do, saying what it takes
	 */
	public Map<String, Object> call(ToolDefinition tool, Map<String, Object> arguments) {
		if (ToolCatalog.LIST_EDGES == tool)
			return fleet.listEdges();
		if (ToolCatalog.GET_PLUGIN_CONFIG == tool)
			return fleet.notSent(tool, fleet.named(text(arguments, "edge"), false),
					"a plugin's file may hold a webhook URL or a secret, and this node offers no redacted read of it");
		if (ToolCatalog.GUARD_LOOKUP == tool)
			return guardLookup(tool, arguments);
		if (ToolCatalog.GET_CACHED_KEYS == tool)
			return cachedKeys(tool, arguments);
		if (FILES.containsKey(tool.action()))
			return ask(tool, arguments, false, edge -> file(edge, tool.action()));
		// it opens the index, and the keys are one node's
		boolean oneEdge = ToolCatalog.GET_CACHE_STATE == tool || ToolCatalog.GET_MANAGEMENT_KEYS == tool;
		return ask(tool, arguments, !oneEdge, edge -> EdgeCall.send(edge, Map.of("action", tool.action())));
	}

	private Map<String, Object> ask(ToolDefinition tool, Map<String, Object> arguments, boolean allAllowed,
			Function<Edge, EdgeCall> call) {
		return fleet.ask(tool, fleet.named(text(arguments, "edge"), allAllowed), call);
	}

	private static EdgeCall file(Edge edge, String action) {
		EdgeCall call = EdgeCall.send(edge, Map.of("action", action));
		if (FrontcacheAction.GET_RESILIENCE_CONFIGS.equals(action) && Outcome.UNSUPPORTED == call.outcome())
			call = beforeTheRename(edge, call);
		if (Outcome.OK != call.outcome())
			return call;
		return call.withBaseHash(ConfigFileStore.hash(call.answer().path(FILES.get(action)).asText()));
	}

	/** A node older than 2.7 has the file under its former name. */
	@SuppressWarnings("deprecation")
	private static EdgeCall beforeTheRename(Edge edge, EdgeCall unsupported) {
		EdgeCall call = EdgeCall.send(edge, Map.of("action", FrontcacheAction.GET_HYSTRIX_CONFIGS));
		return Outcome.UNSUPPORTED == call.outcome() ? unsupported : call;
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
		return ask(tool, arguments, true, edge -> EdgeCall.send(edge, params, timeout));
	}

	private static boolean isDay(String text) {
		try {
			return text.equals(LocalDate.parse(text).toString());
		} catch (DateTimeException e) {
			return false;
		}
	}

	private Map<String, Object> cachedKeys(ToolDefinition tool, Map<String, Object> arguments) {
		String prefix = text(arguments, "prefix");
		int limit = arguments.get("limit") instanceof Number number
				? Math.clamp(number.longValue(), 1, ToolCatalog.MAX_KEYS) : ToolCatalog.DEFAULT_KEYS;
		String cursor = text(arguments, "after");
		return ask(tool, arguments, false, edge -> {
			String after = null;
			if (null != cursor) {
				after = cursors.key(edge.label(), cursor);
				if (null == after)
					return EdgeCall.notSent("after is no `next` this server gave out for this edge, or is too old:"
							+ " start again without it");
			}
			return EdgeCall.keys(edge, prefix, after, limit, page -> keys(edge, page));
		});
	}

	private ObjectNode keys(Edge edge, CachedKeysPage page) {
		ObjectNode answer = JsonNodeFactory.instance.objectNode();
		ArrayNode keys = answer.putArray("keys");
		int chars = 0;
		String last = null;
		for (String key : page.getKeys()) {
			String shown = CacheKeys.masked(key);
			if (MAX_KEY_CHARS < shown.length())
				shown = shown.substring(0, MAX_KEY_CHARS) + "…";
			chars += shown.length();
			if (null != last && MAX_KEYS_CHARS < chars)
				break;
			keys.add(shown);
			last = key;
		}
		boolean more = page.isMore() || keys.size() < page.getKeys().size();
		answer.put("count", keys.size());
		answer.put("more", more);
		if (more && null != last)
			answer.put("next", cursors.remember(edge.label(), last));
		return answer;
	}

	/** The argument, or null when it is absent or blank. */
	private static String text(Map<String, Object> arguments, String name) {
		Object value = null == arguments ? null : arguments.get(name);
		return value instanceof String text && !text.isBlank() ? text.trim() : null;
	}
}
