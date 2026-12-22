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

import org.frontcache.io.AccessDeniedActionResponse;
import org.frontcache.io.ScopeDeniedActionResponse;
import org.frontedge.mcp.FakeNode;
import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Each outcome, from the answer that produces it. */
public class EdgeCallTest {

	private static final ObjectMapper JSON = new ObjectMapper();

	private static final String RULES = "{\"action\":null,\"responseStatus\":\"OK\",\"guardRules\":[]}";

	@Test
	public void anEmptyListIsAnAnswer() {
		EdgeCall call = judge(RULES);
		assertEquals(Outcome.OK, call.outcome());
		assertEquals(0, call.answer().get("guardRules").size());
	}

	@Test
	public void aPingForAnotherActionIsNoAnswer() {
		assertEquals(Outcome.UNSUPPORTED, judge(FakeNode.PING).outcome());
		assertNull(judge(FakeNode.PING).answer());
	}

	@Test
	public void aRefusedKeyAndAKeyWithoutTheScopeAreTwoThings() throws IOException {
		assertEquals(Outcome.DENIED, judge(JSON.writeValueAsString(new AccessDeniedActionResponse())).outcome());

		EdgeCall lacking = judge(JSON.writeValueAsString(new ScopeDeniedActionResponse("get-guard-rules", "cms", "read")));
		assertEquals(Outcome.SCOPE_DENIED, lacking.outcome());
		assertEquals("key cms is valid and lacks the scope read", lacking.detail());
	}

	@Test
	public void aRefusalIsInTheNodesWords() {
		EdgeCall call = judge("{\"responseStatus\":\"ERROR\",\"errorDescription\":\"guard-rules.conf not found\"}");
		assertEquals(Outcome.REFUSED, call.outcome());
		assertEquals("guard-rules.conf not found", call.detail());
	}

	/** {@code {}} parses into an OK answer through most of the client's response types. */
	@Test
	public void whatIsNotANodesAnswerIsUnreachable() {
		for (String body : List.of("{}", "[]", "\"OK\"", "null", "<html>502 Bad Gateway</html>", "", "{\"status\":\"up\"}"))
			assertEquals(body, Outcome.UNREACHABLE, judge(body).outcome());
	}

	@Test
	public void silenceNamesNoUrl() {
		EdgeCall call = EdgeCall.send(Ask.dead("down"), Map.of("action", "ping"));
		assertEquals(Outcome.UNREACHABLE, call.outcome());
		assertFalse(call.detail(), call.detail().contains("127.0.0.1"));
	}

	@Test
	public void aFanOutKeepsEachEdgesAnswerAndSaysItIsIncomplete() throws IOException {
		try (FakeNode up = FakeNode.withKey("read", Map.of("get-guard-rules", RULES));
				FakeNode old = new FakeNode(Map.of("get-node-stats", FakeNode.STATS))) {
			ReadTools tools = Ask.tools(Ask.edge("up", up), Ask.dead("down"), Ask.edge("old", old));
			JsonNode result = Ask.call(tools, "get-guard-rules", Map.of("edge", "all"));
			assertFalse(result.get("complete").asBoolean());
			assertEquals(List.of("up", "down", "old"), result.get("edges").findValuesAsText("edge"));
			assertEquals(List.of("ok", "unreachable", "unsupported"), result.get("edges").findValuesAsText("outcome"));
			assertTrue(Ask.call(tools, "get-guard-rules", Map.of("edge", "up")).get("complete").asBoolean());
		}
	}

	@Test
	public void aNewerNodesFieldArrives() throws IOException {
		try (FakeNode node = FakeNode.withKey("read", Map.of())) {
			assertEquals(1, Ask.row(node, "get-node-stats", Map.of("edge", "e")).at("/answer/aFieldOfANewerNode").asInt());
		}
	}

	private static EdgeCall judge(String body) {
		return EdgeCall.judge("get-guard-rules", 200, body);
	}
}
