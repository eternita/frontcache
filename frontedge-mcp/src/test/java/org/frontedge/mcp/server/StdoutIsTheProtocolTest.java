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
package org.frontedge.mcp.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.frontedge.mcp.FakeNode;
import org.frontedge.mcp.catalog.ToolCatalog;
import org.frontedge.mcp.catalog.ToolDefinition;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * One stdout line that is not an MCP message ends a client's session, and the first unreachable edge - which is logged -
 * is what would write one.
 */
public class StdoutIsTheProtocolTest {

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private FakeNode node;

	@Before
	public void startNode() throws IOException {
		node = FakeNode.withKey("read", Map.of());
	}

	@After
	public void stop() {
		node.close();
	}

	@Test
	public void aWholeSessionWithAnUnreachableEdge() throws Exception {
		try (McpProcess server = launch(node.url() + " http://127.0.0.1:1")) {
			server.handshake();
			JsonNode tools = server.ask(McpProcess.LIST).at("/result/tools");
			assertEquals(ToolCatalog.READS.stream().map(ToolDefinition::name).toList(), tools.findValuesAsText("name"));
			for (JsonNode tool : tools)
				assertTrue(tool.get("name").asText(), tool.at("/annotations/readOnlyHint").asBoolean());

			JsonNode edges = server.call("list-edges", Map.of()).get("structuredContent");
			assertFalse(edges.get("complete").asBoolean(true));
			assertEquals("ok", edges.at("/edges/0/outcome").asText());
			assertEquals("unreachable", edges.at("/edges/1/outcome").asText());

			JsonNode stats = server.call("get-node-stats", Map.of("edge", "all")).get("structuredContent");
			assertEquals(1, stats.at("/edges/0/answer/aFieldOfANewerNode").asInt());

			assertEquals(0, server.endOfInput());
			assertTrue("the unreachable edge is on stderr: " + server.log(), server.log().contains("WARN"));
			assertFalse("without a stack trace: " + server.log(), server.log().contains("\tat "));
		}
	}

	/** What may not be called is not there to be called. */
	@Test
	public void aChangeIsListedOnlyUnderItsSwitch() throws Exception {
		assertEquals(List.of(), changesListed());
		assertEquals(List.of("invalidate"), changesListed("--allow", "invalidate"));
		List<String> write = changesListed("--allow-write");
		assertTrue(write.toString(), write.containsAll(List.of("plugin-action", "invalidate", "set-config", "reload")));
		for (String cache : List.of("purge", "dump-keys", "backup-index"))
			assertFalse(write.contains(cache));
	}

	private List<String> changesListed(String... args) throws Exception {
		try (McpProcess server = launch(node.url(), args)) {
			server.handshake();
			List<String> changes = new ArrayList<>();
			for (JsonNode tool : server.ask(McpProcess.LIST).at("/result/tools"))
				if (!tool.at("/annotations/readOnlyHint").asBoolean())
					changes.add(tool.get("name").asText());
			if (!changes.contains("invalidate"))
				assertTrue(server.ask("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":"
						+ "\"invalidate\",\"arguments\":{\"edge\":\"all\",\"filter\":\"/a\"}}}").toString().contains("rror"));
			assertEquals(0, server.endOfInput());
			assertEquals(List.of(), node.requests());
			return changes;
		}
	}

	/** A model reads the reason and calls again; an argument ignored is a filter it believes was applied. */
	@Test
	public void wrongArgumentsAreAResultThatSaysWhy() throws Exception {
		try (McpProcess server = launch(node.url())) {
			server.handshake();
			for (Map<String, Object> arguments : List.<Map<String, Object>>of(Map.of("edge", "nowhere"),
					Map.of("edge", "all", "adress", "203.0.113.7"), Map.of())) {
				JsonNode result = server.call("guard-lookup", arguments);
				assertTrue(arguments + ": " + result, result.path("isError").asBoolean());
				assertFalse(result.at("/content/0/text").asText().isEmpty());
			}
			assertEquals(0, server.endOfInput());
		}
	}

	/** What a client that speaks both revisions asks first: any prompt error sends it to the handshake. */
	@Test
	public void theDiscoverProbeIsAnsweredWithAnError() throws Exception {
		try (McpProcess server = launch(node.url())) {
			assertNotNull(server.ask("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"server/discover\",\"params\":{}}").get("error"));
			assertNotNull(server.ask(McpProcess.INITIALIZE).get("result"));
		}
	}

	/** The SDK never answers a request sent before the handshake; the process must not wait for it. */
	@Test
	public void theProcessEndsWithItsInputWhateverIsPending() throws Exception {
		try (McpProcess server = launch(node.url())) {
			assertNotNull(server.ask(McpProcess.INITIALIZE).get("result"));
			server.send(McpProcess.LIST);   // no notifications/initialized
			assertEquals(0, server.endOfInput());
		}
	}

	@Test
	public void aRefusedStartSaysWhyOnStderrOnly() throws Exception {
		refused("entry 1", "ftp://example.com");
		refused("what may be allowed is", node.url(), "--allow", "content,write");
		refused("the arguments are", node.url(), "--allow-writes");
		refused("the arguments are", node.url(), "--config");
		refused("is not a file", node.url(), "--config", folder.getRoot() + "/none.conf");
	}

	private void refused(String reason, String edges, String... args) throws Exception {
		try (McpProcess server = launch(edges, args)) {
			assertEquals(2, server.endOfInput());
			assertTrue(server.log(), server.log().contains(reason));
			assertEquals("", server.output());
		}
	}

	private McpProcess launch(String edges, String... args) throws IOException {
		return new McpProcess(folder.newFile().toPath(), Map.of("FRONTCACHE_EDGES", edges, "FRONTCACHE_API_KEY", "k"), args);
	}
}
