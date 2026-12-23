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
package org.frontcache.tests.mcp;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import org.frontcache.io.ActionResponse;
import org.frontcache.client.FrontCacheClient;
import org.frontcache.tests.TestConfig;
import org.frontcache.tests.base.ApiKeys;
import org.frontcache.tests.base.TestsBase;
import org.frontedge.mcp.server.McpProcess;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * The installed {@code frontedge-mcp} (2.17.0) against the two nodes: what it reads, and that a change reaches the
 * standalone node with a key and a switch for it, and with neither alone. The node's home gets a
 * {@code conf/management-keys.conf} for the test and loses it after; its {@code guard-rules.conf} is checked in, and is
 * put back whatever the test did to it.
 */
public class McpTests extends TestsBase {

	private static final String READ = "fck_e2e_mcp_read_0123456789abcdef0123456789abcdef0123456789";
	private static final String CONFIG = "fck_e2e_mcp_config_0123456789abcdef0123456789abcdef01234567";

	private static final String STANDALONE = TestConfig.FRONTCACHE_STANDALONE_TEST_BASE_URI_LOCALHOST;
	private static final String STANDALONE_LABEL = "localhost:9080";

	private static final String RULE = "mcp-e2e | uri~^/common/mcp-e2e/ | reject:403 No | dry-run";

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private Path keysFile;
	private Path guardRules;
	private byte[] guardRulesBefore;

	@Before
	public void setUp() throws Exception {
		super.setUp();
		Path conf = Path.of(System.getProperty(TestConfig.FRONTCACHE_TEST_PROJECT_DIR_KEY), "FRONTCACHE_HOME_STANDALONE/conf");
		keysFile = conf.resolve("management-keys.conf");
		guardRules = conf.resolve("guard-rules.conf");
		guardRulesBefore = Files.readAllBytes(guardRules);
		Files.writeString(keysFile, "mcp-read | read | " + hash(READ) + "\nmcp-ops | read, invalidate, config | " + hash(CONFIG) + "\n");
		assertTrue(frontcacheClientStandalone.reloadManagementKeys().isApplied());
	}

	@After
	public void tearDown() throws Exception {
		Files.deleteIfExists(keysFile);
		if (!java.util.Arrays.equals(guardRulesBefore, Files.readAllBytes(guardRules))) {
			Files.write(guardRules, guardRulesBefore);
			frontcacheClientStandalone.call(Map.of("action", "reload-guard-rules"), ActionResponse.class);
		}
		assertEquals("absent", frontcacheClientStandalone.reloadManagementKeys().getFileState());
		super.tearDown();
	}

	@Test
	public void bothNodesAreRead() throws Exception {
		String edges = STANDALONE + " " + TestConfig.FRONTCACHE_FILTER_TEST_BASE_URI_LOCALHOST;
		try (McpProcess server = launch(edges, ApiKeys.TEST_API_KEY_LOCALHOST)) {
			for (String tool : List.of("list-edges", "get-node-stats", "get-guard-rules", "get-bots")) {
				JsonNode result = server.call(tool, "list-edges".equals(tool) ? Map.of() : Map.of("edge", "all"))
						.get("structuredContent");
				assertTrue(result.toString(), result.get("complete").asBoolean());
				assertEquals(2, result.get("edges").size());
			}
			assertEquals("the master key could write", "server",
					server.call("list-edges", Map.of()).at("/structuredContent/edges/0/enforcedBy").asText());
			assertEquals(0, server.endOfInput());
		}
	}

	/** The one gate that holds against an agent that has the key and a shell is the node's. */
	@Test
	public void aReadKeyChangesNothingWhateverIsAllowedHere() throws Exception {
		try (McpProcess server = launch(STANDALONE, READ, "--allow-write")) {
			assertEquals("node", server.call("list-edges", Map.of()).at("/structuredContent/edges/0/enforcedBy").asText());
			JsonNode refused = setGuardRules(server, before() + RULE + "\n", baseHash(server));
			assertEquals("not-allowed", refused.get("outcome").asText());
			assertTrue(refused.toString(), refused.get("detail").asText().contains("key mcp-read lacks config"));
			assertEquals(0, server.endOfInput());
		}
		ActionResponse direct = new FrontCacheClient(STANDALONE, READ).call(Map.of("action", "set-config", "file",
				"guard-rules", "content", before() + RULE + "\n"), ActionResponse.class);
		assertTrue("the node itself refuses the key", direct.isScopeDenied());
		assertArrayEquals(guardRulesBefore, Files.readAllBytes(guardRules));
	}

