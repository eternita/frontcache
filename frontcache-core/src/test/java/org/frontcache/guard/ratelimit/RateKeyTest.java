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
package org.frontcache.guard.ratelimit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Proxy;
import java.util.Collections;

import jakarta.servlet.http.HttpServletRequest;

import org.frontcache.core.Cidr;
import org.frontcache.core.ClientIpResolver;
import org.frontcache.core.FCHeaders;
import org.frontcache.core.RequestContext;
import org.frontcache.guard.GuardConfigException;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * {@code key=} (2.16.0): what a counter counts a request by. The two things silent when broken are that {@code ip} is
 * hashed exactly as before - or an upgrade hands every client a fresh window - and that a network is the same string
 * for every address in it.
 */
public class RateKeyTest {

	@Before
	public void setUp() {
		ClientIpResolver.install(new ClientIpResolver("", "X-Forwarded-For"));
	}

	@After
	public void tearDown() {
		ClientIpResolver.reload();
	}

	// ---- parsing ------------------------------------------------------------------------------------

	@Test
	public void ipIsTheDefaultAndTheSameObject() {
		assertSame(RateKey.ADDRESS, RateKey.parse("ip", "rate:1/1m key=ip"));
		assertEquals("ip", RateKey.ADDRESS.toString());
		assertEquals(RateKey.IP, RateKey.ADDRESS.kind());
		assertTrue(RateKey.ADDRESS.isAddress());
	}

	@Test
	public void prefixDefaultsToTwentyFourAndSixtyFour() {
		RateKey key = RateKey.parse("prefix", "rate:1/1m key=prefix");
		assertEquals(24, key.getV4Bits());
		assertEquals(64, key.getV6Bits());
		assertEquals("written back as it was", "prefix", key.toString());
		assertEquals(RateKey.PREFIX, key.kind());
		assertEquals(key, RateKey.parse("prefix:24,64", "x"));
	}

	@Test
	public void prefixWidthsAreParsedAndWrittenBack() {
		RateKey key = RateKey.parse("prefix:22,56", "rate:1/1m key=prefix:22,56");
		assertEquals(22, key.getV4Bits());
		assertEquals(56, key.getV6Bits());
		assertEquals("prefix:22,56", key.toString());
		assertEquals(key, RateKey.parse(key.toString(), "x"));
		assertNotEquals(key, RateKey.parse("prefix", "x"));
	}

	@Test
	public void widthsOutOfRangeAndUnknownKeysAreRefused() {
		for (String value : new String[] { "prefix:15,64", "prefix:33,64", "prefix:24,31", "prefix:24,129", "prefix:24",
				"prefix:a,64", "prefix:", "network", "IP", "IP-UA", "JA4", "ja4:", "ja4s", "header", "header:", "header:X Api", "header:a/b",
				"cookie:", "cookie:a;b", "cookie:" + "x".repeat(65), "" })
			try {
				RateKey.parse(value, "rate:1/1m key=" + value);
				fail("key=" + value + " must be refused");
			} catch (GuardConfigException expected) {
				assertTrue(expected.getMessage(), expected.getMessage().contains("rate:1/1m key=" + value));
			}
	}

