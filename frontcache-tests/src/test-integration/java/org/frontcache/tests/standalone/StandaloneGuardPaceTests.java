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
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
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
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.frontcache.tests.TestConfig;
import org.frontcache.tests.base.ApiKeys;
import org.frontcache.tests.base.TestsBase;
import org.frontcache.tests.standalone.SlowLaneE2e.Line;
import org.junit.Test;

/**
 * {@code pace:} on the standalone node (2.15.0, phase D3 of the guard slow-down): an enforced crawl rate. A request
 * within the rate is served at once, one over it is held for its turn - parked without a thread and dispatched again,
 * as the slow lane is - and one whose turn is past {@code max-wait} gets the rule's {@code else} at once, with
 * Retry-After at its turn.
 *
 * The unit tests run the schedule on a hand-held clock; this shows a sequential client served at exactly the rate by a
 * real node, the request-log line of a paced request, a refusal that takes no turn, and concurrent requests held up to
 * max-wait and refused past it (and past {@code max-held-per-client=2} on this node) - never served beyond the rate.
 *
 * The rules are scoped to /common/pace/, /common/pace-refuse/ and /common/pace-burst/ in
 * FRONTCACHE_HOME_STANDALONE/conf/guard-rules.conf. Every request here comes from this JVM, i.e. one client address.
 */
public class StandaloneGuardPaceTests extends TestsBase {

	private static final String BASE = TestConfig.FRONTCACHE_STANDALONE_TEST_BASE_URI_LOCALHOST;
	private static final String HOME = "FRONTCACHE_HOME_STANDALONE";

	/** pace-e2e and pace-burst-e2e are pace:2/1s */
	private static final long INTERVAL_MILLIS = 500L;

	@Test
	public void sequentialRequestsAreServedAtThePace() throws Exception
	{
		String marker = UUID.randomUUID().toString();
		long start = System.nanoTime();
		List<Answer> answers = new ArrayList<Answer>();
		for (int i = 0; i < 5; i++)
			answers.add(get(BASE + "common/pace/a.jsp?m=" + marker));
		long elapsed = (System.nanoTime() - start) / 1_000_000L;

		for (Answer answer : answers)
		{
			assertEquals("a pace serves the request, late: " + answers, 200, answer.status);
			assertTrue(answer.body, answer.body.contains("pace-e2e"));
		}
		assertTrue("the first on the rate: " + answers, answers.get(0).elapsedMillis < AT_ONCE_MILLIS);
		assertTrue("five requests at 2/1s take about two seconds, took " + elapsed + " ms: " + answers,
				4 * INTERVAL_MILLIS - 100 <= elapsed);

		List<Line> lines = SlowLaneE2e.toplevelLines(HOME, marker, 5);
		assertEquals("one line a request: " + lines, 5, lines.size());
		int paced = 0;
		for (Line line : lines)
			if (line.text.endsWith(" \"pace-e2e:paced\" \"-\""))
			{
				paced++;
				assertTrue("a paced line's runtime is what the client waited: " + line, INTERVAL_MILLIS / 2 <= line.runtimeMillis);
			}
		assertEquals("every one after the first waited its turn: " + lines, 4, paced);
	}

	@Test
	public void pastMaxWaitTheElseAnswersAtOnceWithRetryAfter() throws Exception
	{
		Answer first = get(BASE + "common/pace-refuse/a.jsp");
		assertEquals("on the rate: " + first, 200, first.status);

		Answer refused = get(BASE + "common/pace-refuse/a.jsp");
		assertEquals("the next turn is 10 s away, past max-wait=1s: " + refused, 429, refused.status);
		assertTrue(refused.body, refused.body.contains("Crawl slower"));
		assertTrue("answered at once: " + refused, refused.elapsedMillis < AT_ONCE_MILLIS);
		assertNotNull("Retry-After", refused.retryAfter);
		int retryAfter = Integer.parseInt(refused.retryAfter);
		assertTrue("Retry-After is when its turn would be: " + retryAfter, 8 <= retryAfter && retryAfter <= 10);
		assertTrue("never cached", refused.cacheControl.contains("no-store"));

		// a refused request takes no turn: were it taken, the next turn would be 20 s away
		Answer again = get(BASE + "common/pace-refuse/a.jsp");
		assertEquals(429, again.status);
		assertTrue("the turn did not move: " + again.retryAfter + " after " + retryAfter,
				Integer.parseInt(again.retryAfter) <= retryAfter);
	}