	@Test
	public void aRuleIsProposedWrittenReadBackAndUndone() throws Exception {
		try (McpProcess server = launch(STANDALONE, CONFIG, "--allow", "config")) {
			String after = before() + "\n" + RULE + "\n";
			JsonNode proposed = row(server, "propose-config", Map.of("edge", STANDALONE_LABEL, "file", "guard-rules", "content", after));
			assertTrue(proposed.toString(), proposed.at("/answer/ok").asBoolean());
			assertArrayEquals("proposing writes nothing", guardRulesBefore, Files.readAllBytes(guardRules));

			JsonNode written = setGuardRules(server, after, proposed.get("baseHash").asText());
			assertEquals(written.toString(), "ok", written.get("outcome").asText());
			assertTrue(written.at("/answer/written").asBoolean());
			assertTrue(written.at("/answer/applied").asBoolean());
			assertEquals("a dry run refuses nobody", 0, written.at("/answer/enforcing").size());
			assertEquals(after, Files.readString(guardRules));
			assertTrue("the node runs it", rules(server).contains("mcp-e2e"));

			JsonNode stale = setGuardRules(server, before(), proposed.get("baseHash").asText());
			assertEquals("refused", stale.get("outcome").asText());
			assertEquals(after, stale.at("/answer/currentContent").asText());

			Map<String, Object> undo = new com.fasterxml.jackson.databind.ObjectMapper().convertValue(
					written.at("/answer/undo/arguments"), new com.fasterxml.jackson.core.type.TypeReference<>() { });
			JsonNode undone = row(server, written.at("/answer/undo/tool").asText(), undo);
			assertEquals(undone.toString(), "ok", undone.get("outcome").asText());
			assertFalse(rules(server).contains("mcp-e2e"));
			assertEquals(0, server.endOfInput());
		}
		assertArrayEquals("byte for byte", guardRulesBefore, Files.readAllBytes(guardRules));
	}

	/** An agent that is never shown a value changes the file around it, and the value stays where it was. */
	@Test
	public void aFileShownMaskedIsChangedWithoutLosingWhatWasMasked() throws Exception {
		String secret = "e2e-shared-s3cr3t";
		String raw = before() + "\n# how: https://docs.example/" + secret + "\n"
				+ "mcp-direct | uri~^/common/mcp-e2e/ ; !header:X-Origin-Auth~" + secret + " | reject:403 No | dry-run\n";
		Files.writeString(guardRules, raw);
		try (McpProcess server = launch(STANDALONE, CONFIG, "--allow", "config")) {
			row(server, "reload-guard-rules", Map.of("edge", STANDALONE_LABEL));
			JsonNode read = row(server, "get-guard-config", Map.of("edge", STANDALONE_LABEL));
			String shown = read.at("/answer/guardConfig").asText();
			assertTrue(shown, shown.contains("!header:X-Origin-Auth~<fc-redacted> |"));

			JsonNode written = setGuardRules(server, shown + RULE + "\n", read.get("baseHash").asText());
			assertEquals(written.toString(), "ok", written.get("outcome").asText());
			assertEquals(raw + RULE + "\n", Files.readString(guardRules));
			assertTrue(rules(server).containsAll(List.of("mcp-direct", "mcp-e2e")));

			Map<String, Object> undo = new com.fasterxml.jackson.databind.ObjectMapper().convertValue(
					written.at("/answer/undo/arguments"), new com.fasterxml.jackson.core.type.TypeReference<>() { });
			assertEquals("ok", row(server, "set-config", undo).get("outcome").asText());
			assertEquals("byte for byte", raw, Files.readString(guardRules));

			assertEquals("refused", row(server, "get-plugin-config", Map.of("edge", STANDALONE_LABEL, "plugin", "none")).get("outcome").asText());
			assertEquals(0, server.endOfInput());
			assertFalse("the value is in no answer and in no log line", (server.output() + server.log()).contains(secret));
		}
	}

