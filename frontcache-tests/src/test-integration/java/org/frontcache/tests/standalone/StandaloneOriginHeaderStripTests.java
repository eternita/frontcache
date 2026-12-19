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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.frontcache.core.FCHeaders;
import org.frontcache.tests.TestConfig;
import org.frontcache.tests.base.TestUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * {@code front-cache.origin.strip-response-headers} on the running chain: test -> standalone (:9080) -> filter (:8080)
 * -> app. {@code /common/origin-cdn-headers/a.jsp} answers as an origin behind a CDN does - {@code X-Cdn-Request-Id},
 * {@code X-Cdn-Cache-Status}, {@code Nel} beside the site's own {@code X-Site-Own}, and the CDN's {@code cdn_bot} cookie
 * beside the site's {@code site_session}. FRONTCACHE_HOME_STANDALONE strips the headers {@code x-cdn-*, nel} and the
 * cookie {@code cdn_bot}; the filter node strips nothing, so it is the control.
 */
public class StandaloneOriginHeaderStripTests {

	private static final String STANDALONE = TestConfig.FRONTCACHE_STANDALONE_TEST_BASE_URI_LOCALHOST;
	private static final String FILTER = TestConfig.FRONTCACHE_FILTER_TEST_BASE_URI_LOCALHOST;

	private static final String PAGE = "common/origin-cdn-headers/a.jsp";

	private CloseableHttpClient client;

	@Before
	public void setUp() {
		client = HttpClients.createDefault();
	}

	@After
	public void tearDown() throws Exception {
		client.close();
	}

	/** The control: a node with no list passes every header the page sets. */
	@Test
	public void aNodeWithNoListPassesTheCdnHeaders() throws Exception {
		ClassicHttpResponse response = get(FILTER + PAGE + "?run=" + System.nanoTime());

		assertNotNull(response.getFirstHeader("X-Cdn-Request-Id"));
		assertNotNull(response.getFirstHeader("X-Cdn-Cache-Status"));
		assertNotNull(response.getFirstHeader("Nel"));
		assertNotNull(response.getFirstHeader("X-Site-Own"));
		assertTrue(setsCookie(response, "cdn_bot"));
		assertTrue(setsCookie(response, "site_session"));
	}

	/** The miss drops the CDN's cookie and passes the site's; the hit carries no Set-Cookie at all, as ever. */
	@Test
	public void theListedCookieIsDroppedAndTheSitesPasses() throws Exception {
		String url = STANDALONE + PAGE + "?run=" + System.nanoTime();

		ClassicHttpResponse miss = get(url);
		assertFalse("the first request is a miss", fromCache(miss));
		assertFalse(setsCookie(miss, "cdn_bot"));
		assertTrue("the site's own cookie reaches the visitor whose request produced it", setsCookie(miss, "site_session"));

		ClassicHttpResponse hit = get(url);
		assertTrue(fromCache(hit));
		assertNull("a Set-Cookie is never cached", hit.getFirstHeader("Set-Cookie"));
	}

	private static boolean setsCookie(ClassicHttpResponse response, String name) {
		for (Header header : response.getHeaders("Set-Cookie"))
			if (header.getValue().startsWith(name + "="))
				return true;
		return false;
	}

	/** Neither the miss that fetched the page nor the hit replaying it carries a listed header; the site's own stays. */
	@Test
	public void theListedHeadersAreNeitherServedNorReplayedFromTheCache() throws Exception {
		String url = STANDALONE + PAGE + "?run=" + System.nanoTime();

		ClassicHttpResponse miss = get(url);
		assertEquals(200, miss.getCode());
		assertFalse("the first request is a miss", fromCache(miss));
		assertStripped(miss);

		ClassicHttpResponse hit = get(url);
		assertEquals(200, hit.getCode());
		assertTrue("the second request is served from the cache", fromCache(hit));
		assertStripped(hit);
	}

	private static void assertStripped(ClassicHttpResponse response) {
		assertNull(response.getFirstHeader("X-Cdn-Request-Id"));
		assertNull(response.getFirstHeader("X-Cdn-Cache-Status"));
		assertNull(response.getFirstHeader("Nel"));
		Header own = response.getFirstHeader("X-Site-Own");
		assertNotNull("the site's own header is kept", own);
		assertEquals("kept", own.getValue());
	}

	private static boolean fromCache(ClassicHttpResponse response) {
		Header trace = response.getFirstHeader(FCHeaders.X_FRONTCACHE_TRACE_REQUEST + ".0");
		assertNotNull("trace header", trace);
		return TestUtils.isRequestFromCache(trace.getValue());
	}

	private ClassicHttpResponse get(String url) throws Exception {
		HttpGet get = new HttpGet(url);
		get.addHeader(FCHeaders.X_FRONTCACHE_TRACE, "true");
		return client.execute(get, response -> {
			EntityUtils.consume(response.getEntity());
			return response;
		});
	}
}
