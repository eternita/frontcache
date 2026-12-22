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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.frontcache.license.BuildInfo;
import org.frontedge.mcp.FakeNode;
import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;

/** What is sent to a node, and what is said of a change that was not made or may have been. */
public class ChangeToolsTest {

	private static final String OK = "{\"responseStatus\":\"OK\"}";

	@Test
	public void anInvalidationIsSentAsNamed() throws IOException {
		try (FakeNode node = FakeNode.withKey("read,invalidate", Map.of("invalidate", OK))) {
			assertEquals("ok", row(node, "invalidate", Map.of("edge", "all", "filter", "/a?b=c"), "invalidate")
					.get("outcome").asText());
			assertEquals(List.of(Map.of("action", "invalidate", "filter", "/a?b=c")), node.requests());
			assertThrows(IllegalArgumentException.class,
					() -> row(node, "invalidate", Map.of("edge", "e", "filter", " "), "invalidate"));
		}
	}

	/** As on the node: the scope invalidate removes entries, and only cache empties a node. */
	@Test
	public void emptyingANodeNeedsItsOwnSwitchAndOneEdge() throws IOException {
		try (FakeNode node = FakeNode.withKey("all", Map.of("invalidate", OK))) {
			JsonNode row = row(node, "invalidate", Map.of("edge", "e", "filter", "*"), "invalidate", "config", "plugins");
			assertEquals("not-allowed", row.get("outcome").asText());
			assertTrue(row.get("detail").asText(), row.get("detail").asText().contains("needs cache allowed"));
			assertThrows(IllegalArgumentException.class,
					() -> row(node, "invalidate", Map.of("edge", "all", "filter", " * "), "cache"));
			assertEquals(List.of(), node.everyRequest());

			assertEquals("ok", row(node, "invalidate", Map.of("edge", "e", "filter", "*"), "cache").get("outcome").asText());
		}
	}

	/** A shortened key sent as it is removes nothing, and the node says OK. */
	@Test
	public void aMaskedKeyIsInvalidatedWholeAndStaysMasked() throws IOException {
		String whole = "/reset?token=s3cret";
		try (FakeNode node = FakeNode.withKey("read,invalidate",
				Map.of("invalidate", "{\"responseStatus\":\"OK\",\"filter\":\"" + whole + "\"}")).holding(List.of(whole))) {
			Tools tools = Ask.allowing(node, "invalidate");
			Map<String, Object> masked = Map.of("edge", "e", "filter", "/reset?token=…");
			assertEquals("not listed yet", "not-allowed", row(tools, "invalidate", masked).get("outcome").asText());
			assertEquals(List.of(), node.requests());

			Ask.call(tools, "get-cached-keys", Map.of("edge", "e"));
			JsonNode row = row(tools, "invalidate", masked);
			assertEquals(whole, node.requests().get(1).get("filter"));
			assertEquals("/reset?token=…", row.at("/answer/filter").asText());
			assertFalse(row.toString().contains("s3cret"));
		}
	}

	@Test
	public void aKeyWithoutTheScopeIsNotUsed() throws IOException {
		try (FakeNode node = FakeNode.withKey("read,invalidate", Map.of("reload-bots", OK))) {
			JsonNode row = row(node, "reload-bots", Map.of("edge", "e"), "config");
			assertEquals("not-allowed", row.get("outcome").asText());
			assertEquals("key mcp-ops lacks config: the node would refuse it", row.get("detail").asText());
			assertEquals(List.of(), node.requests());
		}
	}

	/** The commonest agent key of a CMS holds nothing but its scope. */
	@Test
	public void aKeyThatMayChangeNeedNotRead() throws IOException {
		String denied = "{\"responseStatus\":\"ERROR\",\"denied\":\"scope\",\"keyName\":\"cms\",\"requiredScope\":\"read\"}";
		try (FakeNode node = FakeNode.withKey("invalidate", Map.of("get-node-stats", denied, "invalidate", OK))) {
			assertEquals("ok", row(node, "invalidate", Map.of("edge", "e", "filter", "tag"), "invalidate").get("outcome").asText());
		}
	}

