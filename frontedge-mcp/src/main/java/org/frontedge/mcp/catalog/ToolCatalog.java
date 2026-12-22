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
package org.frontedge.mcp.catalog;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The tools that exist - an explicit list, never "every management action": an action is a tool once somebody decided
 * that it is one.
 */
public final class ToolCatalog {

	public static final ToolDefinition LIST_EDGES = new ToolDefinition(
			"list-edges",
			"List the configured edges",
			"""
			Every edge this server knows, asked now: whether it answered, its Frontcache release, the name and scopes of \
			the management key this server holds for it, and its plugins. Call it first: every other answer about the \
			fleet covers only the edges that answered here. `complete` is false when any edge is not `ok`. `outcome`: \
			`ok`; `unreachable` (no connection, a timeout, or an answer that is not a node's - not "nothing there"); \
			`denied` (the key is wrong, expired or missing); `scope-denied` (the key is valid and may not read the \
			node's stats). Reads only.""",
			object(properties()),
			object(properties(
					"tool", type("string"),
					"complete", type("boolean"),
					"edges", array(object(properties(
							"edge", type("string"),
							"outcome", properties("type", "string",
									"enum", List.of("ok", "unreachable", "denied", "scope-denied")),
							"detail", type("string"),
							"release", type("string"),
							"key", type("object"),
							"plugins", array(type("object"))),
							"edge", "outcome"))),
					"tool", "complete", "edges"),
			true);

	private ToolCatalog() {
	}

	private static Map<String, Object> object(Map<String, Object> properties, String... required) {
		return properties("type", "object", "properties", properties, "required", List.of(required));
	}

	private static Map<String, Object> array(Map<String, Object> items) {
		return properties("type", "array", "items", items);
	}

	private static Map<String, Object> type(String name) {
		return properties("type", name);
	}

	/**
	 * Name, value, name, value - in the order written. {@code Map.of} orders differently in every JVM, and the tool list
	 * is part of a client's prompt: one that changes between sessions is never served from the client's prompt cache.
	 */
	private static Map<String, Object> properties(Object... namesAndValues) {
		Map<String, Object> map = new LinkedHashMap<>();
		for (int i = 0; i < namesAndValues.length; i += 2)
			map.put((String) namesAndValues[i], namesAndValues[i + 1]);
		return Collections.unmodifiableMap(map);
	}
}
