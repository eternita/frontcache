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
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.frontcache.core.WebResponse;
import org.frontcache.io.GetFromCacheActionResponse;
import org.frontedge.mcp.FakeNode;
import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

public class CachedEntriesTest {

	private static final String BODY = "<p>\u017elu\u0165ou\u010dk\u00fd s3cret</p>";

	@Test
	public void withoutTheSwitchThereIsEverythingButTheBody() throws IOException {
		try (FakeNode node = FakeNode.withKey("read", Map.of("get-from-cache", stored(BODY, "text/html")))) {
			JsonNode answer = Ask.row(node, "get-from-cache", Map.of("edge", "e", "key", "/a?sid=s3cret")).get("answer");
			assertTrue(answer.get("cached").asBoolean());
			assertEquals("/a?sid=…", answer.get("key").asText());
			assertEquals(200, answer.get("statusCode").asInt());
			assertEquals("[\"product-42\"]", answer.get("tags").toString());
			assertEquals("never", answer.at("/expires/bot").asText());
			assertEquals("not cached for this type", answer.at("/expires/guest").asText());
			assertEquals("/b?x=…&y=…", answer.at("/headers/Location/0").asText());
			assertEquals("sid=…", answer.at("/headers/Set-Cookie/0").asText());
			assertEquals(BODY.getBytes(StandardCharsets.UTF_8).length, answer.get("contentLength").asInt());
			assertEquals(64, answer.get("contentSha256").asText().length());
			assertFalse(answer.toString(), answer.toString().contains("s3cret"));
			assertEquals("/a?sid=s3cret", node.requests().get(0).get("key"));
		}
	}

	@Test
	public void withTheSwitchTheBodyIsTextUpToALimit() throws IOException {
		assertEquals(BODY, withContent(stored(BODY, "text/html; charset=UTF-8")).get("content").asText());
		JsonNode large = withContent(stored("x".repeat(100_000), "application/json"));
		assertEquals(64 * 1024, large.get("content").asText().length());
		assertTrue(large.get("contentTruncated").asBoolean());
		assertEquals(100_000, large.get("contentLength").asInt());
		assertFalse(withContent(stored("GIF89a", "image/gif")).has("content"));
	}

	@Test
	public void whatIsNotCachedIsSaidSo() throws IOException {
		try (FakeNode node = FakeNode.withKey("read", Map.of("get-from-cache",
				new ObjectMapper().writeValueAsString(new GetFromCacheActionResponse("/a", null))))) {
			assertFalse(Ask.row(node, "get-from-cache", Map.of("edge", "e", "key", "/a")).at("/answer/cached").asBoolean(true));
		}
	}

	/** An agent has only the masked key to ask with. */
	@Test
	public void aKeyIsAskedForAsItWasListed() throws IOException {
		try (FakeNode node = FakeNode.withKey("read", Map.of("get-from-cache", stored(BODY, "text/html")))
				.holding(List.of("/a?sid=1", "/b?sid=1", "/b?sid=2"))) {
			ReadTools tools = Ask.tools(Ask.edge("e", node), Ask.edge("other", node));
			assertEquals("not listed yet", "not-allowed", entry(tools, "e", "/a?sid=…").get("outcome").asText());
			Ask.call(tools, "get-cached-keys", Map.of("edge", "e"));
			assertEquals("ok", entry(tools, "e", "/a?sid=…").get("outcome").asText());
			assertEquals("/a?sid=1", node.requests().getLast().get("key"));
			assertTrue(entry(tools, "e", "/b?sid=…").get("detail").asText().startsWith("several"));
			assertEquals("not-allowed", entry(tools, "other", "/a?sid=…").get("outcome").asText());

			Ask.call(tools, "get-cached-keys", Map.of("edge", "e"));
			assertEquals("listed twice is not two keys", "ok", entry(tools, "e", "/a?sid=…").get("outcome").asText());
		}
	}

	@Test
	public void withTheSwitchKeysAreWhole() throws IOException {
		try (FakeNode node = FakeNode.withKey("read", Map.of()).holding(List.of("/a?sid=1"))) {
			assertEquals("/a?sid=1", Ask.call(contentAllowed(node), "get-cached-keys", Map.of("edge", "e"))
					.at("/edges/0/answer/keys/0").asText());
		}
	}

	private static JsonNode entry(ReadTools tools, String edge, String key) {
		return Ask.call(tools, "get-from-cache", Map.of("edge", edge, "key", key)).at("/edges/0");
	}

	private static JsonNode withContent(String stored) throws IOException {
		try (FakeNode node = FakeNode.withKey("read", Map.of("get-from-cache", stored))) {
			return Ask.call(contentAllowed(node), "get-from-cache", Map.of("edge", "e", "key", "/a")).at("/edges/0/answer");
		}
	}

	private static ReadTools contentAllowed(FakeNode node) {
		return Ask.tools(new Settings(List.of(Ask.edge("e", node)), Set.of(Switches.CONTENT), false));
	}

	private static String stored(String body, String contentType) throws IOException {
		WebResponse response = new WebResponse("https://www.example.com/a?sid=s3cret", body.getBytes(StandardCharsets.UTF_8));
		response.setStatusCode(200);
		response.addHeader("Content-Type", contentType);
		response.addHeader("Location", "/b?x=s3cret&y=s3cret");
		response.addHeader("Set-Cookie", "sid=s3cret; Path=/");
		response.addTags(List.of("product-42"));
		response.setExpireTimeMap(Map.of("bot", -1L, "guest", 0L));
		return new ObjectMapper().writeValueAsString(new GetFromCacheActionResponse("/a?sid=s3cret", response));
	}
}
