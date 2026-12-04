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

import java.util.ArrayList;
import java.util.List;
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
import org.junit.Test;

/**
 * A held refusal - {@code delay:1s => reject:403} - on a running node (2.15.0, phase D1 of the guard slow-down).
 *
 * The unit tests hold requests on a hand-driven timer and a mocked container; this is what they cannot show - that the
 * standalone node's servlet is {@code async-supported}, that the answer really arrives after the hold with the headers
 * of any guard answer, that an include is never held, that a dry run holds nothing, and that a client's third
 * concurrent request is answered at once ({@code front-cache.guard-rules.delay.max-held-per-client=2} on this node).
 *
 * The rules are scoped to /common/delay/ and /common/delay-dry/ in FRONTCACHE_HOME_STANDALONE/conf/guard-rules.conf.
 */
public class StandaloneGuardDelayTests extends TestsBase {

	private static final String BASE = TestConfig.FRONTCACHE_STANDALONE_TEST_BASE_URI_LOCALHOST;

	/** must match conf/guard-rules.conf on the standalone node */
	private static final long HOLD_MILLIS = 1000L;

	/** an answer sent at once arrives well inside this; a held one never does */
	private static final long AT_ONCE_MILLIS = 700L;

	private static final class Answer {
		final int status;
		final String body;
		final String cacheControl;
		final long elapsedMillis;

		Answer(int status, String body, String cacheControl, long elapsedMillis) {
			this.status = status;
			this.body = body;
			this.cacheControl = cacheControl;
			this.elapsedMillis = elapsedMillis;
		}
	}

	@Test
	public void aHeldRefusalArrivesAfterTheHold() throws Exception
	{
		Answer answer = get("common/delay/a.jsp");

		assertEquals(403, answer.status);
		assertTrue("the rule's body, got: " + answer.body, answer.body.contains("Held"));
		assertTrue("answered after " + answer.elapsedMillis + " ms - the rule holds " + HOLD_MILLIS,
				HOLD_MILLIS - 50 <= answer.elapsedMillis);

		// held or not, a guard answer is never cacheable
		assertNotNull(answer.cacheControl);
		assertTrue("expected no-store, got: " + answer.cacheControl, answer.cacheControl.contains("no-store"));
	}

	@Test
	public void anIncludeOfAHeldPathIsNeverHeld() throws Exception
	{
		// the include is the origin's page asking, not the visitor: holding it would multiply the page's latency
		Answer page = get("common/delay-include/a.jsp");

		assertEquals(200, page.status);
		assertTrue("the page itself, got: " + page.body, page.body.contains("delay-include"));
		assertTrue("the page took " + page.elapsedMillis + " ms - its include was held",
				page.elapsedMillis < AT_ONCE_MILLIS);
	}

	@Test
	public void aDryRunHoldsNothing() throws Exception
	{
		Answer answer = get("common/delay-dry/a.jsp");

		assertEquals(200, answer.status);
		assertTrue(answer.body, answer.body.contains("delay-dry-e2e"));
		assertTrue("a dry run took " + answer.elapsedMillis + " ms", answer.elapsedMillis < AT_ONCE_MILLIS);
	}

	@Test
	public void pastThePerClientBoundTheAnswerIsSentAtOnce() throws Exception
	{
		// max-held-per-client=2: of three concurrent requests from this address two are held and one is answered now
		// - with the same refusal, never served
		ExecutorService pool = Executors.newFixedThreadPool(3);
		try {
			List<Future<Answer>> answers = new ArrayList<Future<Answer>>();
			for (int i = 0; i < 3; i++)
				answers.add(pool.submit((Callable<Answer>) () -> get("common/delay/a.jsp")));

			int atOnce = 0;
			int held = 0;
			StringBuilder seen = new StringBuilder();
			for (Future<Answer> future : answers)
			{
				Answer answer = future.get();
				seen.append(answer.status).append(" in ").append(answer.elapsedMillis).append(" ms; ");
				assertEquals("past the bound the refusal is sent, never the page: " + seen, 403, answer.status);
				if (answer.elapsedMillis < AT_ONCE_MILLIS)
					atOnce++;
				else if (HOLD_MILLIS - 50 <= answer.elapsedMillis)
					held++;
			}

			assertEquals("one answered at once: " + seen, 1, atOnce);
			assertEquals("two held: " + seen, 2, held);
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	public void theRuleIsReportedWithItsDelayAndItsHoldsAreExported() throws Exception
	{
		get("common/delay/a.jsp");

		String rules = authenticated("frontcache-io?action=get-guard-rules");
		assertTrue("the action is written back as it reads:\n" + rules, rules.contains("delay:1s => reject:403"));

		String metrics = authenticated("fc-metrics");
		assertTrue("hold time not exported:\n" + metrics,
				hasSeries(metrics, "frontcache_guard_hold_seconds_total{", "name=\"delay-e2e\""));
		assertTrue("hold skips not exported:\n" + metrics,
				hasSeries(metrics, "frontcache_guard_hold_skipped_total{", "name=\"delay-e2e\"", "reason=\"client-full\""));
		assertTrue("held gauge not exported:\n" + metrics, hasSeries(metrics, "frontcache_guard_held"));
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

	// ---- helpers ----------------------------------------------------------------------------------

	private static Answer get(String path) throws Exception
	{
		CloseableHttpClient client = HttpClients.createDefault();
		try {
			long start = System.nanoTime();
			ClassicHttpResponse response = client.execute(new HttpGet(BASE + path));
			try {
				String body = EntityUtils.toString(response.getEntity());
				long elapsed = (System.nanoTime() - start) / 1_000_000L;
				String cacheControl = (null != response.getFirstHeader("Cache-Control"))
						? response.getFirstHeader("Cache-Control").getValue() : null;
				return new Answer(response.getCode(), body, cacheControl, elapsed);
			} finally {
				response.close();
			}
		} finally {
			client.close();
		}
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
