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
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Collections;
import java.util.List;

import org.frontcache.guard.GuardConfigException;
import org.frontcache.guard.GuardPredicate;
import org.frontcache.guard.GuardRule;
import org.frontcache.guard.GuardRuleParser;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Parsing a rate: predicate, and the two structural rules the rest of the pipeline depends on:
 * a counting predicate is evaluated LAST, and there is at most one of it per rule.
 */
public class RateLimitRuleParsingTest {

	private final GuardRuleParser parser = new GuardRuleParser(Collections.<String>emptySet());

	// The registry is process-scoped on purpose - it has to survive a reload - so it is shared with
	// every other test in the JVM. Clear it on both sides rather than assuming test order.
	@Before
	public void setUp() {
		GuardRateLimiterRegistry.reset();
	}

	@After
	public void tearDown() {
		GuardRateLimiterRegistry.reset();
	}

	/** Parsed and bound, as the engine loads a rule - the registry assertions below are about a loaded file. */
	private GuardRule parse(String line) {
		GuardRule rule = parser.parse(line);
		rule.bindCounters();
		return rule;
	}

	private static RateLimitSpec specOf(GuardRule rule) {
		for (GuardPredicate predicate : rule.getPredicates())
			if (predicate instanceof RateLimitPredicate)
				return ((RateLimitPredicate) predicate).getSpec();

		throw new IllegalStateException("no rate predicate in " + rule);
	}

	private void expectRefused(String line, String expectedInMessage) {
		try {
			parse(line);
			fail("expected this to be refused: " + line);
		} catch (GuardConfigException e) {
			assertTrue("message was: " + e.getMessage(),
					e.getMessage().toLowerCase().contains(expectedInMessage.toLowerCase()));
		}
	}

	// ---- the shape the feature was designed around ------------------------------------------

	@Test
	public void limitPerWindowIsParsed() {
		RateLimitSpec spec = specOf(parse("ip-flood | rate:100/10s | reject:429 Too Many Requests"));

		assertEquals(100, spec.getLimit());
		assertEquals(10000L, spec.getWindowMillis());
	}

	@Test
	public void aBareUnitMeansOne() {
		assertEquals(1000L, specOf(parse("r | rate:10/s | reject:429")).getWindowMillis());
		assertEquals(60000L, specOf(parse("r | rate:10/m | reject:429")).getWindowMillis());
		assertEquals(3600000L, specOf(parse("r | rate:10/h | reject:429")).getWindowMillis());
	}

	@Test
	public void minutesAndHoursAreParsed() {
		assertEquals(120000L, specOf(parse("r | rate:10/2m | reject:429")).getWindowMillis());
		assertEquals(3600000L, specOf(parse("r | rate:10/60m | reject:429")).getWindowMillis());
	}

	@Test
	public void defaultsAreBucketPerRuleAndToplevelOnly() {
		RateLimitSpec spec = specOf(parse("search-flood | uri~^/search ; rate:20/10s | reject:429"));

		assertEquals("the bucket is the rule name, so a dry-run copy measures its own limit",
				"search-flood", spec.getBucket());
		assertTrue(spec.isToplevelOnly());
	}

	@Test
	public void bucketAndScopeAreHonouredInEitherOrder() {
		RateLimitSpec spec = specOf(parse("r | rate:10/10s scope=all bucket=shared | reject:429"));

		assertEquals("shared", spec.getBucket());
		assertTrue(!spec.isToplevelOnly());
	}

	@Test
	public void parsingBindsNoCounter() {
		// a parse is also a check of a candidate file (validate(), the console's Save, the portal): one that looked its
		// bucket up would rebuild a live bucket whose limit, window or key the file changes
		GuardRule live = parse("flood | rate:2/1m | reject:429");
		GuardRule checked = new GuardRuleParser(Collections.<String>emptySet()).parse("flood | rate:5/1m key=prefix | reject:429");

		assertEquals(1, GuardRateLimiterRegistry.getLimiters().size());
		WindowLimiter limiter = GuardRateLimiterRegistry.getLimiters().iterator().next();
		assertEquals("the live bucket keeps its limit", 2, limiter.getLimit());
		assertEquals("and its key", "ip", limiter.getKey());
		assertTrue(((RateLimitPredicate) live.getPredicates().get(0)).isBound());
		assertTrue("a checked rule is not bound", !((RateLimitPredicate) checked.getPredicates().get(0)).isBound());
	}

