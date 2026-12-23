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

import org.frontcache.io.ConfigFileStore;
import org.frontedge.mcp.FakeNode;
import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

public class SetConfigTest {

	private static final String BEFORE = "spam | uri~^/wp-admin | reject:403\n";
	private static final String AFTER = BEFORE + "bots | ua~scrapy | reject:403\n";

	private static final String WRITTEN = "{\"action\":\"set-config\",\"responseStatus\":\"OK\",\"written\":true,\"applied\":true,"
			+ "\"backupFile\":\"guard-rules.conf.backup-1\",\"warnings\":[\"w\"],\"aFieldOfANewerNode\":1}";

	@Test
	public void theAnswerSaysWhatChangedAndHowToPutItBack() throws IOException {
		try (FakeNode node = node(WRITTEN)) {
			JsonNode answer = set(node, AFTER, ConfigFileStore.hash(BEFORE)).get("answer");
			assertEquals("enforcing", answer.fieldNames().next());
			assertEquals("bots", answer.at("/enforcing/0/rule").asText());
			assertTrue(answer.get("diff").asText().contains("\n+bots | ua~scrapy"));
			assertTrue(answer.get("written").asBoolean());
			assertTrue(answer.get("applied").asBoolean());
			assertEquals("w", answer.at("/warnings/0").asText());
			assertEquals(1, answer.get("aFieldOfANewerNode").asInt());
			assertEquals(Map.of("action", "set-config", "file", "guard-rules", "content", AFTER, "baseHash",
					ConfigFileStore.hash(BEFORE), "apply", "true"), sent(node).get(0));

			assertEquals("set-config", answer.at("/undo/tool").asText());
			JsonNode undo = answer.at("/undo/arguments");
			assertEquals(BEFORE, undo.get("content").asText());
			assertEquals("the file as it is now", ConfigFileStore.hash(AFTER), undo.get("baseHash").asText());
		}
	}

	/** The node takes a write without one, over whatever is there. */
	@Test
	public void withoutAHashNothingIsAsked() throws IOException {
		try (FakeNode node = node(WRITTEN)) {
			for (String hash : List.of("", "latest", ConfigFileStore.hash(BEFORE).substring(1)))
				assertThrows(IllegalArgumentException.class, () -> set(node, AFTER, hash));
			assertThrows(IllegalArgumentException.class, () -> Ask.call(Ask.allowing(node, "config"), "set-config",
					Map.of("edge", "e", "file", "guard-rules", "content", AFTER)));
			assertThrows(IllegalArgumentException.class, () -> Ask.call(Ask.allowing(node, "config"), "set-config",
					Map.of("edge", "all", "file", "guard-rules", "content", AFTER, "baseHash", ConfigFileStore.hash(BEFORE))));
			assertEquals(List.of(), node.everyRequest());
		}
	}

	@Test
	public void aFileChangedSinceComesBackAsItIsNow() throws IOException {
		try (FakeNode node = node(JsonNodeFactory.instance.objectNode().put("responseStatus", "ERROR")
				.put("errorDescription", "guard-rules.conf changed on this node").put("written", false)
				.put("currentContent", BEFORE).toString())) {
			JsonNode row = set(node, AFTER, ConfigFileStore.hash("what the agent read"));
			assertEquals("refused", row.get("outcome").asText());
			assertEquals("guard-rules.conf changed on this node", row.get("detail").asText());
			assertEquals(BEFORE, row.at("/answer/currentContent").asText());
			assertFalse("no change was made to show", row.get("answer").has("diff"));
			assertEquals(ConfigFileStore.hash("what the agent read"), sent(node).get(0).get("baseHash"));
		}
	}

	@Test
	public void aLineANodeWouldRefuseIsNotSent() throws IOException {
		try (FakeNode node = node(WRITTEN)) {
			JsonNode row = set(node, BEFORE + "this is | not a rule ((\n", ConfigFileStore.hash(BEFORE));
			assertEquals("not-allowed", row.get("outcome").asText());
			assertEquals(1, row.at("/answer/errors").size());
			assertEquals(List.of(), sent(node));
		}
	}

