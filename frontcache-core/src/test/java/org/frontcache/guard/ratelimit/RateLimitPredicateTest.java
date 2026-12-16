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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;

import jakarta.servlet.http.HttpServletRequest;

import org.frontcache.core.ClientIpResolver;
import org.frontcache.core.FCHeaders;
import org.frontcache.core.RequestContext;
import org.frontcache.guard.GuardRule;
import org.frontcache.guard.GuardRuleParser;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * The rate predicate against whole requests: what it counts, and - mostly - what it must NOT count.
 *
 * This is the one guard predicate with a side effect, and every one of the cases below is silent
 * when it is wrong: a probe or an include quietly spending a real visitor's budget looks exactly
 * like normal operation until someone is refused for no reason.
 */
public class RateLimitPredicateTest {

	private final GuardRuleParser parser = new GuardRuleParser(Collections.<String>emptySet());

	@Before
	public void setUp() {
		GuardRateLimiterRegistry.reset();
		// no trusted proxies: the socket peer is the key, which is what the stand-in request supplies
		ClientIpResolver.install(new ClientIpResolver("", "X-Forwarded-For"));
	}

	@After
	public void tearDown() {
		GuardRateLimiterRegistry.reset();
		ClientIpResolver.reload();
	}

	// ---- what it counts -------------------------------------------------------------------------

	@Test
	public void aClientOverTheLimitMatchesAndCarriesRetryAfter() {
		GuardRule rule = bound(parser, "ip-flood | rate:3/1m | reject:429 Too Many Requests");

		for (int i = 0; i < 3; i++)
			assertFalse("request " + (i + 1) + " is within the limit", rule.matches(toplevel("203.0.113.7")));

		RequestContext overLimit = toplevel("203.0.113.7");
		assertTrue(rule.matches(overLimit));
		assertTrue("Retry-After must be set for the 429", 0 < overLimit.getGuardRetryAfterSeconds());
		assertTrue("and must not exceed the window", 60 >= overLimit.getGuardRetryAfterSeconds());
	}

	@Test
	public void eachClientHasItsOwnBudget() {
		GuardRule rule = bound(parser, "ip-flood | rate:2/1m | reject:429");

		rule.matches(toplevel("203.0.113.7"));
		rule.matches(toplevel("203.0.113.7"));
		assertTrue(rule.matches(toplevel("203.0.113.7")));

		assertFalse("a different client is untouched", rule.matches(toplevel("198.51.100.9")));
	}

	@Test
	public void aDryRunRuleStillCounts() {
		// dry-run is how a limit is sized before it enforces anything; one that did not count would
		// measure nothing at all
		GuardRule rule = bound(parser, "shadow | rate:2/1m | reject:429 | dry-run");

		assertTrue(rule.isDryRun());
		rule.matches(toplevel("203.0.113.7"));
		rule.matches(toplevel("203.0.113.7"));

		assertTrue("the third request is over the limit even in dry-run", rule.matches(toplevel("203.0.113.7")));
	}

	// ---- key=prefix (2.16.0) ------------------------------------------------------------------------

	@Test
	public void anIpv6ClientRotatingThroughItsSixtyFourIsOneClientUnderPrefix() {
		// the how-to's "largest known gap": every request from a new address of one /64
		GuardRule byAddress = bound(parser, "v6-by-ip | rate:3/1m | reject:429");
		GuardRule byNetwork = bound(parser, "v6-by-prefix | rate:3/1m key=prefix | reject:429");

		int refusedByAddress = 0;
		int refusedByNetwork = 0;
		for (int i = 1; i <= 300; i++)
		{
			String address = "2001:db8:1:2::" + Integer.toHexString(i);
			if (byAddress.matches(toplevel(address)))
				refusedByAddress++;
			if (byNetwork.matches(toplevel(address)))
				refusedByNetwork++;
		}

		assertEquals("one counter per address: never counted twice", 0, refusedByAddress);
		assertEquals("one counter for the /64: everything past the third refused", 297, refusedByNetwork);
		assertFalse("the next /64 has a budget of its own", byNetwork.matches(toplevel("2001:db8:1:3::1")));
	}

	@Test
	public void prefixCountsAnIpv4TwentyFourAsOne() {
		GuardRule rule = bound(parser, "v4-net | rate:2/1m key=prefix | reject:429");

		assertFalse(rule.matches(toplevel("203.0.113.7")));
		assertFalse(rule.matches(toplevel("203.0.113.8")));
		assertTrue("a third address of the /24 is over the network's limit", rule.matches(toplevel("203.0.113.9")));
		assertFalse("another /24 is untouched", rule.matches(toplevel("203.0.114.9")));
	}