	/** A key changed on the node a second ago is what counts, not what was remembered of it. */
	@Test
	public void theKeyIsAskedAboutBeforeEachChange() throws IOException {
		try (FakeNode node = FakeNode.withKey("read,config", Map.of("reload-bots", OK))) {
			Tools tools = Ask.allowing(node, "config");
			row(tools, "reload-bots", Map.of("edge", "e"));
			row(tools, "reload-bots", Map.of("edge", "e"));
			assertEquals(2, node.everyRequest().stream().filter(each -> "get-key-info".equals(each.get("action"))).count());
		}
	}

	@Test
	public void silenceAfterAChangeIsNotSaidToBeNothingDone() throws IOException {
		try (FakeNode node = FakeNode.withKey("all", Map.of("invalidate", FakeNode.SILENCE, "purge", "<html>504</html>"))) {
			for (Map.Entry<String, Map<String, Object>> call : Map.<String, Map<String, Object>>of(
					"invalidate", Map.of("edge", "e", "filter", "/a"), "purge", Map.of("edge", "e")).entrySet()) {
				JsonNode row = row(node, call.getKey(), call.getValue(), "cache");
				assertEquals("unreachable", row.get("outcome").asText());
				assertTrue(row.toString(), row.get("detail").asText().contains("whether the node made it is not known"));
			}
			assertEquals("sent once each", 2, node.requests().size());
		}
		JsonNode dead = Ask.call(Ask.tools(new Settings(List.of(Ask.dead("down")), Set.of("cache"), false)), "purge",
				Map.of("edge", "down")).at("/edges/0");
		assertFalse("nothing was sent", dead.get("detail").asText().contains("not known"));
	}

	@Test
	public void aReloadThatSilencedOneNodeIsNotMadeOnTheNext() throws IOException {
		Map<String, String> answers = Map.of("reload-bots", OK, "invalidate", OK);
		try (FakeNode silent = FakeNode.withKey("all", Map.of("reload-bots", FakeNode.SILENCE, "invalidate", FakeNode.SILENCE));
				FakeNode fine = FakeNode.withKey("all", answers)) {
			Tools tools = Ask.tools(new Settings(List.of(Ask.dead("down"), Ask.edge("silent", silent), Ask.edge("fine", fine)),
					Set.of("config", "invalidate"), false));
			JsonNode reload = Ask.call(tools, "reload-bots", Map.of("edge", "all"));
			assertEquals(List.of("unreachable", "unreachable", "not-allowed"), reload.get("edges").findValuesAsText("outcome"));
			assertTrue(reload.at("/edges/2/detail").asText().startsWith("silent did not answer"));
			assertFalse(reload.get("complete").asBoolean());
			assertEquals(List.of(), fine.requests());

			JsonNode invalidated = Ask.call(tools, "invalidate", Map.of("edge", "all", "filter", "/a"));
			assertEquals(List.of("unreachable", "unreachable", "ok"), invalidated.get("edges").findValuesAsText("outcome"));
		}
	}

	@Test
	public void aRefusedReloadSaysWhatIsWrong() throws IOException {
		try (FakeNode node = FakeNode.withKey("read,config", Map.of("reload-plugin-config",
				"{\"responseStatus\":\"ERROR\",\"errorDescription\":\"no\",\"state\":\"started\",\"errors\":[\"line 3\"]}"))) {
			JsonNode row = row(node, "reload-plugin-config", Map.of("edge", "e", "plugin", "alerts"), "config");
			assertEquals("refused", row.get("outcome").asText());
			assertEquals("line 3", row.at("/answer/errors/0").asText());
			assertEquals(List.of(Map.of("action", "reload-plugin-config", "plugin", "alerts")), node.requests());
		}
	}