	@Test
	public void rulesSharingABucketShareOneCounter() {
		parse("a | uri~^/x ; rate:5/10s bucket=shared | reject:429");
		parse("b | uri~^/y ; rate:5/10s bucket=shared | reject:429");

		assertEquals(1, GuardRateLimiterRegistry.getLimiters().size());
	}

	// ---- key= (2.16.0) -------------------------------------------------------------------------------

	@Test
	public void theKeyIsTheAddressUnlessTheRuleNamesOne() {
		assertSame(RateKey.ADDRESS, specOf(parse("r | rate:10/1m | reject:429")).getKey());
		assertSame(RateKey.ADDRESS, specOf(parse("s | rate:10/1m key=ip | reject:429")).getKey());
		assertEquals(RateKey.prefix(24, 64), specOf(parse("t | rate:10/1m key=prefix | reject:429")).getKey());
		assertEquals(RateKey.prefix(22, 56),
				specOf(parse("u | rate:10/1m bucket=v scope=all key=prefix:22,56 | reject:429")).getKey());
	}

	@Test
	public void theConditionShowsTheKeyAsWritten() {
		assertEquals("uri~^/x ; rate:20/10s key=prefix:22,56",
				parse("r | rate:20/10s key=prefix:22,56 ; uri~^/x | reject:429").getCondition());
	}

	@Test
	public void theClientChosenKeysAreParsed() {
		assertEquals(RateKey.parse("ip-ua", "x"), specOf(parse("a | rate:3/10m key=ip-ua | reject:429")).getKey());
		assertEquals(RateKey.parse("header:X-Api-Key", "x"),
				specOf(parse("b | uri~^/api/ ; rate:1000/1h key=header:X-Api-Key | reject:429")).getKey());
		assertEquals(RateKey.parse("cookie:sid", "x"), specOf(parse("c | rate:30/1m key=cookie:sid | reject:429")).getKey());
		assertEquals("the condition names the header, as written",
				"uri~^/api/ ; rate:1000/1h key=header:X-Api-Key", parse("d | uri~^/api/ ; rate:1000/1h key=header:X-Api-Key | reject:429").getCondition());
	}

	@Test
	public void aClientChosenKeyCountsClientRequestsOnly() {
		for (String key : new String[] { "ip-ua", "header:X-Api-Key", "cookie:sid" })
			expectRefused("r | rate:10/1m scope=all key=" + key + " | reject:429", "scope=all is refused");
		expectRefused("r | ja4:t13* ; rate:10/1m scope=all key=ja4 | reject:429", "scope=all is refused");
		assertTrue("an address or a network may count includes",
				!specOf(parse("n | rate:10/1m scope=all key=prefix | reject:429")).isToplevelOnly());
	}

	@Test
	public void aHeadersNameIsOneKeyWhateverItsCase() {
		parse("one | rate:10/1m bucket=api key=header:X-Api-Key | reject:429");
		parse("two | rate:10/1m bucket=api key=header:x-api-key | reject:429");
		assertEquals(1, GuardRateLimiterRegistry.getLimiters().size());
		assertEquals("header:x-api-key", GuardRateLimiterRegistry.getLimiters().iterator().next().getKey());
		expectRefused("three | rate:10/1m bucket=api key=header:X-Other | reject:429", "a bucket has one key");
	}

	@Test
	public void aRepeatedOrUnknownKeyIsRefused() {
		expectRefused("r | rate:10/1m key=prefix key=ip | reject:429", "repeated");
		expectRefused("r | rate:10/1m key=JA4 | reject:429", "unknown key");
		expectRefused("r | rate:10/1m key= | reject:429", "unknown key");
		expectRefused("r | rate:10/1m key=prefix:8,64 | reject:429", "IPv4 prefix");
	}

