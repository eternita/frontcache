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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletResponse;

import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.message.BasicHeader;
import org.junit.After;
import org.junit.Test;

/**
 * {@code front-cache.origin.strip-response-cookies}: a CDN's own cookies in front of the origin (a bot-management cookie, a
 * visitor-id cookie) are dropped from what the node sends on; the site's cookies pass.
 */
public class OriginCookieStripTest {

	private static final String CDN = "cdn_bot, cdn_uid, cdn_r*";

	@After
	public void uninstall() {
		OriginCookieStrip.install(null);
	}

	@Test
	public void blankOrAbsentDropsNothing() {
		assertSame(OriginCookieStrip.NONE, OriginCookieStrip.parse(null));
		assertSame(OriginCookieStrip.NONE, OriginCookieStrip.parse(" "));
		assertSame(OriginCookieStrip.NONE, OriginCookieStrip.parse(" , ,"));
		assertFalse(OriginCookieStrip.NONE.matchesSetCookie("cdn_bot=x"));
	}

	/** Cookie names are case-sensitive: a browser keeps {@code cdn_bot} and {@code CDN_BOT} apart. */
	@Test
	public void namesAreExactAndCaseSensitive() {
		OriginCookieStrip strip = OriginCookieStrip.parse(" cdn_bot ,cdn_uid");

		assertTrue(strip.matchesName("cdn_bot"));
		assertTrue(strip.matchesName("cdn_uid"));
		assertFalse(strip.matchesName("CDN_BOT"));
		assertFalse("an exact name is not a prefix", strip.matchesName("cdn_bot2"));
		assertEquals("cdn_bot, cdn_uid", strip.toString());
	}

	@Test
	public void aTrailingStarIsAPrefix() {
		OriginCookieStrip strip = OriginCookieStrip.parse(CDN);

		assertTrue(strip.matchesName("cdn_ruid"));
		assertTrue(strip.matchesName("cdn_r"));
		assertFalse(strip.matchesName("cdn_"));
		assertFalse(strip.matchesName("JSESSIONID"));
	}

	@Test
	public void theNameIsWhatPrecedesTheFirstEquals() {
		OriginCookieStrip strip = OriginCookieStrip.parse(CDN);

		assertTrue(strip.matchesSetCookie("cdn_bot=abc.def=ghi; path=/; expires=Sat, 19-Dec-26 01:10:42 GMT;"
				+ " domain=.example.com; HttpOnly; Secure; SameSite=None"));
		assertTrue(strip.matchesSetCookie(" cdn_uid =x"));
		assertFalse(strip.matchesSetCookie("JSESSIONID=cdn_bot; Path=/"));
		assertFalse(strip.matchesSetCookie("lang=en; cdn_bot=x"));
	}

	/** A line a browser would not read as a name=value is kept: never drop a site's cookie on a parse doubt. */
	@Test
	public void aLineWithNoEqualsIsKept() {
		OriginCookieStrip strip = OriginCookieStrip.parse(CDN);

		assertFalse(strip.matchesSetCookie("cdn_bot"));
		assertFalse(strip.matchesSetCookie(""));
		assertFalse(strip.matchesSetCookie(null));
	}

	@Test
	public void aStarAloneOrANonTokenIsRefusedAndEveryRefusalNamed() {
		for (String entry : Arrays.asList("*", "cdn*bot", "*bm", "a b", "a;b", "a=b"))
		{
			try {
				OriginCookieStrip.parse("cdn_bot, " + entry);
				fail(entry + " must be refused");
			} catch (IllegalArgumentException expected) {
				assertTrue(expected.getMessage(), expected.getMessage().startsWith(OriginCookieStrip.PROPERTY));
				assertTrue(expected.getMessage(), expected.getMessage().contains("'" + entry + "'"));
			}
		}

		try {
			OriginCookieStrip.parse("*, a b, cdn_bot");
			fail();
		} catch (IllegalArgumentException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("'*'") && e.getMessage().contains("'a b'"));
			assertFalse(e.getMessage(), e.getMessage().contains("'cdn_bot'"));
		}
	}

	@Test
	public void nothingIsDroppedBeforeTheEngineInstallsTheList() {
		assertTrue(FCUtils.isIncludedOriginHeaderValue("Set-Cookie", "cdn_bot=x"));
	}

	/** Only a Set-Cookie line is read as a cookie - another header with the same text is kept. */
	@Test
	public void onlySetCookieIsReadAsACookie() {
		OriginCookieStrip.install(OriginCookieStrip.parse(CDN));

		assertFalse(FCUtils.isIncludedOriginHeaderValue("Set-Cookie", "cdn_bot=x"));
		assertFalse(FCUtils.isIncludedOriginHeaderValue("set-cookie", "cdn_bot=x"));
		assertTrue(FCUtils.isIncludedOriginHeaderValue("X-Debug", "cdn_bot=x"));
		assertTrue(FCUtils.isIncludedOriginHeaderValue("Set-Cookie", "JSESSIONID=1"));
	}

	/** From the origin through the HTTP client - a miss, the bypass, an include fetch. */
	@Test
	public void theListedCookiesAreDroppedAndTheSitesPass() {
		OriginCookieStrip.install(OriginCookieStrip.parse(CDN));

		Header[] origin = {
				new BasicHeader("Set-Cookie", "cdn_bot=abc; path=/; domain=.example.com; HttpOnly; Secure"),
				new BasicHeader("Set-Cookie", "JSESSIONID=42; Path=/; HttpOnly"),
				new BasicHeader("Set-Cookie", "cdn_ruid=r; path=/"),
				new BasicHeader("Content-Type", "text/html"),
		};

		Map<String, List<String>> headers = FCUtils.revertHeaders(origin);

		assertEquals(List.of("JSESSIONID=42; Path=/; HttpOnly"), headers.get("Set-Cookie"));
		assertEquals(List.of("text/html"), headers.get("Content-Type"));
	}

	/** Every Set-Cookie dropped leaves no Set-Cookie at all - never an empty value list. */
	@Test
	public void droppingEveryCookieLeavesNoSetCookie() {
		OriginCookieStrip.install(OriginCookieStrip.parse(CDN));

		Map<String, List<String>> headers = FCUtils.revertHeaders(new Header[] {
				new BasicHeader("Set-Cookie", "cdn_bot=abc"), new BasicHeader("Content-Type", "text/html") });

		assertFalse(headers.toString(), headers.containsKey("Set-Cookie"));
	}

	/** The filter-mode read: the same drop. */
	@Test
	public void aFilterModeResponseDropsTheSame() {
		OriginCookieStrip.install(OriginCookieStrip.parse(CDN));

		HttpServletResponse response = mock(HttpServletResponse.class);
		when(response.getHeaderNames()).thenReturn(List.of("Set-Cookie", "Content-Type"));
		when(response.getHeader("Set-Cookie")).thenReturn("cdn_uid=u; path=/");
		when(response.getHeader("Content-Type")).thenReturn("text/html");

		Map<String, List<String>> headers = FCUtils.revertHeaders(response);

		assertNull(headers.get("Set-Cookie"));
		assertEquals(List.of("text/html"), headers.get("Content-Type"));
	}
}
