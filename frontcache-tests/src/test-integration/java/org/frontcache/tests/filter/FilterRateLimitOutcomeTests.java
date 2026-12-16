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
package org.frontcache.tests.filter;

import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.frontcache.tests.TestConfig;
import org.frontcache.tests.base.TestsBase;
import org.frontcache.tests.standalone.RateOutcomeE2e;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * {@code rate: count-if=status:404} (2.16.0) in filter mode: {@code ratelimit-status-filter-e2e} on the filter node
 * counts the application's own 404s under /common/rate-status-filter/, read once {@code FrontCacheFilter} served them -
 * the same settle point as the standalone node's ({@code StandaloneRateLimitOutcomeTests}). The 404s are the container's,
 * for a path nothing serves ({@code sendError}) - which, before 2.16.0, filter mode served as a fallback that no
 * {@code count-if=} rule would count ({@code FilterSendErrorTests}).
 */
public class FilterRateLimitOutcomeTests extends TestsBase {

	private CloseableHttpClient client;

	@Before
	public void openClient() throws Exception {
		client = HttpClients.custom().disableAutomaticRetries().build();
	}

	@After
	public void closeClient() throws Exception {
		if (null != client)
			client.close();
	}

	@Test
	public void fourOhFoursAreCountedAndTwoHundredsAreNot() throws Exception {
		RateOutcomeE2e.assertFourOhFoursAreCountedAndTwoHundredsAreNot(client,
				TestConfig.FRONTCACHE_FILTER_TEST_BASE_URI_LOOPBACK, "common/rate-status-filter/", "missing");
	}

	/** cost=origin-time in filter mode: the application's time behind the filter, a hit free. */
	@Test
	public void originTimeIsCountedAndHitsAreFree() throws Exception {
		RateOutcomeE2e.assertOriginTimeIsCountedAndHitsAreFree(client, TestConfig.FRONTCACHE_FILTER_TEST_BASE_URI_LOOPBACK,
				"common/rate-cost-filter/");
	}

}
