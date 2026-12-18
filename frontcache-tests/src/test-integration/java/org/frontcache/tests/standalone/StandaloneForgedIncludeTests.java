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
import static org.junit.Assert.assertNotEquals;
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
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.frontcache.tests.TestConfig;
import org.frontcache.tests.base.EdgeTokens;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * A client sending {@code x-frontcache-request-id} is a client (2.17.0, {@code IncludeMarker}). Until then the header
 * made its request an include, and the standalone node's own rules showed what that skipped: a score pair served, a held
 * answer and the slow lane at once, a rate limit never reached, a trap never sprung - each pinned here as now refused,
 * held or caught. The suite is itself a chain (standalone -> filter, both with the edge token), so every include test
 * passing beside this one is the proof a node's own include still is one.
 */
public class StandaloneForgedIncludeTests {

	private static final String STANDALONE = TestConfig.FRONTCACHE_STANDALONE_TEST_BASE_URI_LOCALHOST;
	private static final String REQUEST_ID = "x-frontcache-request-id";

	private CloseableHttpClient client;

	@Before
	public void setUp() {
		// no retries: the default strategy retries a 429 after its Retry-After, into the next window, and the client
		// never sees the refusal
		client = HttpClients.custom().disableAutomaticRetries().build();
	}

	@After
	public void tearDown() throws Exception {
		client.close();
	}

	private ClassicHttpResponse forged(String path, String id, String... headers) throws Exception {
		HttpGet get = new HttpGet(STANDALONE + path);
		get.addHeader(REQUEST_ID, id);
		for (String header : headers)
			get.addHeader(header, "1");
		return client.executeOpen(null, get, null);
	}

	@Test
	public void aForgedIdIsReplacedAndTheRequestLoggedAsTheClientsOwn() throws Exception {
		String forgedId = "forged-" + UUID.randomUUID();
		String marker = UUID.randomUUID().toString();
		try (ClassicHttpResponse response = forged("common/score/a.jsp?m=" + marker, forgedId)) {
			EntityUtils.consume(response.getEntity());
			String id = response.getFirstHeader(REQUEST_ID).getValue();
			assertNotEquals("the client's id is never adopted", forgedId, id);
		}
		String line = awaitLogLine("frontcache-requests.log", marker);
		assertTrue(line, line.contains(" toplevel "));
		assertTrue(line, !line.contains(forgedId));
	}

	@Test
	public void aScorePairRefusesAForgedInclude() throws Exception {
		try (ClassicHttpResponse response = forged("common/score/a.jsp?m=" + UUID.randomUUID(), "forged-1",
				"X-E2e-Signal-A", "X-E2e-Signal-B")) {
			assertEquals(403, response.getCode());
		}
	}

	@Test
	public void theSlowLaneAndAHeldAnswerHoldAForgedInclude() throws Exception {
		long start = System.currentTimeMillis();
		try (ClassicHttpResponse response = forged("common/slow/a.jsp?m=" + UUID.randomUUID(), "forged-2")) {
			EntityUtils.consume(response.getEntity());
		}
		assertTrue("slow-e2e holds 1s", System.currentTimeMillis() - start >= 900);

		start = System.currentTimeMillis();
		try (ClassicHttpResponse response = forged("common/delay/" + UUID.randomUUID() + ".jsp", "forged-3")) {
			assertEquals(403, response.getCode());
		}
		assertTrue("delay-e2e holds its answer 1s", System.currentTimeMillis() - start >= 900);
	}

	@Test
	public void aRateLimitCountsForgedIncludes() throws Exception {
		Thread.sleep(2200); // past ratelimit-e2e's 2s window, whatever the grid
		int refused = 0;
		for (int i = 0; i < 6; i++)
			try (ClassicHttpResponse response = forged("common/rate-limit/a.jsp", "forged-4")) {
				EntityUtils.consume(response.getEntity());
				if (429 == response.getCode())
					refused++;
			}
		assertTrue("rate:3/2s refused none of six", 0 < refused);
		Thread.sleep(2200); // leave the window as found
	}

	@Test
	public void aTrapCatchesAForgedInclude() throws Exception {
		String marker = UUID.randomUUID().toString();
		try (ClassicHttpResponse response = forged("common/honeypot/" + marker + ".jsp", "forged-5")) {
			assertEquals(404, response.getCode());
			assertEquals("the guard's answer, not the origin's page", "Not Found",
					EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8));
		}
		assertTrue(awaitLogLine("frontcache-failed-requests.log", marker).contains("\"honeypot-e2e#"));
	}

	/** The chain's edge token is proof: with it the marker is believed, as a node's include fetch is. */
	@Test
	public void withTheEdgeTokenTheMarkerIsBelieved() throws Exception {
		String id = "chain-" + UUID.randomUUID();
		HttpGet get = new HttpGet(STANDALONE + "common/score/a.jsp?m=" + UUID.randomUUID());
		get.addHeader(REQUEST_ID, id);
		get.addHeader("x-frontcache-edge-token", EdgeTokens.TEST_EDGE_TOKEN);
		get.addHeader("X-E2e-Signal-A", "1");
		get.addHeader("X-E2e-Signal-B", "1");
		try (ClassicHttpResponse response = client.executeOpen(null, get, null)) {
			EntityUtils.consume(response.getEntity());
			assertNotEquals("an include is scored by nobody", 403, response.getCode());
			assertEquals(id, response.getFirstHeader(REQUEST_ID).getValue());
		}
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
