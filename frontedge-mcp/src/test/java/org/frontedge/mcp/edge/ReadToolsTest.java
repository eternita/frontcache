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
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import org.frontcache.io.ConfigFileStore;
import org.frontedge.mcp.FakeNode;
import org.frontedge.mcp.catalog.ToolCatalog;
import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

public class ReadToolsTest {

	private static final String FILE = "# ours\r\nspam | uri~^/x | reject:403 | dry-run\n";

	@Test
	public void aFileComesWithTheHashAWriteNeeds() throws IOException {
		Map<String, String> fields = Map.of("get-guard-config", "guardConfig", "get-bots-config", "botsConfig",
				"get-dynamic-urls-config", "dynamicURLsConfig", "get-fallbacks-config", "fallbacksConfig",
				"get-resilience-configs", "resilienceConfig");
		for (Map.Entry<String, String> file : fields.entrySet())
			try (FakeNode node = FakeNode.withKey("read", Map.of(file.getKey(), file(file.getValue())))) {
				JsonNode row = Ask.row(node, file.getKey(), Map.of("edge", "e"));
				assertEquals(FILE, row.at("/answer/" + file.getValue()).asText());
				assertEquals(ConfigFileStore.hash(FILE), row.get("baseHash").asText());
			}
	}

	@Test
	public void theResilienceFileOfAnOlderNodeIsReadUnderItsFormerName() throws IOException {
		try (FakeNode node = FakeNode.withKey("read", Map.of("get-hystrix-configs", file("resilienceConfig")))) {
			assertEquals("ok", Ask.row(node, "get-resilience-configs", Map.of("edge", "e")).get("outcome").asText());
		}
		try (FakeNode node = FakeNode.withKey("read", Map.of())) {
			assertEquals("the node does not have get-resilience-configs: it predates it",
					Ask.row(node, "get-resilience-configs", Map.of("edge", "e")).get("detail").asText());
		}
	}

	@Test
	public void anEdgeIsNamedByItsLabelOnly() throws IOException {
		try (FakeNode node = FakeNode.withKey("read", Map.of())) {
			ReadTools tools = Ask.tools(Ask.edge("us-1", node), Ask.edge("us-2", node));
			for (String edge : List.of(node.url(), "us-3", "US-1", ""))
				assertTrue(refused(tools, "get-node-stats", Map.of("edge", edge)).contains("us-1, us-2"));
			assertTrue(refused(tools, "get-guard-config", Map.of("edge", "all")).contains("one edge"));
			assertEquals(List.of(), node.everyRequest());
		}
	}

	@Test
	public void aLookupIsSentAsTheNodeSpellsIt() throws IOException {
		try (FakeNode node = FakeNode.withKey("read", Map.of("guard-lookup", "{\"responseStatus\":\"OK\"}"))) {
			ReadTools tools = Ask.tools(Ask.edge("e", node));
			Ask.call(tools, "guard-lookup", Map.of("edge", "all", "requestId", "abc", "day", "2026-12-21"));
			Ask.call(tools, "guard-lookup", Map.of("edge", "e", "address", "203.0.113.7"));
			assertEquals(List.of(Map.of("action", "guard-lookup", "request-id", "abc", "day", "2026-12-21"),
					Map.of("action", "guard-lookup", "address", "203.0.113.7")), node.requests());

			refused(tools, "guard-lookup", Map.of("edge", "e"));
			refused(tools, "guard-lookup", Map.of("edge", "e", "requestId", "abc", "address", "203.0.113.7"));
			refused(tools, "guard-lookup", Map.of("edge", "e", "address", "203.0.113.7", "day", "2026-12-21"));
			for (String day : List.of("2026-02-30", "21.12.2026", "2026-12-21&x=1"))
				refused(tools, "guard-lookup", Map.of("edge", "e", "requestId", "abc", "day", day));
			assertEquals(2, node.requests().size());
		}
	}

	@Test
	public void aPluginsFileIsNeverAskedFor() throws IOException {
		try (FakeNode node = FakeNode.withKey("read", Map.of("get-plugin-config", file("pluginConfig")))) {
			JsonNode row = Ask.row(node, "get-plugin-config", Map.of("edge", "e", "plugin", "alerts"));
			assertEquals("not-allowed", row.get("outcome").asText());
			assertEquals(List.of(), node.everyRequest());
		}
	}

