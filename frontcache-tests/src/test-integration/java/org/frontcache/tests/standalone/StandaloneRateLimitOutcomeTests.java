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
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.frontcache.tests.TestConfig;
import org.frontcache.tests.base.ApiKeys;
import org.frontcache.tests.base.TestsBase;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * {@code rate: count-if=} (2.16.0) against the standalone node: {@code ratelimit-status-e2e} counts the 404s its origin
 * answers under /common/rate-status/, {@code ratelimit-miss-e2e} the misses under /common/rate-miss/ - 3 per 2-second
 * slot each, then the client's next request is refused. Counted after the answer, at the end of the engine's serve():
 * the counts a 200, a hit and a page dynamic for the client never feed are what the rules exist to leave alone.
 * {@code FilterRateLimitOutcomeTests} is the filter node's half.
 */
public class StandaloneRateLimitOutcomeTests extends TestsBase {

	private static final String BASE = TestConfig.FRONTCACHE_STANDALONE_TEST_BASE_URI_LOOPBACK;

	private CloseableHttpClient client;

	@Before
	public void openClient() throws Exception {
		// no automatic retries: HttpClient 5 retries a 429 after its Retry-After, which turns the refusal into a late 200
		client = HttpClients.custom().disableAutomaticRetries().build();
	}

	@After
	public void closeClient() throws Exception {
		if (null != client)
			client.close();
	}

	@Test
	public void fourOhFoursAreCountedAndTwoHundredsAreNot() throws Exception {
		// a page that does not exist: the origin (the filter node) answers 404
		RateOutcomeE2e.assertFourOhFoursAreCountedAndTwoHundredsAreNot(client, BASE, "common/rate-status/", "missing");
	}

	@Test
	public void missesAreCountedAndHitsAreNot() throws Exception {
		RateOutcomeE2e.assertMissesAreCountedAndHitsAreNot(client, BASE, "common/rate-miss/cached.jsp");
	}

	@Test
	public void originTimeIsCountedAndHitsAreFree() throws Exception {
		RateOutcomeE2e.assertOriginTimeIsCountedAndHitsAreFree(client, BASE, "common/rate-cost/");
	}

	@Test
	public void aPageDynamicForTheClientIsNeverAMiss() throws Exception {
		Thread.sleep(RateOutcomeE2e.WINDOW_MILLIS + 200); // out of any slot another test left over the limit
		for (int i = 0; i < 4 * RateOutcomeE2e.LIMIT; i++)
			assertEquals("the origin renders it every time by design - never counted", 200,
					RateOutcomeE2e.status(client, BASE + "common/rate-miss/dynamic.jsp?r=" + UUID.randomUUID()));
	}

	@Test
	public void theRuleIsReportedWithItsCountIf() throws Exception {
		HttpGet get = new HttpGet(BASE + "frontcache-io?action=get-guard-rules");
		get.addHeader("Authorization", "Bearer " + ApiKeys.TEST_API_KEY_LOCALHOST);
		try (ClassicHttpResponse response = client.executeOpen(null, get, null)) {
			assertEquals(200, response.getCode());
			String json = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
			assertTrue("the condition as written, count-if included:\n" + json,
					json.contains("uri~^/common/rate-status/ ; rate:3/2s count-if=status:404"));
			assertTrue(json, json.contains("uri~^/common/rate-miss/ ; rate:3/2s count-if=miss"));
			assertTrue(json, json.contains("uri~^/common/rate-cost/ ; rate:1s/5s cost=origin-time"));
		}
	}

}
