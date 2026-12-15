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

import static org.frontcache.tests.standalone.SlowLaneE2e.AT_ONCE_MILLIS;
import static org.frontcache.tests.standalone.SlowLaneE2e.HOLD_MILLIS;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.frontcache.tests.TestConfig;
import org.frontcache.tests.base.ApiKeys;
import org.frontcache.tests.base.TestsBase;
import org.frontcache.tests.standalone.SlowLaneE2e.Answer;
import org.frontcache.tests.standalone.SlowLaneE2e.Line;
import org.junit.Test;

/**
 * The slow lane - {@code delay:1s} alone - on the standalone node (2.15.0, phase D2 of the guard slow-down): the request
 * is held without a thread, then dispatched again (ASYNC) through FrontCacheServlet and served as usual.
 *
 * The unit tests hold requests on a hand-driven timer and a mocked container; this shows what they cannot - that Jetty
 * re-enters the servlet, that the page then comes from the origin or the cache, that the request has one request-log
 * line naming the rule with the hold in its runtime, that the guard ran once (its hits, and a rate rule that would
 * refuse a request counted twice), that an include is never held, that a dry run holds nothing, and that past the
 * per-client bound ({@code max-held-per-client=2} on this node) a request is served at once - never refused.
 *
 * The rules are scoped to /common/slow/ and /common/slow-dry/ in FRONTCACHE_HOME_STANDALONE/conf/guard-rules.conf.
 */
public class StandaloneGuardSlowLaneTests extends TestsBase {

	private static final String BASE = TestConfig.FRONTCACHE_STANDALONE_TEST_BASE_URI_LOCALHOST;
	private static final String HOME = "FRONTCACHE_HOME_STANDALONE";

	@Test
	public void aSlowedPageIsServedFromTheOriginAfterTheHold() throws Exception
	{
		String marker = UUID.randomUUID().toString();
		Answer answer = SlowLaneE2e.get(BASE + "common/slow/a.jsp?m=" + marker);

		assertEquals(200, answer.status);
		assertTrue("the page, got: " + answer.body, answer.body.contains("slow-e2e"));
		assertTrue("served after " + answer.elapsedMillis + " ms - the rule holds " + HOLD_MILLIS,
				HOLD_MILLIS - 50 <= answer.elapsedMillis);

		List<Line> lines = SlowLaneE2e.toplevelLines(HOME, marker, 1);
		assertEquals("one request, one line: " + lines, 1, lines.size());
		Line line = lines.get(0);
		assertTrue(line.text, line.text.endsWith(" \"slow-e2e:delayed\" \"-\""));
		assertTrue("the runtime is what the client waited: " + line, HOLD_MILLIS - 50 <= line.runtimeMillis);
	}

	@Test
	public void aSlowedPageIsServedFromTheCacheAfterTheHold() throws Exception
	{
		String marker = UUID.randomUUID().toString();
		Answer first = SlowLaneE2e.get(BASE + "common/slow/cached.jsp?m=" + marker);
		Answer second = SlowLaneE2e.get(BASE + "common/slow/cached.jsp?m=" + marker);

		for (Answer answer : new Answer[] { first, second })
		{
			assertEquals(200, answer.status);
			assertTrue("the page, got: " + answer.body, answer.body.contains("slow-cached"));
			assertTrue("served after " + answer.elapsedMillis + " ms", HOLD_MILLIS - 50 <= answer.elapsedMillis);
		}

		List<Line> lines = SlowLaneE2e.toplevelLines(HOME, marker, 2);
		assertEquals("two requests, two lines: " + lines, 2, lines.size());
		assertEquals("the first from the origin: " + lines, "dynamic", lines.get(0).isCached);
		assertEquals("the second from the cache: " + lines, "from-cache", lines.get(1).isCached);
		for (Line line : lines)
		{
			assertTrue(line.text, line.text.endsWith(" \"slow-e2e:delayed\" \"-\""));
			assertTrue(line.text, HOLD_MILLIS - 50 <= line.runtimeMillis);
		}
	}

	@Test
	public void theGuardRunsOncePerHeldRequest() throws Exception
	{
		// slow-rate-e2e (rate:2/1m) follows slow-e2e: were the guard run again when a held request is served, each
		// request would count twice and the second would be refused
		long before = hits("slow-e2e");

		Answer first = SlowLaneE2e.get(BASE + "common/slow/rate/a.jsp");
		Answer second = SlowLaneE2e.get(BASE + "common/slow/rate/a.jsp");

		assertEquals("first: " + first, 200, first.status);
		assertEquals("second, counted once each: " + second, 200, second.status);
		assertTrue(second.body, second.body.contains("slow-rate"));
		assertEquals("one evaluation a request", before + 2, hits("slow-e2e"));
	}