	@Test
	public void everyKeyIsListedOnceWithItsQueryValuesMasked() throws IOException {
		List<String> held = new ArrayList<>(IntStream.range(0, 250).mapToObj(i -> "https://a/p?id=" + (1000 + i)).toList());
		held.add("https://a/q");
		try (FakeNode node = FakeNode.withKey("read", Map.of()).holding(held)) {
			ReadTools tools = Ask.tools(Ask.edge("e", node), Ask.edge("other", node));
			JsonNode first = Ask.call(tools, "get-cached-keys", Map.of("edge", "e")).at("/edges/0/answer");
			assertEquals(ToolCatalog.DEFAULT_KEYS, first.get("count").asInt());
			assertTrue(first.get("more").asBoolean());
			assertEquals("https://a/p?id=…", first.at("/keys/0").asText());
			String next = first.get("next").asText();

			JsonNode second = Ask.call(tools, "get-cached-keys", Map.of("edge", "e", "after", next)).at("/edges/0/answer");
			assertEquals(51, second.get("count").asInt());
			assertFalse(second.get("more").asBoolean());
			assertFalse(second.has("next"));
			assertEquals("https://a/q", second.at("/keys/50").asText());
			assertEquals("https://a/p?id=1199", node.requests().get(1).get("after"));

			assertEquals("another edge's cursor", "not-allowed",
					Ask.call(tools, "get-cached-keys", Map.of("edge", "other", "after", next)).at("/edges/0/outcome").asText());
		}
	}

	@Test
	public void longKeysMakeAShorterPageAndLoseNone() throws IOException {
		List<String> held = IntStream.range(0, 1000).mapToObj(i -> "https://a/" + (1000 + i) + "x".repeat(2000)).toList();
		try (FakeNode node = FakeNode.withKey("read", Map.of()).holding(held)) {
			ReadTools tools = Ask.tools(Ask.edge("e", node));
			int seen = 0;
			Map<String, Object> arguments = Map.of("edge", "e", "limit", 1000);
			while (true) {
				JsonNode result = Ask.call(tools, "get-cached-keys", arguments);
				assertFalse(result.get("truncated").asBoolean());
				JsonNode answer = result.at("/edges/0/answer");
				seen += answer.get("count").asInt();
				if (!answer.get("more").asBoolean())
					break;
				arguments = Map.of("edge", "e", "limit", 1000, "after", answer.get("next").asText());
			}
			assertEquals(1000, seen);
		}
	}

	@Test
	public void maskingKeepsNamesAndHidesValues() {
		assertEquals("https://a/b", CacheKeys.masked("https://a/b"));
		assertEquals("/b?utm=…&token=…&empty=", CacheKeys.masked("/b?utm=x&token=a=b?c&empty="));
		assertEquals("/b?…", CacheKeys.masked("/b?s3cret"));
		assertEquals("/b?", CacheKeys.masked("/b?"));
		assertEquals("/b;jsessionid=…/c?x=…", CacheKeys.masked("/b;jsessionid=A1$2/c?x=1"));
	}

	@Test
	public void anAnswerTooLargeIsLeftOutWholeAndSaidSo() throws IOException {
		String half = "{\"responseStatus\":\"OK\",\"guardRules\":\"" + "x".repeat(Fleet.MAX_ANSWERS * 2 / 3) + "\"}";
		String huge = "{\"responseStatus\":\"OK\",\"botRules\":\"" + "x".repeat(Fleet.MAX_ANSWERS) + "\"}";
		try (FakeNode node = FakeNode.withKey("read", Map.of("get-guard-rules", half, "get-bots", huge))) {
			ReadTools tools = Ask.tools(Ask.edge("us-1", node), Ask.edge("us-2", node));
			JsonNode both = Ask.call(tools, "get-guard-rules", Map.of("edge", "all"));
			assertTrue(both.get("truncated").asBoolean());
			assertFalse(both.get("complete").asBoolean());
			assertTrue(both.at("/edges/0").has("answer"));
			assertFalse(both.at("/edges/1").has("answer"));
			assertTrue(both.at("/edges/1/detail").asText().endsWith("ask this edge alone"));

			assertFalse(Ask.call(tools, "get-guard-rules", Map.of("edge", "us-2")).get("truncated").asBoolean());
			assertTrue(Ask.call(tools, "get-bots", Map.of("edge", "us-2")).at("/edges/0/detail").asText()
					.endsWith("read on the node"));
		}
	}

	private static String refused(ReadTools tools, String tool, Map<String, Object> arguments) {
		return assertThrows(IllegalArgumentException.class, () -> Ask.call(tools, tool, arguments)).getMessage();
	}

	private static String file(String field) {
		return JsonNodeFactory.instance.objectNode().put("responseStatus", "OK").put(field, FILE).toString();
	}
}
