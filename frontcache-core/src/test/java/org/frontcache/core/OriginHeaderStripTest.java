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
package org.frontcache.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;

import jakarta.servlet.http.HttpServletResponse;

import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.message.BasicHeader;
import org.junit.After;
import org.junit.Test;

/**
 * {@code front-cache.origin.strip-response-headers}: the headers of a CDN in front of the origin (its request id
 * and cache status, {@code Nel}, {@code Report-To}, {@code Alt-Svc}) are neither served nor cached,
 * nor replayed from an entry cached before the list was set.
 */
public class OriginHeaderStripTest {

	private static final String CDN = "x-cdn-*, nel, report-to, alt-svc";

	@After
	public void uninstall() {
		OriginHeaderStrip.install(null);
	}

	@Test
	public void blankOrAbsentStripsNothing() {
		assertSame(OriginHeaderStrip.NONE, OriginHeaderStrip.parse(null));
		assertSame(OriginHeaderStrip.NONE, OriginHeaderStrip.parse(""));
		assertSame(OriginHeaderStrip.NONE, OriginHeaderStrip.parse("  ,  , "));
		assertFalse(OriginHeaderStrip.NONE.matches("X-Cdn-Request-Id"));
	}

	@Test
	public void namesAreExactAndCaseInsensitive() {
		OriginHeaderStrip strip = OriginHeaderStrip.parse(" NEL ,Report-To");

		assertTrue(strip.matches("Nel"));
		assertTrue(strip.matches("nel"));
		assertTrue(strip.matches("REPORT-TO"));
		assertFalse("an exact name is not a prefix", strip.matches("nel-extra"));
		assertFalse(strip.matches("Report"));
		assertEquals("nel, report-to", strip.toString());
	}

	@Test
	public void aTrailingStarIsAPrefix() {
		OriginHeaderStrip strip = OriginHeaderStrip.parse(CDN);

		for (String name : Arrays.asList("X-Cdn-Request-Id", "X-Cdn-Cache-Status", "X-CDN-POP", "x-cdn-", "Nel", "Report-To", "Alt-Svc"))
			assertTrue(name, strip.matches(name));
		for (String name : Arrays.asList("Content-Type", "Access-Control-Allow-Origin", "Content-Language", "Cache-Control",
				"x-frontcache-component-maxage", "Server-Timing", "x-cd"))
			assertFalse(name, strip.matches(name));
	}

	@Test
	public void theNodesOwnDirectivesCannotBeStripped() {
		for (String entry : Arrays.asList("x-frontcache-component-maxage", "X-FrontCache-*", "x-frontcache-component-*",
				"x-*", "x-f*", "*"))
			assertRefused(entry);
	}

	@Test
	public void whatTheNodeReadsTheBodyAndARedirectByCannotBeStripped() {
		for (String entry : Arrays.asList("Content-Type", "content-encoding", "Location", "content-*", "loc*", "c*"))
			assertRefused(entry);
	}

	/** Cookies are never cached already; dropping a site's cookie is a per-cookie decision (the proposal's S2). */
	@Test
	public void setCookieIsNotForThisList() {
		assertRefused("Set-Cookie");
		assertRefused("set-*");
	}

	@Test
	public void aStarAnywhereButTheEndOrANonTokenIsRefused() {
		for (String entry : Arrays.asList("x-cdn-*-id", "*-id", "x cdn", "x-cdn:id", "nel;"))
			assertRefused(entry);
	}

	/** Every refused entry is named in one message, so a list is fixed in one pass. */
	@Test
	public void everyRefusalIsNamed() {
		try {
			OriginHeaderStrip.parse("x-cdn-*, x-*, nel, Location");
			fail();
		} catch (IllegalArgumentException e) {
			assertTrue(e.getMessage(), e.getMessage().startsWith(OriginHeaderStrip.PROPERTY));
			assertTrue(e.getMessage(), e.getMessage().contains("'x-*'"));
			assertTrue(e.getMessage(), e.getMessage().contains("'Location'"));
			assertFalse(e.getMessage(), e.getMessage().contains("'nel'"));
		}
	}

	@Test
	public void nothingIsStrippedBeforeTheEngineInstallsTheList() {
		assertSame(OriginHeaderStrip.NONE, OriginHeaderStrip.current());
		assertTrue(FCUtils.isIncludedHeaderToResponse("X-Cdn-Request-Id"));
	}

	/** From the origin through the HTTP client - the cached path, the bypass and an include fetch. */
	@Test
	public void anOriginsListedHeadersAreNeitherServedNorCached() {
		OriginHeaderStrip.install(OriginHeaderStrip.parse(CDN));

		Header[] origin = {
				new BasicHeader("X-Cdn-Cache-Status", "DYNAMIC"),
				new BasicHeader("X-Cdn-Request-Id", "a6c22a65af09421c"),
				new BasicHeader("Nel", "{\"report_to\":\"cdn-nel\",\"max_age\":604800}"),
				new BasicHeader("Report-To", "{\"group\":\"cdn-nel\"}"),
				new BasicHeader("Alt-Svc", "h3=\":443\"; ma=86400"),
				new BasicHeader("Content-Type", "text/html;charset=utf-8"),
				new BasicHeader("Content-Language", "en-x-lvariant-en"),
				new BasicHeader("Access-Control-Allow-Origin", "https://www.example.com"),
				new BasicHeader("x-frontcache-component-maxage", "3600"),
				new BasicHeader("Connection", "keep-alive"),
		};

		assertEquals(new TreeSet<>(List.of("Access-Control-Allow-Origin", "Content-Language", "Content-Type",
				"x-frontcache-component-maxage")), new TreeSet<>(FCUtils.revertHeaders(origin).keySet()));
	}

	/** From the origin as a wrapped servlet response (filter mode): the same drop. */
	@Test
	public void aFilterModeResponseDropsTheSame() {
		OriginHeaderStrip.install(OriginHeaderStrip.parse(CDN));

		HttpServletResponse response = mock(HttpServletResponse.class);
		List<String> names = List.of("X-CDN-REQUEST-ID", "Nel", "Content-Type");
		when(response.getHeaderNames()).thenReturn(names);
		for (String name : names)
			when(response.getHeader(name)).thenReturn("x");

		assertEquals(new TreeSet<>(List.of("Content-Type")), new TreeSet<>(FCUtils.revertHeaders(response).keySet()));
	}

	/**
	 * The engine writes every entry's headers through this predicate, so an entry cached before the list was set - one
	 * still holding the origin's {@code X-Cdn-Request-Id} - stops replaying it at once, with no cache flush. And the fixed
	 * hop-by-hop drop still holds beside the list.
	 */
	@Test
	public void theWriteOutPredicateDropsTheListAndStillTheHopByHopHeaders() {
		OriginHeaderStrip.install(OriginHeaderStrip.parse(CDN));

		for (String name : Arrays.asList("X-Cdn-Request-Id", "X-CDN-CACHE-STATUS", "nel", "Report-To", "alt-svc",
				"Connection", "Keep-Alive", "Transfer-Encoding", "Content-Length"))
			assertFalse(name, FCUtils.isIncludedHeaderToResponse(name));
		for (String name : Arrays.asList("Content-Type", "Vary", "ETag", "Location", "Set-Cookie", "x-frontcache-component-maxage"))
			assertTrue(name, FCUtils.isIncludedHeaderToResponse(name));
	}

	private static void assertRefused(String entry) {
		try {
			OriginHeaderStrip.parse("nel, " + entry);
			fail(entry + " must be refused");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("'" + entry + "'"));
		}
	}
}
