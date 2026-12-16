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
import java.util.ArrayList;
import java.util.List;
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
 * A {@code mark} on a Community node (GuardMarkTest has the engine's half): the standalone home's
 * {@code html-pages-e2e | uri~^/common/html-pages/ ; rate:3/2s | mark}. Past the limit the rule matches and answers
 * nothing - every page is served - the request log's guard column names {@code html-pages-e2e:marked}, the rule's hits
 * grow, and the failed-requests log gets no line: a mark is for an observing plugin, not for the operator's triage log.
 */
public class StandaloneGuardMarkTests {

	private static final String PAGE = TestConfig.FRONTCACHE_STANDALONE_TEST_BASE_URI_LOCALHOST
			+ "common/html-pages/a.jsp?m=";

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
	public void aMarkServesThePageNamesTheRuleAndWritesNoFailedRequestsLine() throws Exception {
		long before = hits("html-pages-e2e");

		// rate:3/2s: eight pages inside two slots cross it at least once
		List<String> markers = new ArrayList<>();
		for (int i = 0; i < 8; i++)
		{
			String marker = UUID.randomUUID().toString();
			markers.add(marker);
			try (ClassicHttpResponse response = client.executeOpen(null, new HttpGet(PAGE + marker), null)) {
				assertEquals("a mark answers nothing", 200, response.getCode());
				assertEquals("a page", EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8));
			}
		}

		List<String> marked = new ArrayList<>();
		for (String marker : markers)
		{
			String line = awaitLogLine("frontcache-requests.log", marker);
			if (line.contains("\"html-pages-e2e:marked\""))
				marked.add(marker);
			else
				assertTrue("under the limit, no guard column: " + line, line.endsWith(" \"-\" \"-\""));
		}
		assertTrue("the limit was crossed at least once", !marked.isEmpty());
		assertTrue(hits("html-pages-e2e") >= before + marked.size());

		// the request log has every line, so the failed-requests log, written at the same point, would have its own
		Thread.sleep(500);
		File failed = log("frontcache-failed-requests.log");
		if (failed.isFile())
			for (String line : Files.readAllLines(failed.toPath(), StandardCharsets.UTF_8))
				for (String marker : markers)
					assertTrue("a mark writes no failed-requests line: " + line, !line.contains(marker));
	}

	private static File log(String file) {
		String home = System.getProperty("frontcache-tests.home");
		assertNotNull("frontcache-tests.home is not set", home);
		return new File(home, "FRONTCACHE_HOME_STANDALONE/logs/" + file);
	}

	/** The logs are written by async appenders: the line arrives shortly after the response. */
	private static String awaitLogLine(String file, String marker) throws Exception {
		File log = log(file);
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

	private long hits(String rule) throws Exception {
		HttpGet get = new HttpGet(TestConfig.FRONTCACHE_STANDALONE_TEST_BASE_URI_LOCALHOST
				+ "frontcache-io?action=get-guard-rules");
		get.addHeader("Authorization", "Bearer " + ApiKeys.TEST_API_KEY_LOCALHOST);
		String body;
		try (ClassicHttpResponse response = client.executeOpen(null, get, null)) {
			body = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
		}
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
