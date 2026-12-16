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
import static org.junit.Assert.fail;

import java.util.UUID;
import java.util.function.Supplier;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.io.entity.EntityUtils;

/**
 * The shared shape of the {@code count-if=} e2e tests (2.16.0), for the standalone and the filter node: each rule counts
 * 3 answers per 2-second slot, then refuses the client's next request. A slot is on a fixed grid, so a burst may straddle
 * a boundary - which can only make it pass when it should fail, never the reverse; each check is retried, as
 * {@code StandaloneRateLimitTests} is.
 */
public final class RateOutcomeE2e {

	/** must match the rules in both nodes' conf/guard-rules.conf */
	public static final int LIMIT = 3;
	public static final long WINDOW_MILLIS = 2000L;

	private RateOutcomeE2e() {
	}

	/**
	 * Requests to {@code a.jsp} (a 200) are free; {@code LIMIT} requests answered 404 are served; then {@code a.jsp} itself
	 * is refused with a Retry-After.
	 *
	 * @param base     the node, ending in {@code /}
	 * @param dir      the rule's directory, ending in {@code /}, holding {@code a.jsp}
	 * @param notFound a path in {@code dir} answered 404 - each request adds its own query string
	 */
	public static void assertFourOhFoursAreCountedAndTwoHundredsAreNot(CloseableHttpClient client, String base, String dir,
			String notFound) throws Exception
	{
		for (int attempt = 1; attempt <= 5; attempt++)
		{
			Thread.sleep(WINDOW_MILLIS + 200);

			boolean straddled = false;
			for (int i = 0; i < 3 * LIMIT; i++)
				if (200 != status(client, base + dir + "a.jsp"))
				{
					straddled = true; // refused: the previous slot had not rolled over
					break;
				}
			if (straddled)
				continue;

			for (int i = 1; i <= LIMIT; i++)
				if (404 != status(client, base + dir + notFound + "?n=" + i))
				{
					straddled = true;
					break;
				}
			if (straddled)
				continue;

			int next = refusedOrServed(client, base + dir + "a.jsp");
			if (200 == next)
				continue; // the slot rolled over inside the burst

			assertEquals("after " + LIMIT + " 404s the client's next request is refused, whatever it asks for", 429, next);
			return;
		}
		fail("no request was refused after 5 bursts of " + LIMIT + " 404s - is the count-if=status:404 rule for " + dir
				+ " loaded on " + base + "?");
	}

	/**
	 * A page the cache keeps, asked for {@code LIMIT} times under new query strings (misses), then once more: refused.
	 * The same page under one query string, a hit after its first fetch, is free.
	 */
	public static void assertMissesAreCountedAndHitsAreNot(CloseableHttpClient client, String base, String page)
			throws Exception
	{
		String fixed = base + page + "?fixed=1";
		status(client, fixed); // cached now (that miss counts in the slot it fell in, which the sleep below leaves)

		for (int attempt = 1; attempt <= 5; attempt++)
		{
			Thread.sleep(WINDOW_MILLIS + 200);

			boolean straddled = false;
			for (int i = 0; i < 3 * LIMIT; i++)
				if (200 != status(client, fixed))
				{
					straddled = true;
					break;
				}
			if (straddled)
				continue;

			Supplier<String> fresh = () -> base + page + "?r=" + UUID.randomUUID();
			for (int i = 1; i <= LIMIT; i++)
				if (200 != status(client, fresh.get()))
				{
					straddled = true;
					break;
				}
			if (straddled)
				continue;

			int next = refusedOrServed(client, fixed);
			if (200 == next)
				continue;

			assertEquals("after " + LIMIT + " misses the client's next request - a hit - is refused", 429, next);
			return;
		}
		fail("no request was refused after 5 bursts of " + LIMIT + " misses - is the count-if=miss rule for " + page
				+ " loaded on " + base + "?");
	}

	/** must match the cost=origin-time rules: 1 second of origin time per 5-second slot; slow.jsp takes 600 ms */
	public static final long COST_WINDOW_MILLIS = 5000L;

	/**
	 * {@code cached.jsp} - a hit once fetched - is free however often it is asked for; two {@code slow.jsp} (600 ms of
	 * origin time each) take the client over its second; its next request, a hit, is refused.
	 *
	 * @param dir the rule's directory, ending in {@code /}, holding {@code cached.jsp} and {@code slow.jsp}
	 */
	public static void assertOriginTimeIsCountedAndHitsAreFree(CloseableHttpClient client, String base, String dir)
			throws Exception
	{
		String cached = base + dir + "cached.jsp";
		status(client, cached); // cached now - its one fetch falls in a slot the sleep below leaves

		for (int attempt = 1; attempt <= 4; attempt++)
		{
			Thread.sleep(COST_WINDOW_MILLIS + 200);

			boolean straddled = false;
			for (int i = 0; i < 20; i++)
				if (200 != status(client, cached))
				{
					straddled = true;
					break;
				}
			if (straddled)
				continue;

			for (int i = 0; i < 2; i++)
				if (200 != status(client, base + dir + "slow.jsp?n=" + i))
				{
					straddled = true;
					break;
				}
			if (straddled)
				continue;

			int next = refusedOrServed(client, cached);
			if (200 == next)
				continue; // the slot rolled over between the two slow pages

			assertEquals("after 1.2 s of origin time the client's next request - a hit - is refused", 429, next);
			return;
		}
		fail("no request was refused after 4 bursts of two 600 ms pages - is the cost=origin-time rule for " + dir
				+ " loaded on " + base + "?");
	}

	/** @return the status, after checking that a 429 carries its Retry-After */
	private static int refusedOrServed(CloseableHttpClient client, String url) throws Exception
	{
		HttpGet get = new HttpGet(url);
		try (ClassicHttpResponse response = client.executeOpen(null, get, null)) {
			EntityUtils.consume(response.getEntity());
			if (429 == response.getCode())
			{
				Header retryAfter = response.getFirstHeader("Retry-After");
				assertNotNull("a refusal tells the client when to come back", retryAfter);
			}
			return response.getCode();
		}
	}

	public static int status(CloseableHttpClient client, String url) throws Exception
	{
		HttpGet get = new HttpGet(url);
		try (ClassicHttpResponse response = client.executeOpen(null, get, null)) {
			EntityUtils.consume(response.getEntity());
			return response.getCode();
		}
	}

}