	@Test
	public void rulesSharingABucketMustShareItsKey() {
		parse("per-ip | rate:10/1m bucket=shared | reject:429");
		parse("also-ip | rate:10/1m bucket=shared key=ip | reject:429");

		expectRefused("per-net | rate:10/1m bucket=shared key=prefix | reject:429", "rule 'per-ip'");
		expectRefused("wider | rate:10/1m bucket=shared key=prefix:16,48 | reject:429", "a bucket has one key");
		assertEquals(1, GuardRateLimiterRegistry.getLimiters().size());
		assertEquals("a refused line never rebuilds the bucket", "ip",
				GuardRateLimiterRegistry.getLimiters().iterator().next().getKey());
	}

	@Test
	public void aRuleNamedTwiceIsOneBucketWithOneKey() {
		parse("dup | rate:10/1m | reject:429");
		expectRefused("dup | rate:10/1m key=prefix | reject:429", "a bucket has one key");
	}

	@Test
	public void aRefusedLineClaimsNoBucket() {
		// the first line naming the bucket fails a later check - the second, with another key, is the bucket's first
		expectRefused("first | rate:10/1m bucket=b key=prefix | allow | trap", "trap");
		assertEquals(RateKey.ADDRESS, specOf(parse("second | rate:10/1m bucket=b | reject:429")).getKey());
	}

	@Test
	public void aBucketsKeyIsPerFile() {
		parse("r | rate:10/1m | reject:429");
		// the next load is a new parser: an operator changing a rule's key is a reload, not a clash
		RateLimitSpec spec = ((RateLimitPredicate) new GuardRuleParser(Collections.<String>emptySet())
				.parse("r | rate:10/1m key=prefix | reject:429").getPredicates().get(0)).getSpec();
		assertEquals(RateKey.prefix(24, 64), spec.getKey());
	}

	@Test
	public void aPaceBucketAndARateBucketOfOneNameAreTwo() {
		parse("crawl | rate:10/1m | reject:429");
		GuardRule pace = parse("paced | uri~^/x | pace:1/1s bucket=crawl key=prefix");
		assertEquals(RateKey.prefix(24, 64), pace.getAction().getPace().getKey());
		expectRefused("paced-too | uri~^/y | pace:1/1s bucket=crawl", "pace bucket 'crawl'");
	}

	// ---- key=ja4 (2.16.0, K3) -----------------------------------------------------------------

	@Test
	public void ja4CountsOnlyBesideAPositiveJa4Predicate() {
		assertEquals(RateKey.parse("ja4", "x"),
				specOf(parse("tools | ja4:t13d1715h2_5b57614c22b0_* ; rate:60/1m key=ja4 | reject:429")).getKey());
		assertEquals("the condition shows the key, after the predicate that names the stacks",
				"ja4:t12* ; rate:60/1m key=ja4", parse("old-tls | rate:60/1m key=ja4 ; ja4:t12* | reject:429").getCondition());
		assertEquals(RateKey.JA4, specOf(parse("regex | ja4~^t12 ; uri~^/api/ ; rate:60/1m key=ja4 | reject:429"))
				.getKey().kind());
		assertEquals(RateKey.JA4, specOf(parse("dry | ja4:t12* ; rate:60/1m key=ja4 | reject:429 | dry-run")).getKey().kind());

		// alone it counts every visitor on one browser build as one client
		expectRefused("alone | rate:60/1m key=ja4 | reject:429", "without a ja4 predicate");
		expectRefused("other | uri~^/api/ ; rate:60/1m key=ja4 | reject:429", "rule 'other' counts by key=ja4");
		expectRefused("negated | !ja4:t13* ; rate:60/1m key=ja4 | reject:429", "everyone on one browser build");
	}

