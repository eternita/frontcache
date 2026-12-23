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
package org.frontcache.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.frontcache.io.GetPluginConfigActionResponse;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** A node that predates the masked view ignores the parameter and answers the file: that answer is not passed on. */
public class RedactedPluginConfigTest {

	private final java.util.List<String> answers = new java.util.ArrayList<>();
	private StubNode node;

	@Before
	public void startStub() throws java.io.IOException {
		node = new StubNode();
		node.start();
	}

	@After
	public void stopStub() {
		node.stop();
	}

	private GetPluginConfigActionResponse ask(String answer) {
		answers.add(answer);
		node.answerWith(answers.toArray(String[]::new));   // one per request, in order
		return new FrontCacheClient(node.url(), "test-api-key").getPluginConfigRedacted("alerts");
	}

	@Test
	public void theViewIsPassedOn() {
		GetPluginConfigActionResponse response = ask("{\"action\":\"get-plugin-config\",\"responseStatus\":\"OK\",\"file\":\"alerts.conf\","
				+ "\"pluginConfig\":\"x\",\"redacted\":true,\"masked\":[\"a.b\"],\"commentsMasked\":2,\"secrets\":\"declared\"}");
		assertEquals("x", response.getPluginConfig());
		assertEquals("a.b", response.getMasked().get(0));
		assertEquals(Integer.valueOf(2), response.getCommentsMasked());
	}

	@Test
	public void anOlderNodesFileIsNot() {
		for (String field : new String[] { "", ",\"redacted\":false" })
		{
			GetPluginConfigActionResponse response = ask("{\"action\":\"get-plugin-config\",\"responseStatus\":\"OK\","
					+ "\"file\":\"alerts.conf\",\"pluginConfig\":\"s3cr3t\"" + field + "}");
			assertEquals("ERROR", response.getResponseStatus());
			assertNull(response.getPluginConfig());
			assertEquals("the plugin is there", "alerts.conf", response.getFile());
			assertTrue(response.getErrorDescription().contains("predates 2.17.0"));
		}
	}

	@Test
	public void aRefusalIsTheNodes() {
		assertEquals("no plugin", ask("{\"action\":\"get-plugin-config\",\"responseStatus\":\"ERROR\",\"errorDescription\":\"no plugin\"}")
				.getErrorDescription());
		assertEquals("this node predates plugin configs", ask("{\"action\":\"ping\",\"responseStatus\":\"OK\"}")
				.getErrorDescription());
	}
}
