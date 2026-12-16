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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Proxy;
import java.util.Collections;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.frontcache.core.ClientIpResolver;
import org.frontcache.core.FCHeaders;
import org.frontcache.core.RequestContext;
import org.frontcache.guard.GuardConfigException;
import org.frontcache.guard.GuardPredicate;
import org.frontcache.guard.GuardRule;
import org.frontcache.guard.GuardRuleParser;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * A deferred {@code rate:} rule ({@code count-if=}, 2.16.0, ideas O2) - parsed, then run as the engine runs it: the
 * rule matched on arrival ({@link GuardRule#matches}), and, for a request the guard let through,
 * {@link OutcomeCounts#settle} once it was served. The engine's own half - that {@code settle} is called from
 * {@code serve()} and nowhere else - is the e2e suite's ({@code StandaloneRateLimitOutcomeTests},
 * {@code FilterRateLimitOutcomeTests}).
 */
public class RateOutcomeCountingTest {

	private static final String CLIENT = "203.0.113.7";

	private final GuardRuleParser parser = new GuardRuleParser(Collections.<String>emptySet());

	@Before
	public void setUp() {
		GuardRateLimiterRegistry.reset();
		ClientIpResolver.install(new ClientIpResolver("", "X-Forwarded-For"));
	}

	@After
	public void tearDown() {
		GuardRateLimiterRegistry.reset();
		ClientIpResolver.reload();
	}

	// ---- parsing --------------------------------------------------------------------------------------

	@Test
	public void countIfMakesTheRuleDeferredAndIsReportedAsWritten() {
		RateLimitSpec spec = specOf(bound("scanner | rate:20/1m count-if=status:404 | reject:403"));
		assertTrue(spec.isDeferred());
		assertEquals("status:404", spec.countsId());
		assertEquals("rate:20/1m count-if=status:404", spec.getSource());

		RateLimitSpec arrivals = specOf(bound("flood | rate:20/1m | reject:429"));
		assertFalse(arrivals.isDeferred());
		assertEquals(RateLimitSpec.COUNTS_REQUESTS, arrivals.countsId());
	}

	@Test
	public void countIfGoesWithEveryOtherAttribute() {
		RateLimitSpec spec = specOf(bound("s | uri~^/login ; rate:10/10m key=prefix bucket=logins count-if=status:401,403 | reject:429"));
		assertEquals("logins", spec.getBucket());
		assertEquals(RateKey.PREFIX, spec.getKey().kind());
		assertEquals("status:401,403", spec.countsId());
	}

	@Test
	public void countIfIsRefusedTwiceAndWithScopeAll() {
		refused("s | rate:3/1m count-if=status:404 count-if=miss | reject:429", "repeated");
		refused("s | rate:3/1m scope=all count-if=status:404 | reject:429", "scope=all");
		refused("s | rate:3/1m count-if=status:503 | reject:429", "outage");
	}

	@Test
	public void aBucketCountsOneThing() {
		GuardRuleParser file = new GuardRuleParser(Collections.<String>emptySet());
		file.parse("a | uri~^/a ; rate:3/1m bucket=shared count-if=status:404 | reject:429");
		file.parse("b | uri~^/b ; rate:3/1m bucket=shared count-if=status:404 | reject:429"); // the same: fine
		try {
			file.parse("c | uri~^/c ; rate:3/1m bucket=shared | reject:429");
			fail("an arrival rule was let into a bucket counting answers");
		} catch (GuardConfigException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("rule 'a'") && e.getMessage().contains("bucket counts one thing"));
		}
		try {
			file.parse("d | uri~^/d ; rate:3/1m bucket=shared count-if=status:403 | reject:429");
			fail("another status was let into the bucket");
		} catch (GuardConfigException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("count-if=status:404"));
		}
	}

	@Test
	public void theRegistryRebuildsABucketWhoseCountIfChangedAndKeepsOneThatDidNot() {
		GuardRule first = bound("s | rate:3/1m count-if=status:404 | reject:429");
		WindowLimiter limiter = limiterOf(first);
		assertEquals("status:404", limiter.getCounts());

		assertSame("an unchanged rule keeps its counts across a reload", limiter,
				limiterOf(new GuardRuleParser(Collections.<String>emptySet()).parse("s | rate:3/1m count-if=status:404 | reject:429"), true));
		assertNotSame("a changed count-if starts afresh", limiter,
				limiterOf(new GuardRuleParser(Collections.<String>emptySet()).parse("s | rate:3/1m count-if=miss | reject:429"), true));
	}

	// ---- counting by the answer -------------------------------------------------------------------------

	@Test
	public void theLimitIsTheAnswersAClientMayHaveThenItsNextRequestIsRefused() {
		GuardRule rule = bound("scanner | rate:3/1m count-if=status:404 | reject:403");

		for (int i = 0; i < 10; i++)
			assertFalse("a 200 is not counted", serve(rule, request(), 200));
		for (int i = 0; i < 3; i++)
			assertFalse("404 number " + (i + 1) + " is let through", serve(rule, request(), 404));

		RequestContext next = request();
		assertTrue("the next request is refused, whatever it would have been", rule.matches(next));
		assertTrue("told when to come back", 0 < next.getGuardRetryAfterSeconds() && 60 >= next.getGuardRetryAfterSeconds());
		assertFalse("another client has its own budget", rule.matches(request("198.51.100.9")));
	}

	@Test
	public void aRequestTheGuardAnsweredIsNeverSettledSoItsOwnRefusalNeverFeedsIt() {
		// the engine settles only from serve(); a refused request never gets there. Here: the refusals are not settled,
		// and the count stays at the limit - one more 403 counted would change nothing visible, so look at the limiter
		GuardRule rule = bound("s | rate:2/1m count-if=status:403 | reject:403");
		serve(rule, request(), 403);
		serve(rule, request(), 403);
		for (int i = 0; i < 5; i++)
			assertTrue(rule.matches(request())); // refused: not served, not settled
		assertEquals("one crossing, nothing after it", 1, limiterOf(rule).getOverLimitCount());
	}

	@Test
	public void aDryRunRuleCountsAndRefusesNothing() {
		GuardRule rule = bound("shadow | rate:2/1m count-if=status:404 | reject:403 | dry-run");
		serve(rule, request(), 404);
		serve(rule, request(), 404);
		RequestContext over = request();
		assertTrue("over the limit, as a dry run reports it", rule.matches(over));
		over.setResponse(response(404, true));
		OutcomeCounts.settle(over, true); // a dry run is served - and its answer still counts, past the limit
		assertEquals(1, limiterOf(rule).getOverLimitCount());
	}

	@Test
	public void aFallbackIsNotTheClientsAnswer() {
		GuardRule rule = bound("s | rate:1/1m count-if=status:404 | reject:403");
		RequestContext served = request();
		served.setResponse(response(404, true));
		served.setFallbackUsed();
		assertFalse(rule.matches(served));
		OutcomeCounts.settle(served, true);
		assertFalse("a fallback settles nothing", rule.matches(request()));
	}

	@Test
	public void theStatusIsReadOnlyOnceTheAnswerIsKnown() {
		GuardRule rule = bound("s | rate:1/1m count-if=status:2xx | reject:403");

		// serving threw before anything was committed: the container's default 200 is not an answer
		RequestContext failed = request();
		failed.setResponse(response(200, false));
		assertFalse(rule.matches(failed));
		OutcomeCounts.settle(failed, false);
		assertFalse("an uncommitted status is not read", rule.matches(request()));

		// the client hung up after the headers: the answer it got is counted - hanging up is no way out of the rule
		RequestContext hungUp = request();
		hungUp.setResponse(response(200, true));
		assertFalse(rule.matches(hungUp));
		OutcomeCounts.settle(hungUp, false);
		assertTrue(rule.matches(request()));
	}

	@Test
	public void aMissIsCountedAndAHitIsNot() {
		GuardRule rule = bound("cache-buster | rate:2/1m count-if=miss | reject:429");
		for (int i = 0; i < 10; i++)
			assertFalse("a hit is free", serve(rule, request(), 200));

		for (int i = 0; i < 2; i++)
		{
			RequestContext miss = request();
			assertFalse(rule.matches(miss));
			miss.setResponse(response(200, true));
			miss.setToplevelMiss();
			OutcomeCounts.settle(miss, true);
		}
		assertTrue("two misses, then the next request is refused", rule.matches(request()));
	}

	@Test
	public void twoRulesOnOneBucketCountAnAnswerOnce() {
		GuardRuleParser file = new GuardRuleParser(Collections.<String>emptySet());
		GuardRule a = file.parse("a | rate:3/1m bucket=shared count-if=status:404 | reject:403");
		GuardRule b = file.parse("b | rate:3/1m bucket=shared count-if=status:404 | reject:403");
		a.bindCounters();
		b.bindCounters();

		for (int i = 0; i < 2; i++)
		{
			RequestContext context = request();
			assertFalse(a.matches(context));
			assertFalse(b.matches(context));
			context.setResponse(response(404, true));
			OutcomeCounts.settle(context, true);
		}
		assertFalse("two answers, counted once each: still below 3", a.matches(request()));
	}

	@Test
	public void aRequestSettlesOnceAndNoCopyCarriesItsCounts() {
		GuardRule rule = bound("s | rate:2/1m count-if=status:404 | reject:403");
		RequestContext context = request();
		assertFalse(rule.matches(context));
		context.setToplevelMiss();

		assertNull("an include's context carries none of the page's counts",
				context.forInclude(FCHeaders.COMPONENT_INCLUDE).get(RequestContext.GUARD_PENDING_COUNTS));
		assertNull(context.copy().get(RequestContext.GUARD_PENDING_COUNTS));
		assertFalse("nor its miss", context.copy().isToplevelMiss());
		assertFalse(context.forInclude(FCHeaders.COMPONENT_INCLUDE).isToplevelMiss());

		context.setResponse(response(404, true));
		OutcomeCounts.settle(context, true);
		OutcomeCounts.settle(context, true);
		assertFalse("settled twice, counted once", rule.matches(request()));
	}

	@Test
	public void anIncludeAndAProbeLeaveNothingToSettle() {
		GuardRule rule = bound("s | rate:1/1m count-if=status:404 | reject:403");

		RequestContext include = request();
		include.setRequestType(FCHeaders.COMPONENT_INCLUDE);
		assertFalse(rule.matches(include));
		assertNull(include.get(RequestContext.GUARD_PENDING_COUNTS));

		RequestContext probe = request();
		probe.setGuardProbe();
		assertFalse(rule.matches(probe));
		assertNull(probe.get(RequestContext.GUARD_PENDING_COUNTS));
	}

	@Test
	public void anArrivalRuleLeavesNothingToSettle() {
		GuardRule rule = bound("flood | rate:5/1m | reject:429");
		RequestContext context = request();
		rule.matches(context);
		assertNull(context.get(RequestContext.GUARD_PENDING_COUNTS));
	}

	// ---- cost=origin-time ----------------------------------------------------------------------------

	@Test
	public void costOriginTimeTakesATimeLimitAndIsDeferred() {
		RateLimitSpec spec = specOf(bound("heavy | uri~^/search ; rate:20s/1m cost=origin-time | reject:429"));
		assertTrue(spec.isDeferred());
		assertTrue(spec.isOriginTime());
		assertEquals(20_000, spec.getLimit());
		assertEquals("origin-time", spec.countsId());
		assertEquals("origin-time", spec.countsKind());
		assertEquals("rate:20s/1m cost=origin-time", spec.getSource());

		assertEquals(500, specOf(bound("a | rate:500ms/1m cost=origin-time | reject:429")).getLimit());
		assertEquals(120_000, specOf(bound("b | rate:2m/1h cost=origin-time | reject:429")).getLimit());
		assertEquals(WindowLimiter.MAX_LIMIT,
				specOf(bound("c | rate:" + WindowLimiter.MAX_LIMIT + "ms/1h cost=origin-time | reject:429")).getLimit());
		assertEquals("origin-time+miss",
				specOf(bound("d | rate:5s/1m count-if=miss cost=origin-time | reject:429")).countsId());
		assertFalse("cost=request is the default", specOf(bound("e | rate:5/1m cost=request | reject:429")).isDeferred());
	}

	@Test
	public void aTimeLimitAndCostOriginTimeGoTogether() {
		refused("s | rate:20/1m cost=origin-time | reject:429", "the limit is a time");
		refused("s | rate:20s/1m | reject:429", "a time limit needs cost=origin-time");
		refused("s | rate:18m/1h cost=origin-time | reject:429", "at most 17m28s");
		refused("s | rate:" + (WindowLimiter.MAX_LIMIT + 1) + "ms/1h cost=origin-time | reject:429", "at most 17m28s");
		refused("s | rate:0ms/1m cost=origin-time | reject:429", "at least 1ms");
		refused("s | rate:xs/1m cost=origin-time | reject:429", "not a time");
		refused("s | rate:20s/1m cost=bytes | reject:429", "unknown cost");
		refused("s | rate:20s/1m cost=origin-time cost=origin-time | reject:429", "repeated");
		refused("s | rate:20s/1m scope=all cost=origin-time | reject:429", "scope=all");
	}

	@Test
	public void aBucketAddsOneKindOfAmount() {
		GuardRuleParser file = new GuardRuleParser(Collections.<String>emptySet());
		file.parse("a | uri~^/a ; rate:20s/1m bucket=shared cost=origin-time | reject:429");
		try {
			file.parse("b | uri~^/b ; rate:20/1m bucket=shared | reject:429");
			fail("requests were let into a bucket adding milliseconds");
		} catch (GuardConfigException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("cost=origin-time"));
		}
	}

	@Test
	public void theOriginsMillisecondsAreAddedAndTheRequestAfterTheLimitIsRefused() {
		GuardRule rule = bound("heavy | rate:1s/1m cost=origin-time | reject:429");

		assertFalse(serveCosting(rule, 600));
		assertFalse("600 + 300 ms: below the second", serveCosting(rule, 300));
		assertFalse("a hit costs nothing", serveCosting(rule, 0));
		assertFalse("this one takes the client to 1 s - and is served", serveCosting(rule, 200));
		assertTrue("the next request is refused, whatever it would cost", rule.matches(request()));
		assertEquals(1, limiterOf(rule).getOverLimitCount());
	}

	@Test
	public void aCheapClientIsNeverRefusedHoweverOftenItAsks() {
		GuardRule rule = bound("heavy | rate:1s/1m cost=origin-time | reject:429");
		for (int i = 0; i < 1000; i++)
			assertFalse("cached pages cost the origin nothing", serveCosting(rule, 0));
	}

	@Test
	public void countIfWithCostAddsTheMillisecondsOfTheMatchingAnswersOnly() {
		GuardRule rule = bound("misses | rate:1s/1m count-if=miss cost=origin-time | reject:429");

		RequestContext hit = request();
		assertFalse(rule.matches(hit));
		hit.addOriginTime(5_000); // a page that is dynamic for the client: costly, but not a miss
		hit.setResponse(response(200, true));
		OutcomeCounts.settle(hit, true);
		assertFalse(rule.matches(request()));

		RequestContext miss = request();
		assertFalse(rule.matches(miss));
		miss.addOriginTime(1_000);
		miss.setToplevelMiss();
		miss.setResponse(response(200, true));
		OutcomeCounts.settle(miss, true);
		assertTrue(rule.matches(request()));
	}

	@Test
	public void aRequestThatFailedBeforeItsAnswerStillCostTheOriginButAFallbackDidNot() {
		GuardRule rule = bound("heavy | rate:1s/1m cost=origin-time | reject:429");

		RequestContext fallback = request();
		assertFalse(rule.matches(fallback));
		fallback.addOriginTime(5_000);
		fallback.setFallbackUsed();
		OutcomeCounts.settle(fallback, true);
		assertFalse("an origin timing out is not the client's cost", rule.matches(request()));

		RequestContext failed = request();
		assertFalse(rule.matches(failed));
		failed.addOriginTime(1_000);
		failed.setResponse(response(200, false));
		OutcomeCounts.settle(failed, false);
		assertTrue("no status to read, but the origin did the work", rule.matches(request()));
	}

	@Test
	public void onlyACostRuleMetersTheRequest() {
		RequestContext context = request();
		bound("flood | rate:5/1m | reject:429").matches(context);
		bound("scanner | rate:5/1m count-if=status:404 | reject:403").matches(context);
		context.addOriginTime(100);
		assertEquals("no meter, nothing kept", 0, context.closeOriginTime());

		RequestContext metered = request();
		bound("heavy | rate:5s/1m cost=origin-time | reject:429").matches(metered);
		metered.addOriginTime(100);
		assertEquals(100, metered.closeOriginTime());
	}

	/** Matched, served as 200 at {@code originMillis} of origin time, settled. */
	private static boolean serveCosting(GuardRule rule, long originMillis)
	{
		RequestContext context = request();
		boolean matched = rule.matches(context);
		context.addOriginTime(originMillis);
		context.setResponse(response(200, true));
		OutcomeCounts.settle(context, true);
		return matched;
	}

	// ---- helpers --------------------------------------------------------------------------------------

	/** The engine's path for a request the guard let through: matched, served with {@code status}, settled. */
	private static boolean serve(GuardRule rule, RequestContext context, int status)
	{
		boolean matched = rule.matches(context);
		context.setResponse(response(status, true));
		OutcomeCounts.settle(context, true);
		return matched;
	}

	private GuardRule bound(String line) {
		GuardRule rule = parser.parse(line);
		rule.bindCounters();
		return rule;
	}

	private static void refused(String line, String because)
	{
		try {
			new GuardRuleParser(Collections.<String>emptySet()).parse(line);
			fail("accepted: " + line);
		} catch (GuardConfigException e) {
			assertTrue("'" + e.getMessage() + "' says why (" + because + ")", e.getMessage().contains(because));
		}
	}

	private static RateLimitSpec specOf(GuardRule rule) {
		return predicateOf(rule).getSpec();
	}

	private static RateLimitPredicate predicateOf(GuardRule rule)
	{
		for (GuardPredicate predicate : rule.getPredicates())
			if (predicate instanceof RateLimitPredicate)
				return (RateLimitPredicate) predicate;
		throw new AssertionError("no rate predicate in " + rule.getName());
	}

	private static WindowLimiter limiterOf(GuardRule rule) {
		return limiterOf(rule, false);
	}

	private static WindowLimiter limiterOf(GuardRule rule, boolean bind)
	{
		if (bind)
			rule.bindCounters();
		String bucket = specOf(rule).getBucket();
		for (WindowLimiter limiter : GuardRateLimiterRegistry.getLimiters())
			if (limiter.getBucket().equals(bucket))
				return limiter;
		throw new AssertionError("no limiter for " + bucket);
	}

	private static RequestContext request() {
		return request(CLIENT);
	}

	private static RequestContext request(String remoteAddr)
	{
		RequestContext context = new RequestContext();
		context.setRequestType(FCHeaders.COMPONENT_TOPLEVEL);
		context.setRequestURI("/wp-login.php");
		context.setRequestQueryString("");
		context.setFrontCacheHost("www.example.com");
		context.setRequest((HttpServletRequest) Proxy.newProxyInstance(RateOutcomeCountingTest.class.getClassLoader(),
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

	private static HttpServletResponse response(int status, boolean committed)
	{
		return (HttpServletResponse) Proxy.newProxyInstance(RateOutcomeCountingTest.class.getClassLoader(),
				new Class[] { HttpServletResponse.class }, (proxy, method, args) -> {
					switch (method.getName())
					{
					case "getStatus":
						return status;
					case "isCommitted":
						return committed;
					default:
						return null;
					}
				});
	}

}