	/** Its requests stay with the engine that was stopped; a node says which release it is as of the one that does not. */
	@Test
	public void theEngineOfAnOlderNodeIsNotRebuilt() throws IOException {
		try (FakeNode old = new FakeNode(Map.of("get-node-stats", OK, "reload", OK, "reload-bots", OK))) {
			assertEquals("not-allowed", row(old, "reload", Map.of("edge", "e"), "config").get("outcome").asText());
			assertEquals("ok", row(old, "reload-bots", Map.of("edge", "e"), "config").get("outcome").asText());
		}
		try (FakeNode node = FakeNode.withKey("read,config", Map.of("reload", OK))) {
			assertEquals("ok", row(node, "reload", Map.of("edge", "e"), "config").get("outcome").asText());
		}
	}

	@Test
	public void whatTouchesACacheTakesOneEdge() throws IOException {
		try (FakeNode node = FakeNode.withKey("all", Map.of("dump-keys", OK))) {
			for (String tool : List.of("purge", "dump-keys", "backup-index"))
				assertThrows(IllegalArgumentException.class, () -> row(node, tool, Map.of("edge", "all"), "cache"));
			row(node, "dump-keys", Map.of("edge", "e", "prefix", "/a"), "cache");
			assertEquals(List.of(Map.of("action", "dump-keys", "prefix", "/a")), node.requests());
		}
	}

	@Test
	public void aPluginsChangeIsSentOnceItsSwitchIsOn() throws IOException {
		String own = stats(BuildInfo.current().getVersion());
		assertEquals("ok", pluginAction("read,plugins", own));
		assertEquals("ok", pluginAction("all", own));
		assertEquals("ok", pluginAction("all", stats("2.16.9")));
		assertEquals("ok", pluginAction("read,plugins", stats("99.0.0")));
		assertEquals("ok", pluginAction("read", own));   // the node refuses what would change something
		assertEquals("not-allowed", pluginAction("config", own));
		assertEquals("its name may be an action of a newer node's own", "not-allowed", pluginAction("all", stats("99.0.0")));
	}

	@Test
	public void aReleaseIsComparedAsNumbers() {
		assertTrue(PluginActions.isNewer("99.0.0-RC"));
		assertTrue(PluginActions.isNewer("2.100.0"));
		assertTrue("not a release", PluginActions.isNewer("next"));
		assertFalse(PluginActions.isNewer("2.9.1"));
		assertFalse(PluginActions.isNewer(BuildInfo.current().getVersion()));
		assertFalse(PluginActions.isNewer(EdgeFacts.RELEASE_UNKNOWN));
	}

	@Test
	public void theListOfEdgesShowsBothGates() throws IOException {
		mayChange("read,config", "[\"config\"]", "node");
		mayChange("read", "[]", "node");
		mayChange("read,cache", "[\"invalidate\"]", "server");
		mayChange("all", "[\"invalidate\",\"config\"]", "server");
	}

	private static void mayChange(String scopes, String expected, String enforcedBy) throws IOException {
		try (FakeNode node = FakeNode.withKey(scopes, Map.of())) {
			JsonNode result = Ask.call(Ask.allowing(node, "config", "invalidate"), "list-edges", Map.of());
			assertEquals("changes allowed", result.get("mode").asText());
			assertEquals(scopes, expected, result.at("/edges/0/mayChange").toString());
			assertEquals(scopes, enforcedBy, result.at("/edges/0/enforcedBy").asText());
		}
	}

	private static String pluginAction(String scopes, String stats) throws IOException {
		Map<String, String> answers = new HashMap<>(Map.of("shield-ban", OK));
		answers.put("get-node-stats", stats);
		try (FakeNode node = FakeNode.withKey(scopes, answers)) {
			String outcome = row(node, "plugin-action", Map.of("edge", "e", "action", "shield-ban"), "plugins")
					.get("outcome").asText();
			assertEquals("ok".equals(outcome) ? 1 : 0, node.requests().size());
			return outcome;
		}
	}

	private static String stats(String version) {
		return "{\"responseStatus\":\"OK\",\"version\":\"" + version + "\"}";
	}

	private static JsonNode row(FakeNode node, String tool, Map<String, Object> arguments, String... switches) {
		return row(Ask.allowing(node, switches), tool, arguments);
	}

	private static JsonNode row(Tools tools, String tool, Map<String, Object> arguments) {
		return Ask.call(tools, tool, arguments).at("/edges/0");
	}
}