	@Test
	public void aPaceByJa4NeedsAPositiveJa4PredicateToo() {
		GuardRule pace = parse("tool-pace | ja4:t12* | pace:1/1s key=ja4 else reject:429");
		assertEquals(RateKey.JA4, pace.getAction().getPace().getKey().kind());
		assertTrue("the action shows the key", pace.getAction().getPace().toString().contains("key=ja4"));

		expectRefused("crawl | client-type:bot | pace:2/1s key=ja4", "without a ja4 predicate");
		expectRefused("not-a-tool | !ja4~^t13 | pace:2/1s key=ja4", "without a ja4 predicate");
	}

	@Test
	public void aRefusedJa4RuleClaimsNoBucket() {
		expectRefused("alone | rate:60/1m bucket=tools key=ja4 | reject:429", "without a ja4 predicate");
		parse("per-ip | rate:60/1m bucket=tools | reject:429");
		expectRefused("by-stack | ja4:t12* ; rate:60/1m bucket=tools key=ja4 | reject:429", "a bucket has one key");
	}

	@Test
	public void rulesWithoutABucketGetSeparateCounters() {
		parse("live    | rate:100/10s | reject:429");
		parse("shadow  | rate:50/10s  | reject:429 | dry-run");

		assertEquals(2, GuardRateLimiterRegistry.getLimiters().size());
	}

	// ---- the counting predicate runs last ------------------------------------------------------

	@Test
	public void aRatePredicateIsMovedToTheEndOfTheCondition() {
		// Written first, it would meter the whole site and then report hits against a URI it never
		// matched - the condition is an AND, so moving it is semantics-preserving for the match and
		// decisive for what gets counted.
		GuardRule rule = parse("search-flood | rate:20/10s ; uri~^/search ; method:GET | reject:429");

		List<GuardPredicate> predicates = rule.getPredicates();
		assertEquals(3, predicates.size());
		assertTrue("rate must be evaluated last",
				predicates.get(predicates.size() - 1) instanceof RateLimitPredicate);
	}

	@Test
	public void theConditionStillReadsAsWrittenApartFromTheMove() {
		GuardRule rule = parse("search-flood | rate:20/10s ; uri~^/search | reject:429");

		assertEquals("uri~^/search ; rate:20/10s", rule.getCondition());
	}

	@Test
	public void twoRatePredicatesInOneRuleAreRefused() {
		expectRefused("r | rate:10/10s ; rate:100/1m | reject:429", "more than one rate predicate");
	}

	@Test
	public void aNegatedRatePredicateIsRefused() {
		// "true while under the limit" would count on the ALLOWED path and keep evaluating
		expectRefused("r | !rate:10/10s | reject:429", "cannot be negated");
	}

	// ---- bad input is refused, one line at a time -----------------------------------------------

	@Test
	public void malformedRatePredicatesAreRefused() {
		expectRefused("r | rate:100 | reject:429", "<limit>/<window>");
		expectRefused("r | rate:abc/10s | reject:429", "not a request count");
		expectRefused("r | rate:0/10s | reject:429", "at least 1");
		expectRefused("r | rate:-5/10s | reject:429", "at least 1");
		expectRefused("r | rate:10/10x | reject:429", "unit must be s, m or h");
		expectRefused("r | rate:10/0s | reject:429", "at least 1");
		expectRefused("r | rate:10/2h | reject:429", "at most 1h");
		expectRefused("r | rate:10/abcs | reject:429", "not a window length");
		expectRefused("r | rate:10/10s burst=20 | reject:429", "unknown rate attribute");
		expectRefused("r | rate:10/10s scope=sideways | reject:429", "unknown scope");
		expectRefused("r | rate:10/10s bucket= | reject:429", "bucket needs a name");
		expectRefused("r | rate:10/10s toplevel | reject:429", "name=value");
	}

	@Test
	public void aLimitThePackedCounterCouldNotDistinguishIsRefused() {
		expectRefused("r | rate:99999999/10s | reject:429", "at most " + WindowLimiter.MAX_LIMIT);
	}

}