	@Test
	public void anIncludeOfASlowedPathIsNeverHeld() throws Exception
	{
		Answer page = SlowLaneE2e.get(BASE + "common/slow-include/a.jsp");

		assertEquals(200, page.status);
		assertTrue("the page and its include, got: " + page.body,
				page.body.contains("slow-include") && page.body.contains("slow-b"));
		assertTrue("the page took " + page.elapsedMillis + " ms - its include was held", page.elapsedMillis < AT_ONCE_MILLIS);
	}

	@Test
	public void aDryRunSlowLaneHoldsNothing() throws Exception
	{
		String marker = UUID.randomUUID().toString();
		Answer answer = SlowLaneE2e.get(BASE + "common/slow-dry/a.jsp?m=" + marker);

		assertEquals(200, answer.status);
		assertTrue(answer.body, answer.body.contains("slow-dry-e2e"));
		assertTrue("a dry run took " + answer.elapsedMillis + " ms", answer.elapsedMillis < AT_ONCE_MILLIS);

		List<Line> lines = SlowLaneE2e.toplevelLines(HOME, marker, 1);
		assertEquals(lines.toString(), 1, lines.size());
		assertTrue(lines.get(0).text, lines.get(0).text.endsWith(" \"slow-dry-e2e:dry-run\" \"-\""));
	}

	@Test
	public void pastThePerClientBoundASlowedRequestIsServedAtOnce() throws Exception
	{
		// max-held-per-client=2: of three concurrent requests from this address two are held and one is served now
		ExecutorService pool = Executors.newFixedThreadPool(3);
		try {
			List<Future<Answer>> answers = new ArrayList<Future<Answer>>();
			for (int i = 0; i < 3; i++)
				answers.add(pool.submit((Callable<Answer>) () -> SlowLaneE2e.get(BASE + "common/slow/a.jsp")));

			int atOnce = 0;
			int held = 0;
			StringBuilder seen = new StringBuilder();
			for (Future<Answer> future : answers)
			{
				Answer answer = future.get();
				seen.append(answer).append("; ");
				assertEquals("past the bound the page is served, never refused: " + seen, 200, answer.status);
				if (answer.elapsedMillis < AT_ONCE_MILLIS)
					atOnce++;
				else if (HOLD_MILLIS - 50 <= answer.elapsedMillis)
					held++;
			}

			assertEquals("one served at once: " + seen, 1, atOnce);
			assertEquals("two held: " + seen, 2, held);
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	public void theRuleAndItsHoldsAreExported() throws Exception
	{
		SlowLaneE2e.get(BASE + "common/slow/a.jsp");

		String rules = authenticated("frontcache-io?action=get-guard-rules");
		assertTrue("the rule as written:\n" + rules, rules.contains("delay:1s\""));

		String metrics = authenticated("fc-metrics");
		assertTrue("the rule's matches not exported:\n" + metrics, hasSeries(metrics, "frontcache_guard_actions_total{",
				"name=\"slow-e2e\"", "result=\"delayed\""));
		assertTrue("hold time not exported:\n" + metrics,
				hasSeries(metrics, "frontcache_guard_hold_seconds_total{", "name=\"slow-e2e\""));
	}

	// ---- helpers ----------------------------------------------------------------------------------

	private static boolean hasSeries(String body, String prefix, String... labels)
	{
		for (String line : body.split("\n"))
		{
			if (!line.startsWith(prefix))
				continue;
			boolean all = true;
			for (String label : labels)
				all &= line.contains(label);
			if (all)
				return true;
		}
		return false;
	}

	/** A rule's hit count, read from get-guard-rules' JSON. */
	private static long hits(String rule) throws Exception
	{
		String body = authenticated("frontcache-io?action=get-guard-rules");
		int at = body.indexOf("\"name\":\"" + rule + "\"");
		assertTrue("no rule " + rule + " in " + body, -1 < at);
		int end = body.indexOf('}', at);
		int hitsAt = body.indexOf("\"hits\":", at);
		assertTrue("no hits for " + rule + " in " + body, -1 < hitsAt && hitsAt < end);
		int from = hitsAt + "\"hits\":".length();
		int to = from;
		while (to < body.length() && Character.isDigit(body.charAt(to)))
			to++;
		return Long.parseLong(body.substring(from, to));
	}

	private static String authenticated(String path) throws Exception
	{
		HttpGet get = new HttpGet(BASE + path);
		get.addHeader("Authorization", "Bearer " + ApiKeys.TEST_API_KEY_LOCALHOST);

		CloseableHttpClient client = HttpClients.createDefault();
		try {
			ClassicHttpResponse response = client.execute(get);
			try {
				assertEquals(200, response.getCode());
				return EntityUtils.toString(response.getEntity());
			} finally {
				response.close();
			}
		} finally {
			client.close();
		}
	}
}