	@Test
	public void theClientChosenKindsParseAndWriteBack() {
		RateKey ipUa = RateKey.parse("ip-ua", "x");
		assertEquals("ip-ua", ipUa.toString());
		assertEquals(RateKey.IP_UA, ipUa.kind());

		RateKey header = RateKey.parse("header:X-Api-Key", "x");
		assertEquals("header:X-Api-Key", header.toString());
		assertEquals("X-Api-Key", header.getName());
		assertEquals(RateKey.HEADER, header.kind());
		assertEquals("a header's name is case-insensitive", "header:x-api-key", header.id());
		assertEquals(header, RateKey.parse("header:x-api-KEY", "x"));

		RateKey cookie = RateKey.parse("cookie:JSESSIONID", "x");
		assertEquals("cookie:JSESSIONID", cookie.toString());
		assertEquals(RateKey.COOKIE, cookie.kind());
		assertNotEquals("a cookie's name is not", cookie, RateKey.parse("cookie:jsessionid", "x"));

		RateKey ja4 = RateKey.parse("ja4", "x");
		assertEquals("ja4", ja4.toString());
		assertEquals(RateKey.JA4, ja4.kind());
		assertEquals("ja4", ja4.id());
		assertTrue("ja4 needs a ja4 predicate beside it", ja4.needsFingerprintPredicate());

		for (RateKey key : new RateKey[] { ipUa, header, cookie, ja4 })
			assertTrue(key + " is the client's to choose", key.isClientChosen());
		for (RateKey key : new RateKey[] { RateKey.ADDRESS, RateKey.parse("prefix", "x") })
			assertTrue(key + " is not", !key.isClientChosen());
		for (RateKey key : new RateKey[] { RateKey.ADDRESS, RateKey.parse("prefix", "x"), ipUa, header, cookie })
			assertTrue(key + " needs no ja4 predicate", !key.needsFingerprintPredicate());
	}