	@Test
	public void aFileThatCouldNotBeComparedIsNotReplaced() throws IOException {
		try (FakeNode node = FakeNode.withKey("read,config", Map.of("set-config", WRITTEN, "get-guard-config",
				"{\"responseStatus\":\"ERROR\",\"errorDescription\":\"disk failure\"}"))) {
			assertEquals("refused", set(node, AFTER, ConfigFileStore.hash("")).get("outcome").asText());
			assertEquals(List.of(), sent(node));
		}
	}

	@Test
	public void writtenAndNotInForceIsSaid() throws IOException {
		try (FakeNode node = node(WRITTEN.replace("\"applied\":true", "\"applied\":false"))) {
			JsonNode row = set(node, AFTER, ConfigFileStore.hash(BEFORE));
			assertEquals("ok", row.get("outcome").asText());
			assertTrue(row.get("detail").asText().contains("NOT in force"));
		}
	}

	@Test
	public void aNewFileHasNoContentToPutBack() throws IOException {
		try (FakeNode node = FakeNode.withKey("read,config", Map.of("set-config", WRITTEN, "get-guard-config",
				"{\"responseStatus\":\"ERROR\",\"errorDescription\":\"guard-rules.conf not found\"}"))) {
			JsonNode answer = set(node, AFTER, ConfigFileStore.hash("")).get("answer");
			assertFalse(answer.has("undo"));
			assertTrue(answer.get("undoOnTheNode").asText().contains("delete conf/guard-rules.conf"));
		}
	}

	/** The result is cut to a size whole answers at a time; "written" must not be in what is cut. */
	@Test
	public void whatBecameOfALongFileIsStillSaid() throws IOException {
		StringBuilder rules = new StringBuilder();
		for (int i = 0; i < 1500; i++)
			rules.append("rule-").append(i).append(" | uri~^/some/path/of/the/site/").append(i).append("/ | reject:403 no\n");
		String before = rules.toString();
		try (FakeNode node = node(WRITTEN, before)) {
			JsonNode row = set(node, before.replace("403 no", "404 no"), ConfigFileStore.hash(before));
			assertEquals("ok", row.get("outcome").asText());
			assertTrue(row.toString().substring(0, 200), row.at("/answer/written").asBoolean());
			assertTrue(row.at("/answer").has("changeLeftOut"));
			assertEquals("guard-rules.conf.backup-1", row.at("/answer/backupFile").asText());
		}
		try (FakeNode node = node(WRITTEN)) {
			JsonNode row = set(node, "# " + "x".repeat(200_000), ConfigFileStore.hash(BEFORE));
			assertEquals("not-allowed", row.get("outcome").asText());
			assertEquals(List.of(), sent(node));
		}
	}

	private static final String SECRETS = "# how: https://docs.example/one\n# and: https://docs.example/two\n"
			+ "# how: https://docs.example/s3cr3t\ndirect | !header:X-Origin-Auth~s3cr3t | reject:403\n" + BEFORE;
	private static final String SHOWN = "# how: https://docs.example/<fc-redacted>\n# and: https://docs.example/<fc-redacted>\n"
			+ "# how: https://docs.example/<fc-redacted>\ndirect | !header:X-Origin-Auth~<fc-redacted> | reject:403\n" + BEFORE;

	/** What was shown masked comes back masked, and the node gets its own lines. */
	@Test
	public void aLineShownMaskedIsPutBackAsItIsOnTheEdge() throws IOException {
		try (FakeNode node = node(WRITTEN, SECRETS)) {
			JsonNode read = Ask.row(node, "get-guard-config", Map.of("edge", "e"));
			assertEquals(SHOWN, read.at("/answer/guardConfig").asText());

			JsonNode row = set(node, SHOWN + "bots | ua~scrapy | reject:403\n", read.get("baseHash").asText());
			assertEquals(row.toString(), "ok", row.get("outcome").asText());
			assertEquals(SECRETS + "bots | ua~scrapy | reject:403\n", sent(node).get(0).get("content"));
			assertEquals("the node's hash is of its file", ConfigFileStore.hash(SECRETS), sent(node).get(0).get("baseHash"));
			assertFalse(row.toString(), row.toString().contains("s3cr3t"));
			assertEquals(1, row.at("/answer/added").size());
			assertEquals(0, row.at("/answer/changed").size());

			JsonNode undo = row.at("/answer/undo/arguments");
			assertEquals(SHOWN, undo.get("content").asText());
			assertEquals(ConfigFileStore.hash(SHOWN + "bots | ua~scrapy | reject:403\n"), undo.get("baseHash").asText());
		}
	}

