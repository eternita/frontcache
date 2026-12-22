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

import org.frontcache.io.AccessDeniedActionResponse;
import org.frontedge.mcp.FakeNode;
import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

public class ListEdgesTest {

	@Test
	public void aNodeWithANamedKey() throws IOException {
		JsonNode row = list(FakeNode.withKey("read", Map.of()));
		assertEquals("ok", row.get("outcome").asText());
		assertEquals("2.17.0", row.get("release").asText());
		assertEquals("{\"kind\":\"named\",\"name\":\"mcp-ops\",\"scopes\":[\"read\"]}", row.get("key").toString());
		assertEquals("[{\"id\":\"alerts\",\"state\":\"started\"}]", row.get("plugins").toString());
	}

	@Test
	public void anOlderNodesPingIsNeitherAKeyNorARelease() throws IOException {
		JsonNode row = list(new FakeNode(Map.of("get-node-stats",
				"{\"action\":\"get-node-stats\",\"responseStatus\":\"OK\",\"cachedEntries\":1}")));
		assertEquals("ok", row.get("outcome").asText());
		assertEquals("before 2.17.0", row.get("release").asText());
		assertEquals("{\"kind\":\"legacy\"}", row.get("key").toString());
	}

	@Test
	public void aRefusedKeyIsDenied() throws IOException {
		String denied = new ObjectMapper().writeValueAsString(new AccessDeniedActionResponse());
		JsonNode row = list(new FakeNode(Map.of("get-key-info", denied, "get-node-stats", denied)));
		assertEquals("denied", row.get("outcome").asText());
		assertFalse(row.has("release"));
	}

	@Test
	public void aKeyWithoutReadIsStillNamed() throws IOException {
		JsonNode row = list(FakeNode.withKey("invalidate", Map.of("get-node-stats", "{\"action\":\"get-node-stats\","
				+ "\"responseStatus\":\"ERROR\",\"denied\":\"scope\",\"keyName\":\"mcp-ops\",\"requiredScope\":\"read\"}")));
		assertEquals("scope-denied", row.get("outcome").asText());
		assertEquals("mcp-ops", row.at("/key/name").asText());
		assertEquals("server", row.get("enforcedBy").asText());
	}

	@Test
	public void everyEdgeIsAskedAndTheAnswerSaysOneWasSilent() throws IOException {
		try (FakeNode node = FakeNode.withKey("read", Map.of())) {
			JsonNode both = Ask.call(Ask.tools(Ask.dead("down"), Ask.edge("up", node)), "list-edges", Map.of());
			assertFalse(both.get("complete").asBoolean());
			assertEquals(List.of("unreachable", "ok"), both.get("edges").findValuesAsText("outcome"));
			assertTrue(Ask.call(Ask.tools(Ask.edge("up", node)), "list-edges", Map.of()).get("complete").asBoolean());
		}
	}

	private static JsonNode list(FakeNode node) {
		try (node) {
			return Ask.row(node, "list-edges", Map.of());
		}
	}
}