	@Test
	public void prefixWidthsAreTheRules() {
		GuardRule rule = bound(parser, "v4-net | rate:1/1m key=prefix:16,48 | reject:429");

		assertFalse(rule.matches(toplevel("10.1.0.1")));
		assertTrue("one /16", rule.matches(toplevel("10.1.200.1")));
		assertFalse(rule.matches(toplevel("2001:db8:1:1::1")));
		assertTrue("one /48", rule.matches(toplevel("2001:db8:1:ff::1")));
	}

	@Test
	public void aPrefixRuleAndAnAddressRuleKeepTheirOwnCounters() {
		// the docs' recipe: a looser per-network rule beside the per-address one
		GuardRule perAddress = bound(parser, "per-ip | rate:2/1m | reject:429");
		GuardRule perNetwork = bound(parser, "per-net | rate:4/1m key=prefix | reject:429");

		for (String address : new String[] { "203.0.113.1", "203.0.113.2", "203.0.113.3", "203.0.113.4" })
		{
			assertFalse(perAddress.matches(toplevel(address)));
			assertFalse(perNetwork.matches(toplevel(address)));
		}
		assertTrue("the network's fifth", perNetwork.matches(toplevel("203.0.113.5")));
		assertFalse("while that address has used one of its own two", perAddress.matches(toplevel("203.0.113.5")));
	}

	@Test
	public void aChangedKeyRebuildsTheCounter() {
		GuardRule before = bound(parser, "flood | rate:2/1m | reject:429");
		before.matches(toplevel("203.0.113.7"));
		before.matches(toplevel("203.0.113.7"));
		assertTrue(before.matches(toplevel("203.0.113.7")));

		GuardRule after = bound(new GuardRuleParser(Collections.<String>emptySet()), "flood | rate:2/1m key=prefix | reject:429");

		assertFalse("counts of one keyspace mean nothing in another, so they reset", after.matches(toplevel("203.0.113.7")));
		assertEquals(1, GuardRateLimiterRegistry.getLimiters().size());
		assertEquals("prefix", GuardRateLimiterRegistry.getLimiters().iterator().next().getKey());
	}

	@Test
	public void anUnchangedKeyKeepsItsCountsAcrossAReload() {
		GuardRule before = bound(parser, "flood | rate:2/1m key=prefix | reject:429");
		before.matches(toplevel("203.0.113.7"));
		before.matches(toplevel("203.0.113.8"));

		GuardRule after = bound(new GuardRuleParser(Collections.<String>emptySet()), "flood | rate:2/1m key=prefix | reject:429");

		assertTrue("the network is still over its limit after the reload", after.matches(toplevel("203.0.113.9")));
	}

	// ---- key=ip-ua, header:, cookie: (2.16.0, K2) ------------------------------------------------------

	@Test
	public void ipUaGivesEachBrowserBehindOneAddressItsOwnBudget() {
		// a NAT: one address, several people - the presence proposal's section 7.2
		GuardRule rule = bound(parser, "nat | rate:2/1m key=ip-ua | reject:429");

		for (String ua : new String[] { "Firefox/1", "Chrome/2", "Safari/3" })
		{
			assertFalse(rule.matches(RateKeyRequests.from("203.0.113.7").userAgent(ua).context()));
			assertFalse(rule.matches(RateKeyRequests.from("203.0.113.7").userAgent(ua).context()));
		}
		assertTrue("one browser's third", rule.matches(RateKeyRequests.from("203.0.113.7").userAgent("Chrome/2").context()));
		assertFalse("the same User-Agent elsewhere is another client",
				rule.matches(RateKeyRequests.from("198.51.100.9").userAgent("Chrome/2").context()));
	}

	@Test
	public void aHeaderKeyCountsOneValueFromEveryAddress() {
		GuardRule rule = bound(parser, "api | rate:3/1m key=header:X-Api-Key | reject:429");

		for (String address : new String[] { "203.0.113.1", "198.51.100.2", "2001:db8::3" })
			assertFalse(rule.matches(RateKeyRequests.from(address).header("X-Api-Key", "tenant-a").context()));
		assertTrue("the key's fourth, from a fourth address",
				rule.matches(RateKeyRequests.from("192.0.2.4").header("x-api-key", "tenant-a").context()));
		assertFalse("another key has its own budget, from the same address",
				rule.matches(RateKeyRequests.from("192.0.2.4").header("X-Api-Key", "tenant-b").context()));
	}

