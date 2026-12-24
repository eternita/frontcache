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
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import org.frontcache.license.BuildInfo;
import org.frontedge.mcp.FakeNode;
import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;

/** Nothing says which plugin action writes, so one is called only where the node would refuse the write. */
public class PluginActionsTest {

	private static final String ANSWER = "{\"action\":\"shield-status\",\"responseStatus\":\"OK\",\"bans\":3}";

	@Test
	public void aNodesHelpWithoutItsOwnActions() throws IOException {
		try (FakeNode node = FakeNode.withKey("read", Map.of("help", "{\"action\":\"help\",\"responseStatus\":\"OK\","
				+ "\"actionsDescription\":{\"get-bots\":\"x\",\"put-to-cache\":\"x\",\"shield-status\":\"what is held\"}}"))) {
			assertEquals("{\"shield-status\":\"what is held\"}",
					Ask.row(node, "list-plugin-actions", Map.of("edge", "e")).at("/answer/actions").toString());
		}
	}

	@Test
	public void onlyAKeyTheNodeWouldRefuseAWriteFromIsUsed() throws IOException {
		String own = "{\"action\":\"get-node-stats\",\"responseStatus\":\"OK\",\"version\":\""
				+ BuildInfo.current().getVersion() + "\"}";
		assertEquals("ok", outcome(Map.of()));
		assertEquals("ok", outcome(Map.of("get-key-info", FakeNode.key("ops", "read,config"), "get-node-stats", own)));
		// on a node of another release the name could be an action of the node's own, which that key may make
		String other = "{\"action\":\"get-node-stats\",\"responseStatus\":\"OK\",\"version\":\"99.0.0\"}";
		assertEquals("not-allowed", outcome(Map.of("get-key-info", FakeNode.key("ops", "read,config"), "get-node-stats", other)));
		for (String keyInfo : List.of(FakeNode.key("ops", "read,plugins"), FakeNode.key("ops", "all"),
				FakeNode.key("master", "all"), FakeNode.PING,
				"{\"action\":\"get-key-info\",\"responseStatus\":\"OK\",\"keyed\":false,\"scopes\":[]}"))
			assertEquals(keyInfo, "not-allowed", outcome(Map.of("get-key-info", keyInfo, "get-node-stats", own)));
	}

	@Test
	public void theParametersGoAsTheyAre() throws IOException {
		try (FakeNode node = FakeNode.withKey("read", Map.of("shield-status", ANSWER))) {
			JsonNode row = Ask.row(node, "plugin-action",
					Map.of("edge", "e", "action", "shield-status", "params", Map.of("address", "203.0.113.7&action=x")));
			assertEquals(3, row.at("/answer/bans").asInt());
			assertEquals(List.of(Map.of("address", "203.0.113.7&action=x", "action", "shield-status")), node.requests());
		}
	}

	@Test
	public void anActionNoPluginAnswersIsNotBlamedOnTheNodesRelease() throws IOException {
		try (FakeNode node = FakeNode.withKey("read", Map.of())) {
			JsonNode row = Ask.row(node, "plugin-action", Map.of("edge", "e", "action", "shield-status"));
			assertEquals("unsupported", row.get("outcome").asText());
			assertEquals("no plugin on this node answers shield-status", row.get("detail").asText());
		}
	}

	@Test
	public void theNodesOwnActionsAreNotReachedThisWay() throws IOException {
		try (FakeNode node = FakeNode.withKey("read", Map.of())) {
			for (String action : List.of("invalidate", "put-to-cache", "set-config", "get-bots", "help", "Shield", "a b", ""))
				refused(node, Map.of("edge", "e", "action", action));
			assertTrue(refused(node, Map.of("edge", "e", "action", "shield-status", "params", Map.of("action", "purge")))
					.contains("may not hold action"));
			assertEquals(List.of(), node.everyRequest());
		}
	}

	private static String refused(FakeNode node, Map<String, Object> arguments) {
		return assertThrows(arguments.toString(), IllegalArgumentException.class,
				() -> Ask.row(node, "plugin-action", arguments)).getMessage();
	}

	private static String outcome(Map<String, String> answers) throws IOException {
		Map<String, String> all = new java.util.HashMap<>(Map.of("shield-status", ANSWER));
		all.putAll(answers);
		try (FakeNode node = FakeNode.withKey("read", all)) {
			String outcome = Ask.row(node, "plugin-action", Map.of("edge", "e", "action", "shield-status")).get("outcome").asText();
			assertEquals("ok".equals(outcome) ? 1 : 0, node.requests().size());
			return outcome;
		}
	}
}
