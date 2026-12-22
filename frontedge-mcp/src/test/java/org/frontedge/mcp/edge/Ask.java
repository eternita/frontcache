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

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.frontcache.client.FrontCacheClient;
import org.frontedge.mcp.FakeNode;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Calls a tool by its name, as a client does, and reads the result as the JSON a client gets. */
final class Ask {

	private static final ObjectMapper JSON = new ObjectMapper();

	private Ask() {
	}

	static Edge edge(String label, FakeNode node) {
		return new Edge(label, new FrontCacheClient(node.url(), "k"));
	}

	static Edge dead(String label) {
		return new Edge(label, new FrontCacheClient("http://127.0.0.1:1", "k"));
	}

	static Tools tools(Edge... edges) {
		return tools(new Settings(List.of(edges), Set.of(), false));
	}

	static Tools tools(Settings settings) {
		return new Tools(new Fleet(settings), settings);
	}

	static JsonNode call(Tools tools, String tool, Map<String, Object> arguments) {
		return JSON.valueToTree(tools.call(tools.offered().stream().filter(each -> each.name().equals(tool)).findFirst()
				.orElseThrow(), arguments));
	}

	/** One node, with these switches on. */
	static Tools allowing(FakeNode node, String... switches) {
		return tools(new Settings(List.of(edge("e", node)), Set.of(switches), false));
	}

	/** One tool asked of one node: that edge's row. */
	static JsonNode row(FakeNode node, String tool, Map<String, Object> arguments) {
		return call(tools(edge("e", node)), tool, arguments).at("/edges/0");
	}
}