	@Test
	public void aRequestWithoutTheHeaderIsCountedByItsAddress() {
		GuardRule rule = bound(parser, "api | rate:2/1m key=header:X-Api-Key | reject:429");

		assertFalse(rule.matches(RateKeyRequests.from("203.0.113.7").context()));
		assertFalse(rule.matches(RateKeyRequests.from("203.0.113.7").header("X-Api-Key", "").context()));
		assertTrue("leaving the header off is not the way out of the rule",
				rule.matches(RateKeyRequests.from("203.0.113.7").context()));
		assertFalse("with a key the client has the key's budget",
				rule.matches(RateKeyRequests.from("203.0.113.7").header("X-Api-Key", "k").context()));
	}

	@Test
	public void aCookieKeyCountsOneSessionAndARequestWithoutItByAddress() {
		GuardRule rule = bound(parser, "cart | rate:2/1m key=cookie:sid | reject:429");

		assertFalse(rule.matches(RateKeyRequests.from("203.0.113.1").cookie("sid", "s-1").context()));
		assertFalse(rule.matches(RateKeyRequests.from("203.0.113.2").cookie("sid", "s-1").context()));
		assertTrue("one session from a third address", rule.matches(RateKeyRequests.from("203.0.113.3").cookie("sid", "s-1").context()));

		assertFalse(rule.matches(RateKeyRequests.from("198.51.100.9").context()));
		assertFalse(rule.matches(RateKeyRequests.from("198.51.100.9").cookie("other", "x").context()));
		assertTrue("no session: the address", rule.matches(RateKeyRequests.from("198.51.100.9").context()));
	}

	@Test
	public void aClientChosenKeyNeverCountsAnInclude() {
		GuardRule rule = bound(parser, "api | rate:1/1m key=header:X-Api-Key | reject:429");

		for (int i = 0; i < 5; i++)
			assertFalse(rule.matches(RateKeyRequests.from("203.0.113.7").header("X-Api-Key", "k").include().context()));
		assertFalse("the visitor's own budget is intact",
				rule.matches(RateKeyRequests.from("203.0.113.7").header("X-Api-Key", "k").context()));
	}

	// ---- key=ja4 (2.16.0, K3) -----------------------------------------------------------------------

	private static final String TOOL = "t13d1715h2_5b57614c22b0_3d5424432f57";
	private static final String OTHER_TOOL = "t12d1209h1_d34a8e72043a_b39be8c56a14";

	@Test
	public void ja4CountsOneListedStackAcrossARotatingPool() {
		GuardRule rule = bound(parser, "tools | ja4:t13d1715h2_*_*,t12* ; rate:3/1m key=ja4 | reject:429");

		for (String address : new String[] { "203.0.113.1", "198.51.100.2", "2001:db8::3" })
			assertFalse(rule.matches(RateKeyRequests.from(address).ja4(TOOL).context()));
		assertTrue("the stack's fourth, from a fourth address",
				rule.matches(RateKeyRequests.from("192.0.2.4").ja4(TOOL).context()));
		assertFalse("another listed stack has its own budget, from the same address",
				rule.matches(RateKeyRequests.from("192.0.2.4").ja4(OTHER_TOOL).context()));
	}

	@Test
	public void ja4CountsNothingTheRulesPredicateDoesNotName() {
		GuardRule rule = bound(parser, "tools | ja4:t12* ; rate:1/1m key=ja4 | reject:429");

		for (int i = 0; i < 5; i++)
		{
			assertFalse("a browser's stack is not the rule's", rule.matches(RateKeyRequests.from("203.0.113.7").ja4(TOOL).context()));
			assertFalse("no trusted fingerprint: the rule has no answer, and counts nothing",
					rule.matches(RateKeyRequests.from("203.0.113.7").header("X-JA4", OTHER_TOOL).context()));
			assertFalse("an include has no fingerprint", rule.matches(RateKeyRequests.from("203.0.113.7").include().context()));
		}
		assertFalse("the listed stack's budget is intact", rule.matches(RateKeyRequests.from("203.0.113.7").ja4(OTHER_TOOL).context()));
		assertTrue(rule.matches(RateKeyRequests.from("198.51.100.9").ja4(OTHER_TOOL).context()));
	}

	// ---- what it must not count ------------------------------------------------------------------

	@Test
	public void aLoadTimeProbeCountsNothing() {
		// GuardRuleEngine calls rule.matches(probe) for redirect-loop detection and the exemption
		// self-check; those synthetic requests must not spend a real client's budget
		GuardRule rule = bound(parser, "ip-flood | rate:1/1m | reject:429");

		RequestContext probe = toplevel("203.0.113.7");
		probe.setGuardProbe();

		for (int i = 0; i < 10; i++)
			assertFalse(rule.matches(probe));

		assertFalse("a real request afterwards still has its full budget", rule.matches(toplevel("203.0.113.7")));
	}

