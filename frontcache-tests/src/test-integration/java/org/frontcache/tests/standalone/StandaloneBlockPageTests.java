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
package org.frontcache.tests.standalone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.UUID;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.frontcache.tests.TestConfig;
import org.frontcache.tests.base.ApiKeys;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * A block page of the operator's own (2.17.0): the standalone home's {@code page-e2e | uri~^/common/page/ | reject:403
 * @pages/e2e-blocked.html} and {@code page-json-e2e | ... | reject:429 @pages/e2e-slow.json}. What support needs is one
 * id in three places - the page, the response header and the log line - and that is what is pinned here; the rest
 * (escaping, who gets the page, an unreadable page) is {@code GuardPageTest}'s.
 */
public class StandaloneBlockPageTests {

	private static final String STANDALONE = TestConfig.FRONTCACHE_STANDALONE_TEST_BASE_URI_LOCALHOST;
	private static final String REQUEST_ID = "x-frontcache-request-id";

	private CloseableHttpClient client;

	@Before
	public void setUp() {
		client = HttpClients.createDefault();
	}

	@After
	public void tearDown() throws Exception {
		client.close();
	}

	@Test
	public void aBrowserGetsThePageWithTheIdTheHeaderAndTheLogCarry() throws Exception {
		String marker = UUID.randomUUID().toString();
		HttpGet get = new HttpGet(STANDALONE + "common/page/" + marker + ".jsp");
		get.addHeader("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");

		String id;
		try (ClassicHttpResponse response = client.executeOpen(null, get, null)) {
			assertEquals(403, response.getCode());
			id = header(response, REQUEST_ID);
			assertTrue(header(response, "Content-Type"), header(response, "Content-Type").startsWith("text/html"));
			assertEquals("nosniff", header(response, "X-Content-Type-Options"));
			assertTrue(header(response, "Cache-Control").startsWith("no-store"));
			String body = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
			assertTrue(body, body.contains("<code>" + id + "</code>"));
			assertTrue("the node's front-cache.id: " + body, body.contains("&middot; localhost-fc-standalone</p>"));
			assertTrue("${time} is UTC to the second: " + body, body.matches("(?s).*\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\dZ.*"));
		}

		String failed = awaitLogLine("frontcache-failed-requests.log", marker);
		assertTrue("the id support is quoted is the id the log line starts with: " + failed,
				failed.split(" ")[1].equals(id));
		assertTrue(failed, failed.contains("\"page-e2e\" 403"));
		assertTrue(awaitLogLine("frontcache-requests.log", marker).contains(" " + id + " "));
	}

	@Test
	public void codeGetsTheTextBodyAndStillTheId() throws Exception {
		HttpGet get = new HttpGet(STANDALONE + "common/page/" + UUID.randomUUID() + ".jsp");
		get.addHeader("Accept", "*/*");

		try (ClassicHttpResponse response = client.executeOpen(null, get, null)) {
			assertEquals(403, response.getCode());
			assertNotNull(header(response, REQUEST_ID));
			assertTrue(header(response, "Content-Type").startsWith("text/plain"));
			assertEquals("403 Rejected", EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8));
		}
	}

	@Test
	public void aJsonPageIsForEveryTopLevelRequest() throws Exception {
		HttpGet get = new HttpGet(STANDALONE + "common/page-json/" + UUID.randomUUID() + ".jsp");

		try (ClassicHttpResponse response = client.executeOpen(null, get, null)) {
			assertEquals(429, response.getCode());
			String id = header(response, REQUEST_ID);
			assertTrue(header(response, "Content-Type").startsWith("application/json"));
			assertEquals("{\"error\":\"refused\",\"status\":429,\"request_id\":\"" + id + "\"}\n",
					EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8));
		}
	}

	/** Every guard answer names its request id now - a text body's and a held one's too, page or not. */
	@Test
	public void everyGuardAnswerCarriesItsRequestId() throws Exception {
		HttpGet trap = new HttpGet(STANDALONE + "common/honeypot/" + UUID.randomUUID() + ".jsp");
		try (ClassicHttpResponse response = client.executeOpen(null, trap, null)) {
			assertEquals(404, response.getCode());
			assertNotNull(header(response, REQUEST_ID));
			assertEquals("Not Found", EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8));
		}

		HttpGet held = new HttpGet(STANDALONE + "common/delay/" + UUID.randomUUID() + ".jsp");
		try (ClassicHttpResponse response = client.executeOpen(null, held, null)) {
			assertEquals(403, response.getCode());
			assertNotNull(header(response, REQUEST_ID));
		}
	}

	@Test
	public void getGuardRulesNamesThePage() throws Exception {
		HttpGet get = new HttpGet(STANDALONE + "frontcache-io?action=get-guard-rules");
		get.addHeader("Authorization", "Bearer " + ApiKeys.TEST_API_KEY_LOCALHOST);
		try (ClassicHttpResponse response = client.executeOpen(null, get, null)) {
			String body = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
			assertTrue(body, body.contains("\"action\":\"reject:403 @pages/e2e-blocked.html\""));
			assertTrue(body, body.contains("\"action\":\"reject:429 @pages/e2e-slow.json\""));
		}
	}

	private static String header(ClassicHttpResponse response, String name) {
		Header header = response.getFirstHeader(name);
		assertNotNull("no " + name, header);
		return header.getValue();
	}

	/** The logs are written by async appenders: the line arrives shortly after the response. */
	private static String awaitLogLine(String file, String marker) throws Exception {
		String home = System.getProperty("frontcache-tests.home");
		assertNotNull("frontcache-tests.home is not set", home);
		File log = new File(home, "FRONTCACHE_HOME_STANDALONE/logs/" + file);
		long deadline = System.currentTimeMillis() + 10_000;
		while (true)
		{
			if (log.isFile())
				for (String line : Files.readAllLines(log.toPath(), StandardCharsets.UTF_8))
					if (line.contains(marker))
						return line;
			assertTrue("no log line for " + marker + " in " + log, System.currentTimeMillis() < deadline);
			Thread.sleep(100);
		}
	}
}
