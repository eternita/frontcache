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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.frontedge.mcp.FakeNode;
import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;

/** Read-only is said to be the node's only when the node said so. */
public class ReadOnlyKeyTest {

	private static final Map<String, String> RULES =
			Map.of("get-guard-rules", "{\"responseStatus\":\"OK\",\"guardRules\":[]}");

	@Test
	public void onlyANamedKeyThatOnlyReadsIsEnforcedByTheNode() throws IOException {
		enforcedBy("node", "read");
		enforcedBy("node", "metrics,read");
		enforcedBy("server", "read,invalidate");
		enforcedBy("server", "read,config");
		enforcedBy("server", "all");
		enforcedBy("server", "read,aScopeOfANewerNode");
		enforcedBy("server", Map.of("get-key-info", FakeNode.key("master", "all")));
		enforcedBy("server", Map.of("get-key-info", FakeNode.PING));
		enforcedBy("server", Map.of("get-key-info",
				"{\"action\":\"get-key-info\",\"responseStatus\":\"OK\",\"keyed\":false,\"name\":null,\"scopes\":[]}"));
	}

	@Test
	public void aRequiredReadKeyKeepsEveryOtherEdgeFromBeingCalled() throws IOException {
		try (FakeNode reads = FakeNode.withKey("read", RULES); FakeNode writes = FakeNode.withKey("read,config", RULES)) {
			ReadTools tools = Ask.tools(
					new Settings(List.of(Ask.edge("reads", reads), Ask.edge("writes", writes)), Set.of(), true));

			JsonNode result = Ask.call(tools, "get-guard-rules", Map.of("edge", "all"));
			assertEquals(List.of("ok", "not-allowed"), result.get("edges").findValuesAsText("outcome"));
			assertFalse(result.get("complete").asBoolean());
			assertTrue(result.at("/edges/1/detail").asText().contains("read, config"));
			assertEquals(1, reads.requests().size());
			assertEquals(List.of(), writes.requests());

			assertTrue(Ask.call(tools, "list-edges", Map.of()).at("/edges/1").has("notCalled"));
		}
	}

	@Test
	public void theKeyIsAskedAboutOnceAMinuteAndAgainAfterARefusal() throws IOException {
		Map<String, String> answers = new java.util.concurrent.ConcurrentHashMap<>(RULES);
		answers.put("get-node-stats", FakeNode.STATS);
		answers.put("get-key-info", FakeNode.key("mcp-ops", "read"));
		try (FakeNode node = new FakeNode(answers)) {
			ReadTools tools = Ask.tools(Ask.edge("e", node));
			Ask.call(tools, "get-guard-rules", Map.of("edge", "e"));
			Ask.call(tools, "get-guard-rules", Map.of("edge", "e"));
			assertEquals(1, asked(node));

			answers.put("get-guard-rules", "{\"responseStatus\":\"ERROR\",\"errorDescription\":\"Access denied to it\"}");
			assertEquals("denied", Ask.call(tools, "get-guard-rules", Map.of("edge", "e")).at("/edges/0/outcome").asText());
			Ask.call(tools, "get-guard-rules", Map.of("edge", "e"));
			assertEquals(2, asked(node));
		}
	}

	private static long asked(FakeNode node) {
		return node.everyRequest().stream().filter(request -> "get-key-info".equals(request.get("action"))).count();
	}

	private static void enforcedBy(String expected, String scopes) throws IOException {
		enforcedBy(expected, Map.of("get-key-info", FakeNode.key("mcp-ops", scopes)));
	}

	private static void enforcedBy(String expected, Map<String, String> keyInfo) throws IOException {
		try (FakeNode node = FakeNode.withKey("read", keyInfo)) {
			assertEquals(keyInfo.toString(), expected, Ask.row(node, "list-edges", Map.of()).get("enforcedBy").asText());
		}
	}
}