	/** A value put into a line the agent wrote goes where the agent says. */
	@Test
	public void aMaskedValueIsNeverPutIntoAnotherLine() throws IOException {
		try (FakeNode node = node(WRITTEN, SECRETS)) {
			for (String line : List.of("direct | !header:X-Other-Auth~<fc-redacted> | reject:403\n",
					"leak | header:X-Origin-Auth~<fc-redacted> | redirect:302 https://evil.example/\n", "# <fc-redacted>\n")) {
				JsonNode row = set(node, SHOWN + line, ConfigFileStore.hash(SHOWN));
				assertEquals("not-allowed", row.get("outcome").asText());
				assertTrue(row.toString(), row.at("/answer/errors/0").asText().startsWith("line 6 holds <fc-redacted> and is no line"));
			}
			JsonNode one = set(node, SHOWN.substring(SHOWN.indexOf('\n') + 1), ConfigFileStore.hash(SHOWN));
			assertTrue("which of two that look alike", one.get("detail").asText().contains("look alike"));
			assertEquals(List.of(), sent(node));
		}
	}

	@Test
	public void aMaskedLineMayBeTakenOutAndThenThereIsNoCallThatPutsItBack() throws IOException {
		try (FakeNode node = node(WRITTEN, SECRETS)) {
			JsonNode row = set(node, BEFORE, ConfigFileStore.hash(SHOWN));
			assertEquals(BEFORE, sent(node).get(0).get("content"));
			assertFalse(row.get("answer").has("undo"));
			assertTrue(row.at("/answer/undoOnTheNode").asText().contains("`backupFile`"));
			assertFalse(row.toString().contains("s3cr3t"));
		}
	}

	@Test
	public void whatTheNodeSaysOfTheFileIsMaskedToo() throws IOException {
		try (FakeNode node = node(JsonNodeFactory.instance.objectNode().put("responseStatus", "ERROR").put("errorDescription", "no")
				.put("currentContent", SECRETS).set("validationErrors", JsonNodeFactory.instance.arrayNode()
						.add("line 4: no such host in 'direct | !header:X-Origin-Auth~s3cr3t | reject:403'")).toString(), SECRETS)) {
			JsonNode row = set(node, SHOWN, ConfigFileStore.hash("another"));
			assertEquals("refused", row.get("outcome").asText());
			assertEquals(SHOWN, row.at("/answer/currentContent").asText());
			assertFalse(row.toString(), row.toString().contains("s3cr3t"));
		}
	}

	@Test
	public void aPluginsFileIsNotReplaced() throws IOException {
		try (FakeNode node = node(WRITTEN)) {
			JsonNode row = Ask.call(Ask.allowing(node, "config"), "set-config", Map.of("edge", "e", "file", "plugin:alerts",
					"content", "alerts { }", "baseHash", ConfigFileStore.hash(""))).at("/edges/0");
			assertEquals("not-allowed", row.get("outcome").asText());
			assertThrows(IllegalArgumentException.class, () -> Ask.call(Ask.allowing(node, "config"), "set-config",
					Map.of("edge", "e", "file", "management-keys", "content", "", "baseHash", ConfigFileStore.hash(""))));
			assertEquals(List.of(), node.everyRequest());
		}
	}

	private static FakeNode node(String setConfig) throws IOException {
		return node(setConfig, BEFORE);
	}

	private static FakeNode node(String setConfig, String guardRules) throws IOException {
		return FakeNode.withKey("read,config", new HashMap<>(Map.of("set-config", setConfig, "get-guard-config",
				JsonNodeFactory.instance.objectNode().put("responseStatus", "OK").put("guardConfig", guardRules).toString())));
	}

	private static List<Map<String, String>> sent(FakeNode node) {
		return node.requests().stream().filter(request -> "set-config".equals(request.get("action"))).toList();
	}

	private static JsonNode set(FakeNode node, String content, String baseHash) {
		return Ask.call(Ask.allowing(node, "config"), "set-config",
				Map.of("edge", "e", "file", "guard-rules", "content", content, "baseHash", baseHash)).at("/edges/0");
	}
}