	@Test
	public void theFingerprintHeaderIsNoKey() {
		String original = org.frontcache.FCConfig.getProperty(org.frontcache.core.TlsFingerprint.HEADER_PROPERTY, "");
		org.frontcache.FCConfig.setProperty(org.frontcache.core.TlsFingerprint.HEADER_PROPERTY, "X-JA4");
		org.frontcache.core.TlsFingerprint.reload();
		try {
			RateKey.parse("header:x-ja4", "rate:1/1m key=header:x-ja4");
			fail("the raw fingerprint header is any client's to send");
		} catch (GuardConfigException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains(org.frontcache.core.TlsFingerprint.HEADER_PROPERTY));
		} finally {
			org.frontcache.FCConfig.setProperty(org.frontcache.core.TlsFingerprint.HEADER_PROPERTY, original);
			org.frontcache.core.TlsFingerprint.install(null);
		}
	}

	// ---- the network ----------------------------------------------------------------------------------

	@Test
	public void anIpv4AddressIsMaskedToItsNetwork() {
		assertEquals("203.0.113.0/24", Cidr.network("203.0.113.7", 24, 64));
		assertEquals("203.0.112.0/22", Cidr.network("203.0.115.250", 22, 64));
		assertEquals("203.0.113.7/32", Cidr.network("203.0.113.7", 32, 64));
		assertEquals("10.1.0.0/16", Cidr.network("10.1.255.255", 16, 64));
	}

	@Test
	public void anIpv6AddressIsMaskedToItsNetwork() {
		assertEquals("2001:db8:1:2:0:0:0:0/64", Cidr.network("2001:db8:1:2:aaaa:bbbb:cccc:dddd", 24, 64));
		assertEquals("2001:db8:1:0:0:0:0:0/48", Cidr.network("2001:db8:1:2::1", 24, 48));
		assertEquals("2001:db8:1:0:0:0:0:0/56", Cidr.network("2001:db8:1:ff::1", 24, 56));
		assertEquals("2001:db8:0:0:0:0:0:1/128", Cidr.network("2001:db8::1", 24, 128));
		assertEquals("every spelling of one network is one string", Cidr.network("2001:DB8:1:2::9", 24, 64),
				Cidr.network("[2001:db8:1:2:0:0:0:1]", 24, 64));
	}

	@Test
	public void anIpv4MappedAddressIsMaskedAsIpv4() {
		assertEquals("203.0.113.0/24", Cidr.network("::ffff:203.0.113.7", 24, 64));
	}

	@Test
	public void aHostNameIsNeverResolved() {
		assertNull(Cidr.network("localhost", 24, 64));
		assertNull(Cidr.network("example.com", 24, 64));
		assertNull(Cidr.network(null, 24, 64));
	}

	// ---- what is hashed -------------------------------------------------------------------------------

	@Test
	public void ipHashesTheBareAddressAsBefore2_16() {
		// an upgraded node's counts are found again only if the string is byte for byte the one it hashed before
		assertEquals("203.0.113.7", RateKey.ADDRESS.keyOf(request("203.0.113.7")));
		assertEquals(request("203.0.113.7").getRateLimitKey(), RateKey.ADDRESS.keyOf(request("203.0.113.7")));
		assertNull(RateKey.ADDRESS.networkOf(request("203.0.113.7")));
	}

	@Test
	public void prefixHashesTheTaggedNetwork() {
		RateKey prefix = RateKey.parse("prefix", "x");
		assertEquals("p|203.0.113.0/24", prefix.keyOf(request("203.0.113.7")));
		assertEquals(prefix.keyOf(request("203.0.113.7")), prefix.keyOf(request("203.0.113.200")));
		assertNotEquals(prefix.keyOf(request("203.0.113.7")), prefix.keyOf(request("203.0.114.7")));
		assertEquals("p|2001:db8:1:2:0:0:0:0/64", prefix.keyOf(request("2001:db8:1:2::77")));
		assertEquals("203.0.113.0/24", prefix.networkOf(request("203.0.113.7")));
	}

	@Test
	public void aNetworkIsNeverTheStringOfAnAddress() {
		// a /32 prefix counts one address, but in a keyspace of its own: a bucket's key is its identity
		assertNotEquals(RateKey.ADDRESS.keyOf(request("203.0.113.7")), RateKey.prefix(32, 128).keyOf(request("203.0.113.7")));
	}

	@Test
	public void ipUaHashesTheAddressAndTheUserAgent() {
		RateKey key = RateKey.parse("ip-ua", "x");
		assertEquals("u|203.0.113.7|Mozilla/5.0", key.keyOf(RateKeyRequests.from("203.0.113.7").userAgent("Mozilla/5.0").context()));
		assertEquals("no User-Agent is an empty one", "u|203.0.113.7|", key.keyOf(RateKeyRequests.from("203.0.113.7").context()));
		assertNotEquals(key.keyOf(RateKeyRequests.from("203.0.113.7").userAgent("A").context()),
				key.keyOf(RateKeyRequests.from("203.0.113.7").userAgent("B").context()));
		assertNull(key.networkOf(RateKeyRequests.from("203.0.113.7").context()));
	}

	@Test
	public void aHeaderKeyHashesTheValueAndAMissingOneTheAddress() {
		RateKey key = RateKey.parse("header:X-Api-Key", "x");
		String a = key.keyOf(RateKeyRequests.from("203.0.113.7").header("x-api-key", "k-1").context());
		assertEquals("h|x-api-key|k-1", a);
		assertEquals("one value from another address is one key", a,
				key.keyOf(RateKeyRequests.from("198.51.100.9").header("X-API-KEY", "k-1").context()));
		assertNotEquals(a, key.keyOf(RateKeyRequests.from("203.0.113.7").header("X-Api-Key", "k-2").context()));
		assertEquals("absent: the address - leaving it off is no way out", "203.0.113.7",
				key.keyOf(RateKeyRequests.from("203.0.113.7").context()));
		assertEquals("empty: the address too", "203.0.113.7",
				key.keyOf(RateKeyRequests.from("203.0.113.7").header("X-Api-Key", "").context()));
	}

	@Test
	public void aCookieKeyHashesTheValueAndAMissingOneTheAddress() {
		RateKey key = RateKey.parse("cookie:sid", "x");
		assertEquals("c|sid|s-1", key.keyOf(RateKeyRequests.from("203.0.113.7").cookie("sid", "s-1").context()));
		assertEquals("203.0.113.7", key.keyOf(RateKeyRequests.from("203.0.113.7").cookie("other", "s-1").context()));
		assertEquals("203.0.113.7", key.keyOf(RateKeyRequests.from("203.0.113.7").cookie("SID", "s-1").context()));
		assertEquals("203.0.113.7", key.keyOf(RateKeyRequests.from("203.0.113.7").cookie("sid", "").context()));
	}

	@Test
	public void aJa4KeyHashesTheTrustedFingerprintAndNoneTheAddress() {
		RateKey key = RateKey.parse("ja4", "x");
		String a = key.keyOf(RateKeyRequests.from("203.0.113.7").ja4("t13d1715h2_5b57614c22b0_3d5424432f57").context());
		assertEquals("j|t13d1715h2_5b57614c22b0_3d5424432f57", a);
		assertEquals("one stack from another address is one key - a rotating pool is one client", a,
				key.keyOf(RateKeyRequests.from("2001:db8::9").ja4("t13d1715h2_5b57614c22b0_3d5424432f57").context()));
		assertNotEquals(a, key.keyOf(RateKeyRequests.from("203.0.113.7").ja4("t13d1516h2_8daaf6152771_02713d6af862").context()));
		assertEquals("no trusted fingerprint: the address", "203.0.113.7",
				key.keyOf(RateKeyRequests.from("203.0.113.7").context()));
		assertEquals("the raw header is never read - only what TlsFingerprint resolved", "203.0.113.7",
				key.keyOf(RateKeyRequests.from("203.0.113.7").header("X-JA4", "t13d1715h2_5b57614c22b0_3d5424432f57").context()));
		assertNull(key.networkOf(RateKeyRequests.from("203.0.113.7").ja4("t13d1715h2_5b57614c22b0_3d5424432f57").context()));
	}

	@Test
	public void aValueNeverHashesAsAnAddressOrAnotherKind() {
		RequestContext context = RateKeyRequests.from("203.0.113.7").header("X-Api-Key", "203.0.113.7")
				.cookie("sid", "203.0.113.7").userAgent("203.0.113.7").ja4("t13d1715h2_5b57614c22b0_3d5424432f57").context();
		java.util.Set<String> keys = new java.util.HashSet<String>();
		for (String value : new String[] { "ip", "prefix:32,128", "ip-ua", "header:X-Api-Key", "cookie:sid", "ja4" })
			keys.add(RateKey.parse(value, "x").keyOf(context));
		assertEquals("six kinds, six keyspaces: " + keys, 6, keys.size());
	}

	@Test
	public void anUndecidableAddressIsNotCounted() {
		RequestContext noRequest = new RequestContext();
		assertNull(RateKey.ADDRESS.keyOf(noRequest));
		assertNull(RateKey.parse("prefix", "x").keyOf(noRequest));
		assertNull(RateKey.parse("prefix", "x").networkOf(noRequest));
		assertNull(RateKey.parse("ip-ua", "x").keyOf(noRequest));
		assertNull("no request, no value and no address", RateKey.parse("header:X-Api-Key", "x").keyOf(noRequest));
		assertNull(RateKey.parse("cookie:sid", "x").keyOf(noRequest));
		assertNull("no fingerprint and no address", RateKey.parse("ja4", "x").keyOf(noRequest));
	}

	@Test
	public void theNetworkIsMemoizedPerWidth() {
		RequestContext context = request("203.0.113.7");
		assertEquals("203.0.113.0/24", context.getResolvedClientNetwork(24, 64));
		assertEquals("203.0.112.0/22", context.getResolvedClientNetwork(22, 64));
		assertEquals("203.0.113.0/24", context.getResolvedClientNetwork(24, 64));
	}

	static RequestContext request(String remoteAddr) {
		RequestContext context = new RequestContext();
		context.setRequestType(FCHeaders.COMPONENT_TOPLEVEL);
		context.setRequestURI("/");
		context.setRequestQueryString("");
		context.setRequest((HttpServletRequest) Proxy.newProxyInstance(RateKeyTest.class.getClassLoader(),
				new Class[] { HttpServletRequest.class }, (proxy, method, args) -> {
					switch (method.getName())
					{
					case "getRemoteAddr":
						return remoteAddr;
					case "getHeaders":
						return Collections.enumeration(Collections.<String>emptyList());
					case "getMethod":
						return "GET";
					default:
						return null;
					}
				}));
		return context;
	}

}