	@Test
	public void includesCountNothingUnderTheDefaultScope() {
		// an include re-enters the engine carrying the ORIGINAL visitor's address, so metering them
		// would spend a visitor's budget once per fragment of the page they asked for
		GuardRule rule = bound(parser, "ip-flood | rate:1/1m | reject:429");

		for (int i = 0; i < 10; i++)
		{
			assertFalse(rule.matches(context("203.0.113.7", FCHeaders.COMPONENT_INCLUDE)));
			assertFalse(rule.matches(context("203.0.113.7", FCHeaders.COMPONENT_ASYNC_INCLUDE)));
		}

		assertFalse("the visitor's own budget is intact", rule.matches(toplevel("203.0.113.7")));
	}

	@Test
	public void scopeAllCountsIncludesToo() {
		GuardRule rule = bound(parser, "all-traffic | rate:1/1m scope=all | reject:429");

		assertFalse(rule.matches(context("203.0.113.7", FCHeaders.COMPONENT_INCLUDE)));
		assertTrue(rule.matches(context("203.0.113.7", FCHeaders.COMPONENT_INCLUDE)));
	}

	@Test
	public void anEarlierPredicateThatDoesNotMatchCountsNothing() {
		// short-circuit evaluation is what scopes the counter: only requests the rest of the
		// condition selected are ever metered
		GuardRule rule = bound(parser, "search-flood | uri~^/search ; rate:1/1m | reject:429");

		for (int i = 0; i < 10; i++)
		{
			RequestContext elsewhere = toplevel("203.0.113.7");
			elsewhere.setRequestURI("/en/welcome.htm");
			assertFalse(rule.matches(elsewhere));
		}

		RequestContext onSearch = toplevel("203.0.113.7");
		onSearch.setRequestURI("/search");
		assertFalse("first search request is within the limit", rule.matches(onSearch));
	}

	@Test
	public void anUnresolvableAddressIsNotMetered() {
		GuardRule rule = bound(parser, "ip-flood | rate:1/1m | reject:429");

		RequestContext noRequest = new RequestContext();
		noRequest.setRequestType(FCHeaders.COMPONENT_TOPLEVEL);
		noRequest.setRequestURI("/");
		noRequest.setRequestQueryString("");

		for (int i = 0; i < 10; i++)
			assertFalse("no request behind the context - fail open", rule.matches(noRequest));
	}

	// ---- counters outlive a reload ---------------------------------------------------------------

	@Test
	public void countsSurviveARuleReload() {
		// otherwise an operator editing an unrelated rule during an attack hands every attacker a
		// fresh window
		GuardRule before = bound(parser, "ip-flood | rate:2/1m | reject:429");
		before.matches(toplevel("203.0.113.7"));
		before.matches(toplevel("203.0.113.7"));

		GuardRule after = bound(parser, "ip-flood | rate:2/1m | reject:429"); // same file, re-read

		assertTrue("the client is still over its limit after the reload", after.matches(toplevel("203.0.113.7")));
	}

	@Test
	public void aChangedLimitRebuildsTheCounter() {
		GuardRule before = bound(parser, "ip-flood | rate:2/1m | reject:429");
		before.matches(toplevel("203.0.113.7"));
		before.matches(toplevel("203.0.113.7"));

		GuardRule widened = bound(parser, "ip-flood | rate:100/1m | reject:429");

		assertFalse("counts cannot be reinterpreted under a new limit, so they reset",
				widened.matches(toplevel("203.0.113.7")));
		assertEquals(1, GuardRateLimiterRegistry.getLimiters().size());
	}

	/** A rule as the engine runs it: parsed, then bound to its counter at load - the parser binds nothing. */
	private static GuardRule bound(GuardRuleParser parser, String line) {
		GuardRule rule = parser.parse(line);
		rule.bindCounters();
		return rule;
	}

	// ---- stand-in request ---------------------------------------------------------------------------

	private static RequestContext toplevel(String remoteAddr) {
		return context(remoteAddr, FCHeaders.COMPONENT_TOPLEVEL);
	}

	private static RequestContext context(final String remoteAddr, String requestType) {
		RequestContext context = new RequestContext();
		context.setRequestType(requestType);
		context.setRequestURI("/search");
		context.setRequestQueryString("");
		context.setFrontCacheHost("www.example.com");

		context.setRequest((HttpServletRequest) Proxy.newProxyInstance(
				RateLimitPredicateTest.class.getClassLoader(),
				new Class[] { HttpServletRequest.class },
				new InvocationHandler() {
					@Override
					public Object invoke(Object proxy, Method method, Object[] args) {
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
					}
				}));

		return context;
	}

}
