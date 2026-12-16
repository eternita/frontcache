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
package org.frontcache.cache;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.frontcache.bots.BotClassifier;
import org.frontcache.bots.BotRule;
import org.frontcache.bots.VisitorTypes;
import org.frontcache.cache.impl.InMemoryCacheProcessor;
import org.frontcache.core.FCHeaders;
import org.frontcache.core.FcHttpClient;
import org.frontcache.core.FrontCacheException;
import org.frontcache.core.RequestContext;
import org.frontcache.core.WebResponse;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * What {@code count-if=miss} counts (2.16.0, ideas O2): {@code CacheProcessorBase.processRequest} marks a request whose
 * page the cache keeps for its client type, and did not have - {@code RequestContext.isToplevelMiss}. A hit, a stale
 * entry served while it refreshes, a page dynamic for the client type and a fallback are not misses; a no-store visitor
 * type's miss is (the origin did the work either way).
 */
public class CacheMissMarkerTest {

	private static final String URL = "http://test.example.com/fc/page.html";

	private CacheProcessorBase cacheProcessor;

	@Before
	public void declareTypes() {
		BotClassifier.install(BotClassifier.of(new ArrayList<BotRule>(),
				VisitorTypes.of("@type customer like guest no-store")));
	}

	@After
	public void tearDown() {
		BotClassifier.install(null);
		if (null != cacheProcessor)
			cacheProcessor.destroy();
	}

	@Test
	public void aCacheablePageTheCacheDidNotHaveIsAMissAndTheHitAfterItIsNot() throws Exception {
		CacheProcessorBase processor = inMemory();
		OriginClient origin = new OriginClient("1h", null);

		RequestContext first = context("guest");
		processor.processRequest(URL, headers(), origin, first);
		assertTrue("fetched, and kept", first.isToplevelMiss());

		RequestContext second = context("guest");
		processor.processRequest(URL, headers(), origin, second);
		assertEquals(1, origin.calls.get());
		assertFalse("served from the cache", second.isToplevelMiss());
	}

	@Test
	public void aPageDynamicForTheClientTypeIsNeverAMiss() throws Exception {
		CacheProcessorBase processor = inMemory();
		OriginClient origin = new OriginClient("0", null);

		for (int i = 0; i < 3; i++)
		{
			RequestContext context = context("guest");
			processor.processRequest(URL, headers(), origin, context);
			assertFalse("the origin renders it every time by design - charging for it would charge browsing",
					context.isToplevelMiss());
		}
		assertEquals(3, origin.calls.get());
	}

	@Test
	public void aNoStoreVisitorTypesFetchIsAMiss() throws Exception {
		RequestContext context = context("customer");
		inMemory().processRequest(URL, headers(), new OriginClient("1h", null), context);
		assertTrue("the page is one the cache keeps; the origin did the work", context.isToplevelMiss());
	}

	@Test
	public void aStaleEntryServedWhileItRefreshesIsAHit() throws Exception {
		CacheProcessorBase processor = inMemory();
		processor.putToCache(URL, expired(cached("1h", FCHeaders.COMPONENT_REFRESH_TYPE_SOFT)));

		RequestContext context = context("guest");
		processor.processRequest(URL, headers(), new OriginClient("1h", FCHeaders.COMPONENT_REFRESH_TYPE_SOFT), context);

		processor.softInvalidationExecutor.shutdown();
		assertTrue(processor.softInvalidationExecutor.awaitTermination(5, TimeUnit.SECONDS));
		assertFalse(context.isToplevelMiss());
	}

	@Test
	public void aFallbackIsNotAMiss() throws Exception {
		RequestContext context = context("guest");
		context.setFallbackUsed();
		inMemory().processRequest(URL, headers(), new OriginClient("1h", null), context);
		assertFalse(context.isToplevelMiss());
	}

	// ---- fixture ---------------------------------------------------------------------------------

	private CacheProcessorBase inMemory() {
		InMemoryCacheProcessor processor = new InMemoryCacheProcessor();
		Properties props = new Properties();
		props.setProperty("front-cache.cache-processor.impl.in-memory.maxsize", "10M");
		processor.init(props);
		cacheProcessor = processor;
		return processor;
	}

	private static WebResponse cached(String maxAge, String refreshType) {
		WebResponse response = new WebResponse(URL, "CACHED".getBytes(), maxAge, refreshType);
		response.setStatusCode(200);
		response.addHeader(FCHeaders.CONTENT_TYPE, "text/html");
		return response;
	}

	/** Every stamp in the past. */
	private static WebResponse expired(WebResponse response) {
		Map<String, Long> expireTimeMap = new HashMap<String, Long>();
		for (String type : response.getExpireTimeMap().keySet())
			expireTimeMap.put(type, System.currentTimeMillis() - 1000L);
		response.setExpireTimeMap(expireTimeMap);
		return response;
	}

	private static Map<String, List<String>> headers() {
		return new HashMap<String, List<String>>();
	}

	private static RequestContext context(String visitorType) {
		RequestContext context = new RequestContext();
		context.setDomain("test.example.com"); // the resilience command GROUP key
		context.setIncludeLevel("0");
		context.setRequestId("test-request-id");
		context.setCurrentRequestURL(URL);
		context.setVisitorType(visitorType, VisitorTypes.active().rootOf(visitorType));
		return context;
	}

	/** An origin that renders a cacheable page and counts the renders. */
	private static class OriginClient implements FcHttpClient {

		final AtomicInteger calls = new AtomicInteger();

		private final String maxAge;
		private final String refreshType;

		OriginClient(String maxAge, String refreshType) {
			this.maxAge = maxAge;
			this.refreshType = refreshType;
		}

		@Override
		public WebResponse fetch(String urlStr, Map<String, List<String>> requestHeaders, RequestContext context)
				throws FrontCacheException {
			calls.incrementAndGet();
			WebResponse response = new WebResponse(urlStr, "RENDERED".getBytes(), maxAge, refreshType);
			response.setStatusCode(200);
			response.addHeader(FCHeaders.CONTENT_TYPE, "text/html");
			return response;
		}

		@Override
		public WebResponse fetchOverHttp(String urlStr, Map<String, List<String>> requestHeaders, RequestContext context)
				throws FrontCacheException {
			return fetch(urlStr, requestHeaders, context);
		}

		@Override
		public WebResponse fetch(String urlStr) throws FrontCacheException {
			return fetch(urlStr, new HashMap<String, List<String>>(), null);
		}
	}
}
