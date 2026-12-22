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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import org.frontcache.client.FrontCacheClient;
import org.frontcache.io.AccessDeniedActionResponse;
import org.frontedge.mcp.FakeNode;
import org.junit.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

public class EdgeProbeTest {

	private static final String READ_KEY =
			"{\"action\":\"get-key-info\",\"responseStatus\":\"OK\",\"keyed\":true,\"name\":\"mcp-ops\",\"scopes\":[\"read\"]}";

	private static final String STATS = "{\"action\":\"get-node-stats\",\"responseStatus\":\"OK\",\"version\":\"2.17.0\","
			+ "\"aFieldOfANewerNode\":1,\"plugins\":[{\"id\":\"alerts\",\"state\":\"started\"}]}";

	@Test
	public void aNodeWithANamedKey() throws IOException {
		Map<String, Object> row = probe(Map.of("get-key-info", READ_KEY, "get-node-stats", STATS));
		assertEquals("ok", row.get("outcome"));
		assertEquals("2.17.0", row.get("release"));
		assertEquals(Map.of("kind", "named", "name", "mcp-ops", "scopes", List.of("read")), row.get("key"));
		assertEquals(List.of(Map.of("id", "alerts", "state", "started")), row.get("plugins"));
	}

	@Test
	public void anOlderNodesPingIsNeitherAKeyNorARelease() throws IOException {
		Map<String, Object> row = probe(Map.of());
		assertEquals("ok", row.get("outcome"));
		assertEquals(EdgeProbe.RELEASE_UNKNOWN, row.get("release"));
		assertEquals(Map.of("kind", "legacy"), row.get("key"));
	}

	@Test
	public void aNodeWithNoKeyAtAllIsOpen() throws IOException {
		Map<String, Object> row = probe(Map.of("get-node-stats", STATS, "get-key-info",
				"{\"action\":\"get-key-info\",\"responseStatus\":\"OK\",\"keyed\":false,\"name\":null,\"scopes\":[]}"));
		assertEquals(Map.of("kind", "open"), row.get("key"));
	}

	@Test
	public void aRefusedKeyIsDenied() throws IOException {
		String denied = new ObjectMapper().writeValueAsString(new AccessDeniedActionResponse());
		Map<String, Object> row = probe(Map.of("get-key-info", denied, "get-node-stats", denied));
		assertEquals("denied", row.get("outcome"));
		assertNull(row.get("release"));
	}

	@Test
	public void aKeyWithoutReadNamesTheScopeItLacks() throws IOException {
		Map<String, Object> row = probe(Map.of("get-key-info", READ_KEY, "get-node-stats",
				"{\"action\":\"get-node-stats\",\"responseStatus\":\"ERROR\",\"denied\":\"scope\",\"keyName\":\"cms\",\"requiredScope\":\"read\"}"));
		assertEquals("scope-denied", row.get("outcome"));
		assertEquals("key cms lacks the scope read", row.get("detail"));
	}

	/** {@code {}} parses into an OK answer of a node with no key, unless the probe says otherwise. */
	@Test
	public void anAnswerThatIsNotANodesIsUnreachable() throws IOException {
		for (String body : List.of("{}", "<html>502 Bad Gateway</html>", ""))
			assertEquals(body, "unreachable", probe(Map.of("get-key-info", body)).get("outcome"));
	}

	@Test
	public void oneSilentEdgeMakesTheAnswerIncomplete() throws IOException {
		try (FakeNode node = new FakeNode(Map.of("get-key-info", READ_KEY, "get-node-stats", STATS))) {
			Edge up = new Edge("up", new FrontCacheClient(node.url(), "k"));
			Edge down = new Edge("down", new FrontCacheClient("http://127.0.0.1:1", "k"));

			assertTrue((Boolean) EdgeProbe.listEdges(List.of(up)).get("complete"));
			Map<String, Object> both = EdgeProbe.listEdges(List.of(down, up));
			assertFalse((Boolean) both.get("complete"));
			assertEquals(List.of("unreachable", "ok"), rows(both).stream().map(row -> row.get("outcome")).toList());
		}
	}

	private static Map<String, Object> probe(Map<String, String> answers) throws IOException {
		try (FakeNode node = new FakeNode(answers)) {
			return rows(EdgeProbe.listEdges(List.of(new Edge("e", new FrontCacheClient(node.url(), "k"))))).get(0);
		}
	}

	@SuppressWarnings("unchecked")
	private static List<Map<String, Object>> rows(Map<String, Object> result) {
		return (List<Map<String, Object>>) result.get("edges");
	}
}
