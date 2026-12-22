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
import java.util.Map;

import org.frontcache.io.ConfigFileStore;
import org.frontedge.mcp.FakeNode;
import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

/** {@code propose-config} and {@code check-config}: neither ever writes. */
public class ProposeConfigTest {

	private static final String RULES = "spam | uri~^/wp-admin | reject:403\n";

	private static final Map<String, String> FILES = Map.of("get-guard-config", file("guardConfig", RULES),
			"get-bots-config", file("botsConfig", "@type customer like guest\n"));

	@Test
	public void whatWouldChangeComesFirstWithTheHashOfWhatIsThere() throws IOException {
		try (FakeNode node = FakeNode.withKey("read", FILES)) {
			JsonNode row = propose(node, "guard-rules", RULES + "vip | client-type:customer | reject:403\n");
			JsonNode answer = row.get("answer");
			assertEquals("enforcing", answer.fieldNames().next());
			assertEquals("vip", answer.at("/enforcing/0/rule").asText());
			assertTrue(answer.get("ok").asBoolean());
			assertTrue(answer.get("diff").asText().contains("\n+vip | client-type"));
			assertEquals(ConfigFileStore.hash(RULES), row.get("baseHash").asText());
			assertTrue(node.requests().stream().allMatch(request -> request.get("action").startsWith("get-")));

			answer = propose(node, "guard-rules", RULES + "vip | client-type:custommer | allow\n").get("answer");
			assertFalse("the edge declares no such type", answer.get("ok").asBoolean());
			assertEquals(1, answer.get("errors").size());

			answer = propose(node, "guard-rules", RULES.replace("\n", "\r\n")).get("answer");
			assertTrue("the node writes \\n whatever it is sent", answer.get("unchanged").asBoolean());
		}
	}

	@Test
	public void aNodeWithoutTheFileGetsANewOne() throws IOException {
		try (FakeNode node = FakeNode.withKey("read", Map.of("get-guard-config",
				"{\"responseStatus\":\"ERROR\",\"errorDescription\":\"guard-rules.conf not found\"}"))) {
			JsonNode row = propose(node, "guard-rules", RULES);
			assertTrue(row.at("/answer/newFile").asBoolean());
			assertEquals(ConfigFileStore.hash(""), row.get("baseHash").asText());
		}
	}

	@Test
	public void aFileThatCouldNotBeReadIsNoEmptyOne() throws IOException {
		try (FakeNode node = FakeNode.withKey("read", Map.of("get-guard-config",
				"{\"responseStatus\":\"ERROR\",\"errorDescription\":\"disk failure\"}"))) {
			JsonNode row = propose(node, "guard-rules", RULES);
			assertEquals("refused", row.get("outcome").asText());
			assertFalse(row.has("answer"));
		}
	}

	@Test
	public void aPluginsFileIsNotCompared() throws IOException {
		try (FakeNode node = FakeNode.withKey("read", FILES)) {
			assertEquals("not-allowed", propose(node, "plugin:alerts", "alerts { }").get("outcome").asText());
			assertThrows(IllegalArgumentException.class, () -> propose(node, "frontcache.properties", "a=b"));
			assertEquals(0, node.everyRequest().size());
		}
	}

	@Test
	public void aCheckAsksNoNodeUnlessOneIsNamed() throws IOException {
		try (FakeNode node = FakeNode.withKey("read", FILES)) {
			ReadTools tools = Ask.tools(Ask.edge("e", node), Ask.dead("down"));
			Map<String, Object> rule = Map.of("file", "guard-rules", "content", "vip | client-type:custommer | allow");
			JsonNode alone = Ask.call(tools, "check-config", rule);
			assertTrue(alone.get("ok").asBoolean());
			assertTrue(alone.get("notChecked").toString().contains("client-type:custommer"));
			assertEquals(0, node.everyRequest().size());

			JsonNode against = Ask.call(tools, "check-config", with(rule, "edge", "e"));
			assertFalse(against.get("ok").asBoolean());
			assertEquals("2.17.0", against.get("edgeRelease").asText());

			JsonNode silent = Ask.call(tools, "check-config", with(rule, "edge", "down"));
			assertTrue(silent.get("notChecked").toString().contains("edge down, which gave no answer"));
		}
	}

	private static Map<String, Object> with(Map<String, Object> arguments, String name, Object value) {
		Map<String, Object> all = new java.util.HashMap<>(arguments);
		all.put(name, value);
		return all;
	}

	private static JsonNode propose(FakeNode node, String file, String content) {
		return Ask.row(node, "propose-config", Map.of("edge", "e", "file", file, "content", content));
	}

	private static String file(String field, String content) {
		return JsonNodeFactory.instance.objectNode().put("responseStatus", "OK").put(field, content).toString();
	}
}