	@Test
	public void aTaggedPageIsInvalidatedAndNothingElse() throws Exception {
		webClient.getPage(STANDALONE + "common/invalidation-tags/a.jsp");
		try (McpProcess server = launch(STANDALONE, CONFIG, "--allow", "invalidate")) {
			Map<String, Object> page = Map.of("edge", STANDALONE_LABEL, "key", "/common/invalidation-tags/a.jsp");
			assertTrue(row(server, "get-from-cache", page).at("/answer/cached").asBoolean());
			assertEquals("ok", row(server, "invalidate", Map.of("edge", STANDALONE_LABEL, "filter", "no-such-tag")).get("outcome").asText());
			assertTrue(row(server, "get-from-cache", page).at("/answer/cached").asBoolean());
			assertEquals("ok", row(server, "invalidate", Map.of("edge", STANDALONE_LABEL, "filter", "banana")).get("outcome").asText());
			assertFalse(row(server, "get-from-cache", page).at("/answer/cached").asBoolean());

			assertEquals("not-allowed", row(server, "invalidate", Map.of("edge", STANDALONE_LABEL, "filter", "*")).get("outcome").asText());
			assertEquals(0, server.endOfInput());
		}
	}

	@Test
	public void everyReloadIsAnsweredByTheNode() throws Exception {
		try (McpProcess server = launch(STANDALONE, CONFIG, "--allow", "config")) {
			for (String reload : List.of("reload-guard-rules", "reload-bots", "reload-dynamic-urls", "reload-fallbacks",
					"reload-resilience", "reload-management-keys", "reload")) {
				JsonNode row = row(server, reload, Map.of("edge", "all"));
				assertEquals(reload + ": " + row, "ok", row.get("outcome").asText());
			}
			frontcacheClientStandalone.removeFromCacheAll();
			assertEquals("the node still reaches its origin", 200, webClient.getPage(STANDALONE + "common/invalidation-tags/a.jsp")
					.getWebResponse().getStatusCode());
			assertEquals("refused", row(server, "reload-plugin-config", Map.of("edge", "all", "plugin", "none")).get("outcome").asText());
			assertEquals(0, server.endOfInput());
		}
	}

	private String before() {
		return new String(guardRulesBefore, StandardCharsets.UTF_8);
	}

	private static String baseHash(McpProcess server) throws Exception {
		return row(server, "get-guard-config", Map.of("edge", STANDALONE_LABEL)).get("baseHash").asText();
	}

	private static JsonNode setGuardRules(McpProcess server, String content, String baseHash) throws Exception {
		return row(server, "set-config",
				Map.of("edge", STANDALONE_LABEL, "file", "guard-rules", "content", content, "baseHash", baseHash));
	}

	private static List<String> rules(McpProcess server) throws Exception {
		return row(server, "get-guard-rules", Map.of("edge", STANDALONE_LABEL)).at("/answer/guardRules").findValuesAsText("name");
	}

	private static JsonNode row(McpProcess server, String tool, Map<String, Object> arguments) throws Exception {
		JsonNode result = server.call(tool, arguments);
		assertTrue(result.toString(), result.has("structuredContent"));
		return result.at("/structuredContent/edges/0");
	}

	private McpProcess launch(String edges, String key, String... args) throws Exception {
		McpProcess server = new McpProcess(folder.newFile().toPath(),
				Map.of("FRONTCACHE_EDGES", edges, "FRONTCACHE_API_KEY", key), args);
		server.handshake();
		return server;
	}

	private static String hash(String secret) throws Exception {
		return "sha256:" + HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
				.digest(secret.getBytes(StandardCharsets.UTF_8)));
	}
}