	@Test
	public void concurrentRequestsAreHeldUpToMaxWaitAndRefusedPastIt() throws Exception
	{
		// pace:2/1s max-wait=1s: of twenty at once, the one on the rate is served now and the next two are held 0.5 s and
		// 1 s - two being this node's max-held-per-client too; every other turn is past max-wait, or the client is full
		ExecutorService pool = Executors.newFixedThreadPool(20);
		try {
			List<Future<Answer>> futures = new ArrayList<Future<Answer>>();
			for (int i = 0; i < 20; i++)
				futures.add(pool.submit((Callable<Answer>) () -> get(BASE + "common/pace-burst/a.jsp")));

			int served = 0;
			int refused = 0;
			StringBuilder seen = new StringBuilder();
			for (Future<Answer> future : futures)
			{
				Answer answer = future.get();
				seen.append(answer).append("; ");
				if (200 == answer.status)
				{
					served++;
					assertTrue("never held past max-wait: " + seen, answer.elapsedMillis < 1000 + AT_ONCE_MILLIS);
				}
				else
				{
					assertEquals("served or refused: " + seen, 429, answer.status);
					refused++;
					assertNotNull("a refusal says when to come back: " + seen, answer.retryAfter);
					assertTrue(seen.toString(), 1 <= Integer.parseInt(answer.retryAfter));
				}
			}

			assertTrue("some served: " + seen, 1 <= served);
			assertTrue("the excess refused, never let through: " + seen, 1 <= refused);
			assertTrue("at most what the rate gives in a second and a half: " + seen, served <= 4);
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	public void theRulesAndTheirRefusalsAreExported() throws Exception
	{
		// no paced request here: every series is bound once the rule is loaded, and a request would spend a turn another
		// test counts on (JUnit runs them in no fixed order)
		String rules = authenticated("frontcache-io?action=get-guard-rules");
		assertTrue("the rule as written:\n" + rules, rules.contains("pace:1/10s max-wait=1s else reject:429\""));
		assertTrue("the rule as written:\n" + rules, rules.contains("pace:2/1s\""));

		String metrics = authenticated("fc-metrics");
		assertTrue("refusals not exported:\n" + metrics,
				hasSeries(metrics, "frontcache_guard_pace_refused_total{", "name=\"pace-refuse-e2e\""));
		assertTrue("the rule's matches not exported:\n" + metrics,
				hasSeries(metrics, "frontcache_guard_actions_total{", "name=\"pace-e2e\"", "result=\"paced\""));
		assertTrue("hold time not exported:\n" + metrics,
				hasSeries(metrics, "frontcache_guard_hold_seconds_total{", "name=\"pace-e2e\""));
		assertFalse("only a pace rule has a refusal series:\n" + metrics,
				hasSeries(metrics, "frontcache_guard_pace_refused_total{", "name=\"delay-e2e\""));
	}

	// ---- helpers ----------------------------------------------------------------------------------

	private static final class Answer {
		final int status;
		final String body;
		final long elapsedMillis;
		final String retryAfter;
		final String cacheControl;

		Answer(int status, String body, long elapsedMillis, String retryAfter, String cacheControl) {
			this.status = status;
			this.body = body;
			this.elapsedMillis = elapsedMillis;
			this.retryAfter = retryAfter;
			this.cacheControl = (null != cacheControl) ? cacheControl : "";
		}

		@Override
		public String toString() {
			return status + " in " + elapsedMillis + " ms" + ((null != retryAfter) ? " (Retry-After " + retryAfter + ")" : "");
		}
	}

	private static Answer get(String url) throws Exception
	{
		// no automatic retries: HttpClient's default strategy retries a 429 after its Retry-After, which would turn a
		// refusal into a long wait and the next turn's 200
		CloseableHttpClient client = HttpClients.custom().disableAutomaticRetries().build();
		try {
			long start = System.nanoTime();
			ClassicHttpResponse response = client.execute(new HttpGet(url));
			try {
				String body = EntityUtils.toString(response.getEntity());
				return new Answer(response.getCode(), body, (System.nanoTime() - start) / 1_000_000L,
						value(response.getFirstHeader("Retry-After")), value(response.getFirstHeader("Cache-Control")));
			} finally {
				response.close();
			}
		} finally {
			client.close();
		}
	}

	private static String value(Header header) {
		return (null != header) ? header.getValue() : null;
	}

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
