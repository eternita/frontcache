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
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.frontcache.io.AccessDeniedActionResponse;
import org.frontedge.mcp.FakeNode;
import org.frontedge.mcp.catalog.ToolCatalog;
import org.frontedge.mcp.catalog.ToolDefinition;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Every tool, against an edge of each kind: neither the keys nor a query's value is in an answer or in the log. */
public class NoSecretInASessionTest {

	private static final String SHARED_KEY = "fck_0123456789-from-the-environment";
	private static final String EDGE_KEY = "fck_9876543210-from-the-file";
	private static final String TOKEN = "a-password-reset-token";

	private static final String WEBHOOK = "hooks.example/services/T0/a-webhooks-path";
	private static final String HEADER = "a-shared-header-value";

	private static final String STORED = "{\"responseStatus\":\"OK\",\"key\":\"https://a/reset?token=" + TOKEN
			+ "\",\"value\":{\"statusCode\":200,\"url\":\"https://a/reset?token=" + TOKEN + "\",\"headers\":{\"Location\":"
			+ "[\"/next?token=" + TOKEN + "\"],\"Set-Cookie\":[\"sid=" + TOKEN + "; Path=/\"]},\"content\":\""
			+ java.util.Base64.getEncoder().encodeToString(TOKEN.getBytes(java.nio.charset.StandardCharsets.UTF_8))
			+ "\",\"aNewerNodesBody\":\"" + TOKEN + "\"}}";

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	@Test
	public void theKeysAreNowhere() throws Exception {
		String denied = new ObjectMapper().writeValueAsString(new AccessDeniedActionResponse());
		try (FakeNode node = FakeNode.withKey("all", Map.of("get-from-cache", STORED,
				"get-plugin-config", "{\"responseStatus\":\"OK\",\"pluginConfig\":\"alerts.sinks.s.url = https://" + WEBHOOK + "\"}",
				"get-guard-config", "{\"responseStatus\":\"OK\",\"guardConfig\":\"a | header:X-Auth~" + HEADER + " | allow\"}",
				"get-guard-rules", "{\"responseStatus\":\"OK\",\"guardRules\":[{\"condition\":\"header:X-Auth~" + HEADER + "\"}]}",
				"set-config", "{\"responseStatus\":\"ERROR\",\"errorDescription\":\"changed\",\"currentContent\":\"a | header:X-Auth~"
						+ HEADER + " | allow\"}",
				"invalidate", "{\"responseStatus\":\"OK\",\"filter\":\"https://a/reset?token=" + TOKEN + "\"}")).holding(List.of("https://a/reset?token=" + TOKEN));
				FakeNode refusing = new FakeNode(Map.of("get-key-info", denied))) {
			Path config = folder.newFile("frontedge-mcp.conf").toPath();
			Files.writeString(config, "edges = [ { label = up, url = \"" + node.url() + "\", apiKey = \"" + EDGE_KEY + "\" }\n"
					+ "{ label = refusing, url = \"" + refusing.url() + "\" }\n"
					+ "{ label = down, url = \"http://127.0.0.1:1\" } ]\napiKey = ${FRONTCACHE_API_KEY}\n");
			Files.setPosixFilePermissions(config, PosixFilePermissions.fromString("rw-------"));

			try (McpProcess server = new McpProcess(folder.newFile().toPath(), Map.of("FRONTCACHE_API_KEY", SHARED_KEY),
					"--config", config.toString(), "--allow", "invalidate,config,cache,plugins")) {
				server.handshake();
				server.call("get-cached-keys", Map.of("edge", "up"));   // so that the masked key is known
				for (ToolDefinition tool : ToolCatalog.offered(Set.of("invalidate", "config", "cache", "plugins")))
					for (String edge : List.of("up", "refusing", "down")) {
						JsonNode result = server.call(tool.name(), arguments(tool, edge));
						assertTrue(tool.name() + ": " + result, result.has("structuredContent"));
					}
				assertEquals(0, server.endOfInput());

				String everything = server.output() + server.log();
				assertTrue("the keys page was read", everything.contains("https://a/reset?token=…"));
				assertTrue("the entry was read", everything.contains("/next?token=…"));
				String encoded = java.util.Base64.getEncoder().encodeToString(TOKEN.getBytes(java.nio.charset.StandardCharsets.UTF_8));
				for (String secret : List.of(SHARED_KEY, EDGE_KEY, TOKEN, encoded, WEBHOOK, HEADER))
					assertFalse(everything.contains(secret));
			}
		}
	}

	private static Map<String, Object> arguments(ToolDefinition tool, String edge) {
		Map<String, Object> arguments = new LinkedHashMap<>();
		if (tool.inputSchema().get("properties") instanceof Map<?, ?> properties && properties.containsKey("edge"))
			arguments.put("edge", edge);
		Map<String, Map<String, Object>> others = Map.ofEntries(
				Map.entry("guard-lookup", Map.of("requestId", "abc")),
				Map.entry("get-plugin-config", Map.of("plugin", "alerts")),
				Map.entry("reload-plugin-config", Map.of("plugin", "alerts")),
				Map.entry("check-config", Map.of("file", "guard-rules", "content", "a | uri~^/a | allow")),
				Map.entry("propose-config", Map.of("file", "guard-rules", "content", "a | uri~^/a | allow")),
				Map.entry("set-config", Map.of("file", "guard-rules", "content", "a | uri~^/a | allow", "baseHash", "0".repeat(64))),
				Map.entry("get-metrics", Map.of("names", List.of("frontcache_"))),
				Map.entry("get-from-cache", Map.of("key", "https://a/reset?token=…")),
				Map.entry("invalidate", Map.of("filter", "https://a/reset?token=…")),
				Map.entry("plugin-action", Map.of("action", "some-plugins-action")));
		arguments.putAll(others.getOrDefault(tool.name(), Map.of()));
		return arguments;
	}
}
