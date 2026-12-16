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
				"prefix:a,64", "prefix:", "network", "IP", "header:X-Api-Key", "" })
			try {
				RateKey.parse(value, "rate:1/1m key=" + value);
				fail("key=" + value + " must be refused");
			} catch (GuardConfigException expected) {
				assertTrue(expected.getMessage(), expected.getMessage().contains("rate:1/1m key=" + value));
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
	public void anUndecidableAddressIsNotCounted() {
		RequestContext noRequest = new RequestContext();
		assertNull(RateKey.ADDRESS.keyOf(noRequest));
		assertNull(RateKey.parse("prefix", "x").keyOf(noRequest));
		assertNull(RateKey.parse("prefix", "x").networkOf(noRequest));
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
