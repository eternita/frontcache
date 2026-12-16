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
import static org.junit.Assert.assertFalse;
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
import org.frontcache.tests.base.ApiKeys;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Guard scores (ideas O3) on a running node: the standalone home's {@code score-a-e2e} and {@code score-b-e2e} each add
 * 2 to {@code e2e-suspicion} on {@code /common/score/} when their header is sent, and {@code score-e2e |
 * score:e2e-suspicion>=4 | reject:403} reads it. Weak alone, refused in pairs; the refusal's request-log line names the
 * signals that added, its failed-requests line the total; a served request's line names no signal. And over a window
 * ({@code cost=score:}): {@code score-window-e2e} sums {@code score-w-e2e}'s 3 per request to 10 a minute.
 */
public class StandaloneGuardScoreTests {

	private static final String STANDALONE = TestConfig.FRONTCACHE_STANDALONE_TEST_BASE_URI_LOCALHOST;

	private CloseableHttpClient client;

	@Before
	public void setUp() {
		client = HttpClients.custom().disableAutomaticRetries().build();
	}

	@After
	public void tearDown() throws Exception {
		client.close();
	}

	@Test
	public void oneSignalIsServedAndItsLineNamesNoSignal() throws Exception {
		long hitsA = hits("score-a-e2e");
		String marker = UUID.randomUUID().toString();

		assertEquals(200, get(marker, "X-E2e-Signal-A"));
		assertEquals("a signal counts a hit", hitsA + 1, hits("score-a-e2e"));

		String requestLine = awaitLogLine("frontcache-requests.log", marker);
		assertTrue("no rule read the score and matched, so the guard column is empty: " + requestLine,
				requestLine.endsWith(" \"-\" \"-\""));
	}

	@Test
	public void twoSignalsAreRefusedAndTheLinesSayWhy() throws Exception {
		long before = hits("score-e2e");
		String marker = UUID.randomUUID().toString();

		assertEquals(403, get(marker, "X-E2e-Signal-A", "X-E2e-Signal-B"));
		assertEquals(before + 1, hits("score-e2e"));

		String requestLine = awaitLogLine("frontcache-requests.log", marker);
		assertTrue(requestLine, requestLine.endsWith(" \"score-a-e2e:scored,score-b-e2e:scored,score-e2e:rejected\" \"-\""));

		String failedLine = awaitLogLine("frontcache-failed-requests.log", marker);
		assertTrue(failedLine, failedLine.contains("\"score-e2e#score:e2e-suspicion=4\" 403"));
	}

	@Test
	public void aDryRunSignalCountsItsHitsAndAddsNothing() throws Exception {
		long hits = hits("score-dry-e2e");
		String marker = UUID.randomUUID().toString();

		assertEquals("+4, but a dry run adds nothing", 200, get(marker, "X-E2e-Signal-C"));
		assertEquals(hits + 1, hits("score-dry-e2e"));

		String requestLine = awaitLogLine("frontcache-requests.log", marker);
		assertFalse("a dry-run signal is not a dry-run match: " + requestLine, requestLine.contains("dry-run"));
	}

	@Test
	public void theRulesAreListedAsWritten() throws Exception {
		String rules = guardRules();
		assertTrue(rules, rules.contains("\"action\":\"score e2e-suspicion +2\""));
		assertTrue(rules, rules.contains("\"condition\":\"score:e2e-suspicion>=4\""));
	}

	@Test
	public void aWindowOfScoresRefusesAboveItsLimitAndTheClientsCleanRequestsWithIt() throws Exception {
		long hits = hits("score-window-e2e");
		String marker = null;
		int refusedAt = 0;
		// 3 a request against 10 a minute: the fourth is over - or, when the minute turned mid-run, a later one
		for (int i = 1; i <= 8 && 0 == refusedAt; i++)
		{
			marker = UUID.randomUUID().toString();
			if (429 == windowGet(marker, true))
				refusedAt = i;
		}
		assertTrue("no scored request was refused after 8 - is score-window-e2e loaded on the standalone node?",
				0 < refusedAt);
		assertTrue("refused at " + refusedAt, 4 <= refusedAt);
		assertEquals(hits + 1, hits("score-window-e2e"));

		String requestLine = awaitLogLine("frontcache-requests.log", marker);
		assertTrue(requestLine, requestLine.endsWith(" \"score-w-e2e:scored,score-window-e2e:rejected\" \"-\""));
		String failedLine = awaitLogLine("frontcache-failed-requests.log", marker);
		assertTrue(failedLine, failedLine.contains("\"score-window-e2e#127.0.0.1#score:e2e-window=3\" 429"));

		assertEquals("over its window, the client's request that scored nothing is refused too", 429,
				windowGet(UUID.randomUUID().toString(), false));
	}

	private int windowGet(String marker, boolean signal) throws Exception {
		HttpGet get = new HttpGet(STANDALONE + "common/score-window/a.jsp?m=" + marker);
		if (signal)
			get.addHeader("X-E2e-Signal-W", "1");
		try (ClassicHttpResponse response = client.executeOpen(null, get, null)) {
			EntityUtils.consume(response.getEntity());
			if (429 == response.getCode())
				assertNotNull("a refusal says when to come back", response.getFirstHeader("Retry-After"));
			return response.getCode();
		}
	}

	private int get(String marker, String... signals) throws Exception {
		HttpGet get = new HttpGet(STANDALONE + "common/score/a.jsp?m=" + marker);
		for (String signal : signals)
			get.addHeader(signal, "1");
		try (ClassicHttpResponse response = client.executeOpen(null, get, null)) {
			EntityUtils.consume(response.getEntity());
			return response.getCode();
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

	private String guardRules() throws Exception {
		HttpGet get = new HttpGet(STANDALONE + "frontcache-io?action=get-guard-rules");
		get.addHeader("Authorization", "Bearer " + ApiKeys.TEST_API_KEY_LOCALHOST);
		try (ClassicHttpResponse response = client.executeOpen(null, get, null)) {
			return EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
		}
	}

	private long hits(String rule) throws Exception {
		String body = guardRules();
		int at = body.indexOf("\"name\":\"" + rule + "\"");
		assertTrue("no rule " + rule + " in " + body, -1 < at);
		int hitsAt = body.indexOf("\"hits\":", at);
		assertTrue("no hits for " + rule + " in " + body, -1 < hitsAt && hitsAt < body.indexOf('}', at));
		int from = hitsAt + "\"hits\":".length();
		int to = from;
		while (to < body.length() && Character.isDigit(body.charAt(to)))
			to++;
		return Long.parseLong(body.substring(from, to));
	}
}
