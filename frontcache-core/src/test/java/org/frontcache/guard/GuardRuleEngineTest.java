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
package org.frontcache.guard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;

import org.frontcache.FCConfig;
import org.frontcache.core.ClientIpResolver;
import org.frontcache.core.FCHeaders;
import org.frontcache.core.RequestContext;
import org.frontcache.guard.ratelimit.GuardRateLimiterRegistry;
import org.frontcache.guard.ratelimit.WindowLimiter;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * The guard pipeline end to end: loading src/test/resources/guard-home/conf/guard-rules.conf,
 * ordering, the built-in rules migrated out of FrontCacheEngine, dry-run, and the safety rails
 * (loop detection, open-redirect refusal, bad lines skipped).
 *
 * The fixture file deliberately contains broken rules; the point of several tests here is that the
 * good rules around them still load.
 */
public class GuardRuleEngineTest {

	private static final int MAX_URI_LENGTH = 4096;

	private static GuardRuleEngine engine;

	@BeforeClass
	public static void setUpClass() throws Exception {
		// Point frontcache.home at the fixture BEFORE the engine (and thus FCConfig) is touched.
		// FCConfig.getConfigInputStream() reads this property live, so guard-rules.conf resolves
		// here even if another test class already ran FCConfig's one-time static init.
		URL confMarker = GuardRuleEngineTest.class.getClassLoader().getResource("guard-home/conf/guard-rules.conf");
		assertNotNull("fixture guard-home/conf/guard-rules.conf not found on test classpath", confMarker);
		File guardHome = new File(confMarker.toURI()).getParentFile().getParentFile();
		System.setProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY, guardHome.getAbsolutePath());

		// ...but properties come from whichever frontcache.properties FCConfig loaded first, so set
		// the one value the fixture rules depend on explicitly.
		FCConfig.setProperty("front-cache.guard-rules.allowed-redirect-hosts", "www.example-site.com");

		// This node's own site. Deliberately NOT one of the allowed-redirect-hosts above: as of
		// 2.9.0 it is allowed as a redirect target on its own, which
		// is what the own-site fixture rule exists to prove. It is also what the runtime sanitizer
		// rewrites a disallowed embedded host onto.
		FCConfig.setProperty("front-cache.default-domain", "own.example.com");

		// The rate-limit registry is process-scoped (it has to survive a reload), so start from a
		// known state rather than from whatever another test class left behind.
		GuardRateLimiterRegistry.reset();
		org.frontcache.guard.ratelimit.GuardPaceRegistry.reset();

		engine = new GuardRuleEngine(MAX_URI_LENGTH);
	}

	// ---- built-ins (migrated from FrontCacheEngine.processRequest) --------------------------

	@Test
	public void builtInsComeFirstAndKeepTheirNames() {
		List<GuardRule> rules = engine.getRules();

		assertEquals(GuardRuleEngine.RULE_URI_TOO_LONG, rules.get(0).getName());
		assertEquals(GuardRuleEngine.RULE_BAD_REQUEST, rules.get(1).getName());
	}

	@Test
	public void longUriIsRejectedWith414() {
		StringBuilder uri = new StringBuilder("/en/");
		while (uri.length() <= MAX_URI_LENGTH)
			uri.append("aaaaaaaaaa");

		GuardOutcome outcome = engine.evaluate(GuardRuleEngine.probeContext("https://www.example-site.com" + uri));

		assertTrue(outcome.isTerminal());
		assertEquals(GuardRuleEngine.RULE_URI_TOO_LONG, outcome.getRule().getName());
		assertEquals(414, outcome.getAction().getStatus());
		assertEquals(GuardAction.DISPOSITION_REJECTED, outcome.getAction().getDisposition());
	}

	@Test
	public void mangledQueryIsRejectedWith400() {
		GuardOutcome outcome = engine.evaluate(
				GuardRuleEngine.probeContext("https://www.example-site.com/en/welcome.htm?a=1&amp;amp;b=2"));

		assertTrue(outcome.isTerminal());
		assertEquals(GuardRuleEngine.RULE_BAD_REQUEST, outcome.getRule().getName());
		assertEquals(400, outcome.getAction().getStatus());
	}

	@Test
	public void ordinaryRequestPassesThrough() {
		GuardOutcome outcome = engine.evaluate(GuardRuleEngine.probeContext("https://www.example-site.com/en/welcome.htm"));

		assertFalse(outcome.isTerminal());
		assertTrue(outcome.getDryRunMatches().isEmpty());
	}

	// ---- use case 1: access by IP -----------------------------------------------------------

	@Test
	public void requestByIpIsRedirected() {
		GuardOutcome outcome = engine.evaluate(GuardRuleEngine.probeContext("http://160.202.254.65/whatever.htm"));

		assertTrue(outcome.isTerminal());
		assertEquals("ip-access", outcome.getRule().getName());
		assertEquals(301, outcome.getAction().getStatus());
		assertEquals("https://www.example-site.com/en/welcome.htm", outcome.getResolvedTarget());
	}

	@Test
	public void healthCheckAndManagementApiStayReachableByIp() {
		// the exemptions that keep the ip-access rule from becoming an outage: GSLB pings the node
		// by IP, and frontcache-agent / console / replication call the management servlet by IP
		assertFalse(engine.evaluate(GuardRuleEngine.probeContext("http://160.202.254.65/fc-ping.jsp")).isTerminal());
		assertFalse(engine.evaluate(GuardRuleEngine.probeContext("http://160.202.254.65/frontcache-io?action=ping")).isTerminal());
	}

	// ---- use case 2: no session cookie on account-only pages --------------------------------

	@Test
	public void anonymousRequestToAccountPageIsRedirectedToLoginWithReturnUrl() {
		RequestContext context = requestContext(
				"https://www.example-site.com/en/ccc/va/visited-coins-analytics.htm?itemTypeFQ=itemType:coin",
				new Cookie[] { new Cookie("other", "1") });

		GuardOutcome outcome = engine.evaluate(context);

		assertTrue(outcome.isTerminal());
		assertEquals("anon-analytics", outcome.getRule().getName());
		assertEquals(302, outcome.getAction().getStatus());
		assertEquals("https://www.example-site.com/login.htm?return="
				+ "https%3A%2F%2Fwww.example-site.com%2Fen%2Fccc%2Fva%2Fvisited-coins-analytics.htm%3FitemTypeFQ%3DitemType%3Acoin",
				outcome.getResolvedTarget());
	}

	@Test
	public void loggedInRequestToAccountPageIsUntouched() {
		RequestContext context = requestContext(
				"https://www.example-site.com/en/ccc/va/visited-coins-analytics.htm",
				new Cookie[] { new Cookie("hruc", "session-value") });

		assertFalse(engine.evaluate(context).isTerminal());
	}

	@Test
	public void botsAreRedirectedLikeBrowsers() {
		// decided during review: no client-type predicate on the cookie rule, so a crawler with no
		// session cookie is redirected instead of costing an origin render
		RequestContext context = requestContext("https://www.example-site.com/en/ccc/va/visited.htm", new Cookie[0]);
		context.setClientType("bot");

		GuardOutcome outcome = engine.evaluate(context);

		assertTrue(outcome.isTerminal());
		assertEquals("anon-analytics", outcome.getRule().getName());
	}

	@Test
	public void loginPageIsExemptSoTheRedirectCannotLoop() {
		assertFalse(engine.evaluate(GuardRuleEngine.probeContext("https://www.example-site.com/login.htm")).isTerminal());
	}

	// ---- dry-run -----------------------------------------------------------------------------

	@Test
	public void dryRunRuleIsReportedButNeverActedOn() {
		RequestContext context = requestContext("https://www.example-site.com/search.htm?q=coins", new Cookie[0]);
		context.setClientType("bot");

		GuardOutcome outcome = engine.evaluate(context);

		assertFalse("dry-run must not stop the request", outcome.isTerminal());
		assertEquals(1, outcome.getDryRunMatches().size());
		assertEquals("noisy-bots", outcome.getDryRunMatches().get(0).getName());
	}

	// ---- the request log's guard column (GuardOutcome.logSummary) ------------------------------

	@Test
	public void noMatchWritesNoSummary() {
		assertNull(engine.evaluate(GuardRuleEngine.probeContext("https://www.example-site.com/en/welcome.htm")).logSummary());
	}

	/** An allow rule used to come back as a plain "carry on", and nothing could say which exemption let a request by. */
	@Test
	public void anAllowRuleIsCarriedAndNamed() {
		GuardOutcome outcome = engine.evaluate(GuardRuleEngine.probeContext("https://www.example-site.com/login.htm"));

		assertFalse(outcome.isTerminal());
		assertEquals("login-page", outcome.getAllowRule().getName());
		assertEquals("login-page:allowed", outcome.logSummary());
	}

	@Test
	public void aDryRunMatchIsNamedAsOne() {
		RequestContext context = requestContext("https://www.example-site.com/search.htm?q=coins", new Cookie[0]);
		context.setClientType("bot");

		assertEquals("noisy-bots:dry-run", engine.evaluate(context).logSummary());
	}

	@Test
	public void aTerminalRuleIsNamedWithWhatWasDone() {
		GuardOutcome outcome = engine.evaluate(
				GuardRuleEngine.probeContext("https://www.example-site.com/en/welcome.htm?a=1&amp;amp;b=2"));

		assertEquals(GuardRuleEngine.RULE_BAD_REQUEST + ":rejected", outcome.logSummary());
	}

	/** Dry-run matches first, in evaluation order, then the rule that decided - one comma-separated value. */
	@Test
	public void theSummaryListsEveryMatchInOrder() {
		GuardRule first = new GuardRule("watch-a", Collections.<GuardPredicate>emptyList(), GuardAction.reject(403, "x"), true);
		GuardRule second = new GuardRule("watch-b", Collections.<GuardPredicate>emptyList(), GuardAction.reject(403, "x"), true);
		GuardRule allow = new GuardRule("office", Collections.<GuardPredicate>emptyList(), GuardAction.allow(), false);
		GuardRule challenge = new GuardRule("gate", Collections.<GuardPredicate>emptyList(),
				GuardAction.challenge("pow", GuardAction.reject(403, "x")), false);

		assertEquals("watch-a:dry-run,watch-b:dry-run,office:allowed",
				GuardOutcome.allowed(allow, Arrays.asList(first, second)).logSummary());
		assertEquals("a challenge that fell back to its else reads as what was done", "watch-a:dry-run,gate:rejected",
				GuardOutcome.terminal(challenge, challenge.getAction().getOtherwise(), null, Arrays.asList(first)).logSummary());
		assertEquals("gate:challenged",
				GuardOutcome.challenge(challenge, "/fc-x/challenge/", "challenge", null).logSummary());
		assertEquals("watch-b:dry-run", GuardOutcome.cont(Arrays.asList(second)).logSummary());
	}

	// ---- pace:<n>/<window> (2.15.0) ----------------------------------------------------------------
	// Each test paces an address of its own: the schedules are process-wide, keyed by bucket and address.

	private static RequestContext paced(String uri, String address) {
		RequestContext context = probeRequestContext(uri, address);
		context.setRequestType(FCHeaders.COMPONENT_TOPLEVEL);
		return context;
	}

	@Test
	public void aPaceServesWithinTheRateAndHoldsTheExcessForItsTurn() {
		GuardRule pace = ruleByName("pace-a");
		long hits = pace.getHits();

		GuardOutcome first = engine.evaluate(paced("/pace/a/x.htm", "198.51.100.1"));
		assertFalse(first.isTerminal());
		assertEquals("within the rate: at once", 0, first.getHoldMillis());
		assertNull("and the rule did not act: " + first.logSummary(), first.logSummary());
		assertEquals(hits, pace.getHits());

		GuardOutcome second = engine.evaluate(paced("/pace/a/x.htm", "198.51.100.1"));
		assertFalse("a pace serves the request, late", second.isTerminal());
		assertTrue("held for its turn, ten seconds on: " + second.getHoldMillis(),
				9_000 < second.getHoldMillis() && second.getHoldMillis() <= 10_000);
		assertSame(pace, second.getHoldRule());
		assertSame(pace, second.getPaceRule());
		assertEquals(second.getHoldMillis(), second.getPaceWaitMillis());
		assertEquals(Arrays.asList(pace), second.getDelayedMatches());
		assertEquals("pace-a:paced", second.logSummary());
		assertEquals(hits + 1, pace.getHits());

		assertEquals("another address has a schedule of its own", 0,
				engine.evaluate(paced("/pace/a/x.htm", "198.51.100.2")).getHoldMillis());
	}

	@Test
	public void aPaceByPrefixGivesANetworkOneSchedule() {
		assertEquals(0, engine.evaluate(paced("/pace/net/x.htm", "2001:db8:7:1::1")).getHoldMillis());

		GuardOutcome sameNetwork = engine.evaluate(paced("/pace/net/x.htm", "2001:db8:7:1::2"));
		assertTrue("another address of the /64 waits for the network's turn: " + sameNetwork.getHoldMillis(),
				9_000 < sameNetwork.getHoldMillis() && sameNetwork.getHoldMillis() <= 10_000);
		assertEquals("pace-net:paced", sameNetwork.logSummary());

		assertEquals("another /64 has a schedule of its own", 0,
				engine.evaluate(paced("/pace/net/x.htm", "2001:db8:7:2::1")).getHoldMillis());
	}

	@Test
	public void aBurstArrivesAheadOfTheRate() {
		for (int i = 0; i < 3; i++)
			assertEquals("burst=2: the request on the rate and two ahead of it", 0,
					engine.evaluate(paced("/pace/burst/x.htm", "198.51.100.3")).getHoldMillis());

		GuardOutcome fourth = engine.evaluate(paced("/pace/burst/x.htm", "198.51.100.3"));
		assertTrue("the fourth waits: " + fourth.getHoldMillis(), 9_000 < fourth.getHoldMillis());
		assertEquals("pace-burst:paced", fourth.logSummary());
	}

	@Test
	public void pastMaxWaitThePaceAnswersItsElseAtOnceAndTakesNoTurn() {
		GuardRule pace = ruleByName("pace-refuse");
		long refused = org.frontcache.guard.ratelimit.GuardPaceRegistry.getRefused("pace-refuse");

		assertEquals(0, engine.evaluate(paced("/pace/refuse/x.htm", "198.51.100.4")).getHoldMillis());

		RequestContext context = paced("/pace/refuse/x.htm", "198.51.100.4");
		GuardOutcome outcome = engine.evaluate(context);
		assertTrue("its turn is a minute away, past max-wait=1s", outcome.isTerminal());
		assertSame(pace, outcome.getRule());
		assertEquals(GuardAction.Type.REJECT, outcome.getAction().getType());
		assertEquals(429, outcome.getAction().getStatus());
		assertEquals("Crawl slower", outcome.getAction().getBody());
		assertEquals("answered at once", 0, outcome.getHoldMillis());
		assertEquals("Retry-After is when its turn would be", 60, context.getGuardRetryAfterSeconds());
		assertEquals("pace-refuse:rejected", outcome.logSummary());
		assertEquals(refused + 1, org.frontcache.guard.ratelimit.GuardPaceRegistry.getRefused("pace-refuse"));

		// a refused request took no turn - had it, the next one's turn would be two minutes away
		RequestContext again = paced("/pace/refuse/x.htm", "198.51.100.4");
		assertTrue(engine.evaluate(again).isTerminal());
		assertEquals(60, again.getGuardRetryAfterSeconds());
	}

	@Test
	public void aDryRunPaceTakesTurnsAndHoldsNothing() {
		RequestContext firstContext = paced("/pace/dry/x.htm", "198.51.100.5");
		assertTrue("within the rate: not a match", engine.evaluate(firstContext).getDryRunMatches().isEmpty());

		RequestContext context = paced("/pace/dry/x.htm", "198.51.100.5");
		GuardOutcome outcome = engine.evaluate(context);
		assertFalse(outcome.isTerminal());
		assertEquals("a dry run holds nothing", 0, outcome.getHoldMillis());
		assertEquals(1, outcome.getDryRunMatches().size());
		GuardRule dry = outcome.getDryRunMatches().get(0);
		assertEquals("pace-dry", dry.getName());
		long wouldWait = outcome.dryRunHoldMillis(dry, context);
		assertTrue("its line's runtime is the turn it would wait for: " + wouldWait, 9_000 < wouldWait && wouldWait <= 10_000);
		assertEquals("pace-dry:dry-run", outcome.logSummary());
	}

	@Test
	public void anIncludeIsNeverPacedAndTakesNoTurn() {
		for (int i = 0; i < 3; i++)
		{
			GuardOutcome include = engine.evaluate(probeRequestContext("/pace/a/x.htm", "198.51.100.6"));
			assertEquals(0, include.getHoldMillis());
			assertNull(include.logSummary());
		}
		assertEquals("the page's own request is the address's first turn", 0,
				engine.evaluate(paced("/pace/a/x.htm", "198.51.100.6")).getHoldMillis());
	}

	@Test
	public void aProbeSeesAPaceButTakesNoTurn() {
		GuardOutcome outcome = engine.evaluate(GuardRuleEngine.probeContext("https://www.example-site.com/pace/a/x.htm"));

		assertEquals("the exemption warnings name it", Arrays.asList(ruleByName("pace-a")), outcome.getDelayedMatches());
		assertEquals(0, outcome.getHoldMillis());
	}

	@Test
	public void aPacedRequestTheNodeCannotHoldGetsItsElse() {
		GuardOutcome first = engine.evaluate(paced("/pace/a/x.htm", "198.51.100.7"));
		assertNull("nothing held, nothing to refuse", engine.paceRefusal(first, paced("/pace/a/x.htm", "198.51.100.7")));

		RequestContext context = paced("/pace/a/x.htm", "198.51.100.7");
		GuardOutcome held = engine.evaluate(context);
		GuardOutcome refusal = engine.paceRefusal(held, context);

		assertTrue(refusal.isTerminal());
		assertSame(ruleByName("pace-a"), refusal.getRule());
		assertSame("no else: 429", GuardAction.PACE_DEFAULT_ELSE, refusal.getAction());
		assertEquals(10, context.getGuardRetryAfterSeconds());
		assertEquals("pace-a:rejected", refusal.logSummary());
	}

	// ---- the slow lane: delay:<d> alone ----------------------------------------------------------

	private static RequestContext toplevel(String url) {
		RequestContext context = requestContext(url, new Cookie[0]);
		context.setRequestType(FCHeaders.COMPONENT_TOPLEVEL);
		return context;
	}

	@Test
	public void theSlowLaneHoldsTheRequestAndEvaluationGoesOn() {
		GuardRule slowA = ruleByName("slow-a");
		long hits = slowA.getHits();

		GuardOutcome outcome = engine.evaluate(toplevel("https://www.example-site.com/slow/x.htm"));

		assertFalse("the slow lane answers nothing", outcome.isTerminal());
		assertNull(outcome.getAllowRule());
		assertEquals(1000, outcome.getHoldMillis());
		assertEquals("slow-a", outcome.getHoldRule().getName());
		assertEquals(Arrays.asList(slowA), outcome.getDelayedMatches());
		assertTrue(outcome.getDryRunMatches().isEmpty());
		assertEquals("slow-a:delayed", outcome.logSummary());
		assertEquals(hits + 1, slowA.getHits());
	}

	@Test
	public void aRequestIsHeldOnceForTheLongestDelay() {
		GuardOutcome outcome = engine.evaluate(toplevel("https://www.example-site.com/slow/long/x.htm"));

		assertEquals("delays do not add up", 3000, outcome.getHoldMillis());
		assertEquals("slow-b", outcome.getHoldRule().getName());
		assertEquals("slow-a:delayed,slow-b:delayed", outcome.logSummary());
	}

	@Test
	public void aLaterAnswerIsHeldForTheLongerOfTheTwo() {
		GuardOutcome outcome = engine.evaluate(toplevel("https://www.example-site.com/slow/long/refused.htm"));

		assertTrue(outcome.isTerminal());
		assertEquals("slow-refused", outcome.getRule().getName());
		assertEquals("its own 500ms is shorter than the slow lane's 3s", 3000, outcome.getHoldMillis());
		assertEquals("slow-b", outcome.getHoldRule().getName());
		assertEquals("slow-a:delayed,slow-b:delayed,slow-refused:rejected", outcome.logSummary());
	}

	@Test
	public void aChallengeRuleAfterTheSlowLaneIsNeverHeld() {
		// 'pow' has no provider here, so the rule acts as its else - a challenge's every answer is sent at once
		GuardOutcome outcome = engine.evaluate(toplevel("https://www.example-site.com/slow/gate.htm"));

		assertTrue(outcome.isTerminal());
		assertEquals("slow-gate", outcome.getRule().getName());
		assertEquals(0, outcome.getHoldMillis());
		assertNull(outcome.getHoldRule());
		assertEquals("slow-gate:rejected", outcome.logSummary());
	}

	@Test
	public void anAllowBelowTheSlowLaneKeepsTheHold() {
		// an exemption is from the rules after it; one above the slow lane would have ended evaluation first
		GuardOutcome outcome = engine.evaluate(toplevel("https://www.example-site.com/slow/office.htm"));

		assertFalse(outcome.isTerminal());
		assertEquals("slow-office", outcome.getAllowRule().getName());
		assertEquals(1000, outcome.getHoldMillis());
		assertEquals("slow-a:delayed,slow-office:allowed", outcome.logSummary());
	}

	@Test
	public void aDryRunSlowLaneHoldsNothingAndIsNamedInOrder() {
		RequestContext context = toplevel("https://www.example-site.com/slow/x.htm");
		context.setClientType("bot");

		GuardOutcome outcome = engine.evaluate(context);

		assertEquals("the dry run's 5s is not applied", 1000, outcome.getHoldMillis());
		assertEquals("slow-dry", outcome.getDryRunMatches().get(0).getName());
		assertEquals("slow-a:delayed,slow-dry:dry-run", outcome.logSummary());
	}

	@Test
	public void anIncludeIsNeverSlowedNorCounted() {
		GuardRule slowA = ruleByName("slow-a");
		long hits = slowA.getHits();
		RequestContext include = probeRequestContext("/slow/x.htm", "203.0.113.7");
		include.setRequestType(FCHeaders.COMPONENT_INCLUDE);

		GuardOutcome outcome = engine.evaluate(include);

		assertEquals(0, outcome.getHoldMillis());
		assertTrue(outcome.getDelayedMatches().isEmpty());
		assertNull(outcome.logSummary());
		assertEquals(hits, slowA.getHits());
	}

	@Test
	public void aProbeSeesTheSlowLaneButHoldsNothing() {
		// what the exemption warnings read: the rule that would hold /fc-ping.jsp is named, nothing is held at load
		GuardOutcome outcome = engine.evaluate(GuardRuleEngine.probeContext("https://www.example-site.com/slow/x.htm"));

		assertEquals(0, outcome.getHoldMillis());
		assertEquals("slow-a", outcome.getDelayedMatches().get(0).getName());
	}

	/** The column is quoted and comma separated, so a name must not end or split it. */
	@Test
	public void aNameTheColumnCannotHoldIsRewrittenThereOnly() {
		GuardRule rule = new GuardRule("Yahoo! \"slurp\", too\\", Collections.<GuardPredicate>emptyList(),
				GuardAction.reject(403, "x"), false);

		assertEquals("Yahoo!__slurp___too_", rule.getLogName());
		assertTrue(rule.isLogNameRewritten());
		assertEquals("the rule's own name is untouched", "Yahoo! \"slurp\", too\\", rule.getName());
		assertFalse(new GuardRule("presence-gate", Collections.<GuardPredicate>emptyList(), GuardAction.allow(), false)
				.isLogNameRewritten());
	}

	// ---- safety rails ------------------------------------------------------------------------

	@Test
	public void unsafeAndBrokenRulesAreSkippedWhileTheRestLoad() {
		for (GuardRule rule : engine.getRules())
		{
			String name = rule.getName();
			assertFalse("open redirect must not load", "open-redirect".equals(name));
			assertFalse("self-redirect loop must not load", "self-loop".equals(name));
			assertFalse("invalid regex must not load", "bad-regex".equals(name));
			assertFalse("unknown predicate must not load", "unknown-pred".equals(name));
			assertFalse("action-less rule must not load", "no-action".equals(name));
		}

		for (GuardRule rule : engine.getRules())
		{
			String name = rule.getName();
			assertFalse("unparseable rate window must not load", "bad-rate".equals(name));
			assertFalse("two rate predicates in one rule must not load", "double-rate".equals(name));
			assertFalse("a negated rate predicate must not load", "negated-rate".equals(name));
			assertFalse("rate: beside pace: must not load", "pace-and-rate".equals(name));
			assertFalse("a bucket counted by two keys must not load", "key-clash".equals(name));
		}

		// 2 built-ins + 3 allow + ip-access + anon-analytics + noisy-bots(dry-run) + own-site + api-flood + 6 slow-*
		// + 5 pace-*
		assertEquals(21, engine.getRules().size());
	}

	/**
	 * front-cache.default-domain is an allowed redirect target without being repeated in
	 * front-cache.guard-rules.allowed-redirect-hosts.
	 *
	 * This settles the follow-up left open by the multi-domain retirement (the guard javadoc claimed
	 * it was allowed; the code never did it). It HAS to be allowed now: ${url} and ${host} emit that
	 * hostname, so a rule redirecting to your own site would be refused at load time against an
	 * allowlist that does not contain the one name the node calls itself.
	 */
	@Test
	public void aRedirectToThisNodesOwnSiteIsAllowedWithoutBeingListed() {
		assertFalse("own.example.com must not be in allowed-redirect-hosts, or this proves nothing",
				FCConfig.getProperty("front-cache.guard-rules.allowed-redirect-hosts", "").contains("own.example.com"));

		GuardOutcome outcome = engine.evaluate(GuardRuleEngine.probeContext("https://www.example-site.com/own-site.htm"));

		assertTrue(outcome.isTerminal());
		assertEquals("own-site", outcome.getRule().getName());
		assertEquals("https://own.example.com/welcome.htm", outcome.getResolvedTarget());
	}

	/**
	 * The regression that would quietly disable every host-based rule.
	 *
	 * Placeholders now emit the public host, but predicates must keep matching what actually
	 * arrived - they ask the opposite question, and 'reject requests that arrive under a bare IP' is
	 * meaningless if the host is normalized before it is matched. Here the node has a perfectly good
	 * public name and the request still arrived at an IP: host:ip must fire.
	 */
	@Test
	public void hostPredicatesStillMatchTheArrivingHostNotThePublicOne() {
		RequestContext context = GuardRuleEngine.probeContext("http://160.202.254.65/a.htm");
		context.setPublicHost("own.example.com");

		GuardOutcome outcome = engine.evaluate(context);

		assertTrue("host:ip must read the Host that arrived", outcome.isTerminal());
		assertEquals("ip-access", outcome.getRule().getName());
	}

	// ---- runtime host check on the expanded target -------------------------------------------

	/**
	 * The load-time check validates the target as WRITTEN in guard-rules.conf. A host that only
	 * appears once ${...} is expanded - which is every request, since ${url} carries one - is
	 * invisible to it. These cover what catches those.
	 */
	@Test
	public void anEmbeddedDisallowedHostIsRewrittenOntoTheOwnSite() {
		GuardRule rule = ruleByName("anon-analytics");

		String sanitized = engine.sanitizeTarget(rule,
				"https://www.example-site.com/login.htm?return=https%3A%2F%2Forigin.example-site.com%2Fen%2Fx.htm");

		assertFalse("the origin hostname must not survive: " + sanitized, sanitized.contains("origin.example-site.com"));
		assertTrue(sanitized, sanitized.contains("own.example.com"));
	}

	@Test
	public void anEmbeddedAllowedHostIsLeftExactlyAsItWas() {
		GuardRule rule = ruleByName("anon-analytics");
		String target = "https://www.example-site.com/login.htm?return=https%3A%2F%2Fwww.example-site.com%2Fen%2Fx.htm&a=1";

		assertEquals(target, engine.sanitizeTarget(rule, target));
	}

	/**
	 * A parameter that is not an absolute URL must come back byte for byte - the sanitizer
	 * re-serializes the query, and a value it does not understand is a value it must not touch.
	 */
	@Test
	public void ordinaryParametersAreNotRewritten() {
		GuardRule rule = ruleByName("anon-analytics");
		String target = "https://www.example-site.com/login.htm?q=coins&empty=&flag&path=%2Fen%2Fx.htm";

		assertEquals(target, engine.sanitizeTarget(rule, target));
	}

	/**
	 * "https://www.example-site.com@evil.example.com/" is a URL whose host is evil.example.com. Reading
	 * the part before the '@' as the host is the classic way to be fooled by one.
	 */
	@Test
	public void userinfoDoesNotDisguiseTheRealHost() {
		assertEquals("evil.example.com", GuardRuleEngine.hostOf("https://www.example-site.com@evil.example.com/x"));
		assertEquals("evil.example.com", GuardRuleEngine.hostOf("https://evil.example.com:8443/x"));
		assertEquals("www.example-site.com", GuardRuleEngine.hostOf("https://www.example-site.com/x?u=https://evil.example.com/"));

		// not absolute URLs, so not hosts
		assertEquals(null, GuardRuleEngine.hostOf("/login.htm"));
		assertEquals(null, GuardRuleEngine.hostOf("coins"));
		assertEquals(null, GuardRuleEngine.hostOf("mailto:someone@example.com"));
	}

	/**
	 * A disallowed host on the TARGET ITSELF is an open redirect, so the rule does not act at all -
	 * unlike a bad embedded parameter, which is only rewritten. The request carries on to
	 * cache/origin, which is Frontcache-as-usual rather than an outage.
	 */
	@Test
	public void aDisallowedTargetHostSkipsTheRule() {
		GuardRule rule = ruleByName("anon-analytics");

		assertEquals(null, engine.sanitizeTarget(rule, "https://evil.example.com/login.htm"));
	}

	@Test
	public void aRelativeTargetIsNeverTouched() {
		GuardRule rule = ruleByName("anon-analytics");

		assertEquals("/login.htm?return=%2Fen%2Fx.htm",
				engine.sanitizeTarget(rule, "/login.htm?return=%2Fen%2Fx.htm"));
	}

	/**
	 * "Unchanged" has to mean byte-identical: the sanitizer re-serializes the query to do its work,
	 * and the caller compares the result with the input to decide whether to rebuild the target. An
	 * empty segment quietly dropped here would turn every redirect into a rewritten one.
	 */
	@Test
	public void anUnusualButHarmlessQueryComesBackByteForByte() {
		GuardRule rule = ruleByName("anon-analytics");
		String[] targets = {
				"https://www.example-site.com/login.htm?a=1&",
				"https://www.example-site.com/login.htm?&a=1",
				"https://www.example-site.com/login.htm?a=1&&b=2",
				"https://www.example-site.com/login.htm?",
				"https://www.example-site.com/login.htm",
		};

		for (String target : targets)
			assertEquals(target, engine.sanitizeTarget(rule, target));
	}

	/**
	 * With no public host to put there instead, a disallowed embedded URL is dropped rather than
	 * left in place - and the rule still acts. Losing a return= costs the visitor their place;
	 * skipping the guard would let the abusive request through to origin, which is the thing the
	 * rule exists to stop.
	 */
	@Test
	public void withNoOwnSiteADisallowedEmbeddedHostIsDropped() {
		GuardRule rule = ruleByName("anon-analytics");
		String saved = FCConfig.getProperty("front-cache.default-domain", "");
		try {
			FCConfig.setProperty("front-cache.default-domain", "");

			assertEquals("https://www.example-site.com/login.htm?a=1",
					engine.sanitizeTarget(rule,
							"https://www.example-site.com/login.htm?return=https%3A%2F%2Forigin.example-site.com%2Fx&a=1"));
		} finally {
			FCConfig.setProperty("front-cache.default-domain", saved);
		}
	}

	@Test
	public void startupProbesDoNotInflateHitCounters() {
		// load() self-checks the health-check / management / dashboard-stream paths against an IP host;
		// those synthetic probes must not look like traffic in the management API's hit counts
		GuardRuleEngine fresh = new GuardRuleEngine(MAX_URI_LENGTH);

		for (GuardRule rule : fresh.getRules())
			assertEquals("rule " + rule.getName() + " counted a startup probe", 0, rule.getHits());
	}

	@Test
	public void hitCountersCountMatches() {
		GuardRule ipAccess = ruleByName("ip-access");
		long before = ipAccess.getHits();

		engine.evaluate(GuardRuleEngine.probeContext("http://160.202.254.65/a.htm"));
		engine.evaluate(GuardRuleEngine.probeContext("http://160.202.254.65/b.htm"));

		assertEquals(before + 2, ipAccess.getHits());
	}

	// ---- per-IP rate limiting ----------------------------------------------------------------

	@Test
	public void aRateLimitedClientIsRejectedWith429AndTheConditionReadsAsWritten() {
		ClientIpResolver.install(new ClientIpResolver("", "X-Forwarded-For"));
		try {
			GuardRule apiFlood = ruleByName("api-flood");
			assertEquals("uri~^/api/ ; rate:3/10s", apiFlood.getCondition());

			for (int i = 0; i < 3; i++)
				assertFalse("request " + (i + 1) + " of 3 must pass",
						engine.evaluate(apiRequest("203.0.113.7")).isTerminal());

			RequestContext overLimit = apiRequest("203.0.113.7");
			GuardOutcome outcome = engine.evaluate(overLimit);

			assertTrue(outcome.isTerminal());
			assertEquals("api-flood", outcome.getRule().getName());
			assertEquals(429, outcome.getAction().getStatus());
			assertTrue("Retry-After must be carried to the response", 0 < overLimit.getGuardRetryAfterSeconds());

			assertFalse("a different client is unaffected", engine.evaluate(apiRequest("198.51.100.9")).isTerminal());
		} finally {
			ClientIpResolver.reload();
		}
	}

	@Test
	public void theStartupSelfCheckDoesNotSpendAnyClientsBudget() {
		// load() evaluates the health-check / management / dashboard paths against every rule. Those
		// probes must not touch the counter - otherwise every reload quietly consumes a budget, and
		// the self-check would report nonsense for a rate rule.
		GuardRuleEngine fresh = new GuardRuleEngine(MAX_URI_LENGTH);

		for (GuardRule rule : fresh.getRules())
			assertEquals("rule " + rule.getName() + " counted a startup probe", 0, rule.getHits());
	}

	// ---- trap: a honeypot rule ---------------------------------------------------------------

	private static final GuardRuleParser PARSER = new GuardRuleParser(java.util.Collections.<String>emptySet());

	/**
	 * A trap is a client's request to a path no visitor is ever sent to. An {@code <fc:include>} of it carries the
	 * visitor's address but is the origin's page asking - an origin page that included the trap path would otherwise
	 * tag every visitor of that page.
	 */
	@Test
	public void aTrapMatchesAClientsRequestNeverAnInclude() {
		GuardRule trap = PARSER.parse("honeypot | uri~^/no-crawl/ | reject:404 | trap");
		GuardRule plain = PARSER.parse("plain | uri~^/no-crawl/ | reject:404");

		RequestContext request = probeRequestContext("/no-crawl/a.htm", "203.0.113.7");
		assertTrue("a load-time probe has no request type, and sees a trap as any other rule", trap.matches(request));

		request.setRequestType(FCHeaders.COMPONENT_TOPLEVEL);
		assertTrue(trap.matches(request));

		for (String include : List.of(FCHeaders.COMPONENT_INCLUDE, "include-async"))
		{
			request.setRequestType(include);
			assertFalse(include, trap.matches(request));
			assertTrue("only a trap skips includes", plain.matches(request));
		}
	}

	/**
	 * Who fell into the trap is the one thing a trap answers, so its log line names the address this node resolved -
	 * through the trusted proxies, as the limiter and client-ip: do - never the log's best-effort client-IP column,
	 * which is whatever the first forwarding header says, i.e. whatever the scanner wrote.
	 */
	@Test
	public void aTrapsLogReasonNamesTheResolvedAddressNotAForgedOne() {
		ClientIpResolver.install(new ClientIpResolver("", "X-Forwarded-For"));
		try {
			GuardRule trap = PARSER.parse("honeypot | uri~^/no-crawl/ | reject:404 | trap");
			RequestContext forged = request("/no-crawl/a.htm", "203.0.113.7", "192.0.2.66");

			assertEquals("honeypot#203.0.113.7", trap.logReason(forged, false));
			assertEquals("a dry-run trap names the address too", "honeypot:dry-run#203.0.113.7",
					trap.logReason(forged, true));

			GuardRule plain = PARSER.parse("plain | uri~^/no-crawl/ | reject:404");
			assertEquals("any other rule's reason is its name, as before", "plain", plain.logReason(forged, false));
			assertEquals("plain:dry-run", plain.logReason(forged, true));
		} finally {
			ClientIpResolver.reload();
		}

		ClientIpResolver.install(new ClientIpResolver("127.0.0.1", "X-Forwarded-For"));
		try {
			GuardRule trap = PARSER.parse("honeypot | uri~^/no-crawl/ | reject:404 | trap");
			assertEquals("from a trusted proxy, the address it forwarded", "honeypot#192.0.2.66",
					trap.logReason(request("/no-crawl/a.htm", "127.0.0.1", "192.0.2.66"), false));
		} finally {
			ClientIpResolver.reload();
		}
	}

	/** The rate rule's reason is unchanged by the trap: its address on a refusal, none on a dry-run line. */
	@Test
	public void aRateRulesLogReasonIsAsItWas() {
		ClientIpResolver.install(new ClientIpResolver("", "X-Forwarded-For"));
		try {
			GuardRule apiFlood = ruleByName("api-flood");
			RequestContext refused = apiRequest("203.0.113.8");
			assertEquals("api-flood", apiFlood.logReason(refused, false));
			refused.setGuardRetryAfterSeconds(5);
			assertEquals("api-flood#203.0.113.8", apiFlood.logReason(refused, false));
			assertEquals("api-flood:dry-run", apiFlood.logReason(refused, true));
		} finally {
			ClientIpResolver.reload();
		}
	}

	/** A top-level request from {@code remoteAddr} carrying {@code X-Forwarded-For: forwardedFor}. */
	private static RequestContext request(String uri, final String remoteAddr, final String forwardedFor) {
		RequestContext context = new RequestContext();
		context.setFrontCacheProtocol("https");
		context.setFrontCacheHost("www.example-site.com");
		context.setRequestURI(uri);
		context.setRequestQueryString("");
		context.setRequestType(FCHeaders.COMPONENT_TOPLEVEL);
		context.setRequest((HttpServletRequest) Proxy.newProxyInstance(GuardRuleEngineTest.class.getClassLoader(),
				new Class[] { HttpServletRequest.class }, (proxy, method, args) -> {
					switch (method.getName())
					{
					case "getRemoteAddr":
						return remoteAddr;
					case "getHeader":
						return "X-Forwarded-For".equalsIgnoreCase((String) args[0]) ? forwardedFor : null;
					case "getHeaders":
						return java.util.Collections.enumeration("X-Forwarded-For".equalsIgnoreCase((String) args[0])
								? List.of(forwardedFor) : List.<String>of());
					case "getMethod":
						return "GET";
					default:
						return null;
					}
				}));
		return context;
	}

	/**
	 * A top-level request to /api from one address. Rate limiting keys on the socket peer here (the
	 * test installs a resolver with no trusted proxies), and only counts toplevel requests.
	 */
	private static RequestContext apiRequest(final String remoteAddr) {
		RequestContext context = probeRequestContext("/api/items.htm", remoteAddr);
		context.setRequestType(FCHeaders.COMPONENT_TOPLEVEL);
		return context;
	}

	private static RequestContext probeRequestContext(String uri, final String remoteAddr) {
		// Built by hand rather than from probeContext(): that one marks itself as a load-time probe,
		// and this stands in for real traffic.
		RequestContext context = new RequestContext();
		context.setFrontCacheProtocol("https");
		context.setFrontCacheHost("www.example-site.com");
		context.setRequestURI(uri);
		context.setRequestQueryString("");

		context.setRequest((HttpServletRequest) Proxy.newProxyInstance(
				GuardRuleEngineTest.class.getClassLoader(),
				new Class[] { HttpServletRequest.class },
				new InvocationHandler() {
					@Override
					public Object invoke(Object proxy, Method method, Object[] args) {
						switch (method.getName())
						{
						case "getRemoteAddr":
							return remoteAddr;
						case "getHeaders":
							return java.util.Collections.enumeration(java.util.Collections.<String>emptyList());
						case "getMethod":
							return "GET";
						case "getServerPort":
							return Integer.valueOf(443);
						default:
							return null;
						}
					}
				}));

		return context;
	}

	private GuardRule ruleByName(String name) {
		for (GuardRule rule : engine.getRules())
			if (name.equals(rule.getName()))
				return rule;

		throw new IllegalStateException("rule not loaded: " + name);
	}

	/**
	 * Probe context plus a stand-in servlet request, so the cookie / method predicates have
	 * something to read. A dynamic proxy keeps this to a few lines - HttpServletRequest has far too
	 * many methods to implement by hand, and the core module has no mocking library.
	 */
	// ---- validate(): the dry parse behind the console's Save ---------------------------------

	/**
	 * {@code validate} runs through the same parser and the same redirect-host allowlist the engine
	 * loads with, so what the console refuses to save is exactly what this node would have refused to
	 * load - and the operator finds out while the text is still in front of them, with a line number,
	 * instead of from an error.log line after the fact.
	 */
	@Test
	public void validateAcceptsAGoodFile() {
		List<String> errors = engine.validate(
				"# comment\n"
				+ "\n"
				+ "ping-by-ip | uri~^/fc-ping\\.jsp$ | allow\n"
				+ "own-site   | uri~^/own-site\\.htm | redirect:302 https://own.example.com/welcome.htm\n"
				+ "noisy      | uri~^/search\\.htm ; client-type:bot | reject:429 Slow Down | dry-run\n");

		assertTrue("expected no errors, got " + errors, errors.isEmpty());
	}

	/**
	 * Every kind of bad line the fixture file holds, reported with its line number. Each of these is a
	 * line the loader skips with an error today - which is precisely why the console has to refuse the
	 * save: the alternative is a rule that sits in the file looking active and does nothing.
	 */
	@Test
	public void validateReportsEveryBadLineWithItsNumber() {
		List<String> errors = engine.validate(
				"ping-by-ip     | uri~^/fc-ping\\.jsp$ | allow\n"        // 1 - fine
				+ "open-redirect  | uri~^/anything | redirect:302 https://evil.example.com/\n" // 2
				+ "bad-regex      | uri~^/[unclosed | allow\n"            // 3
				+ "unknown-pred   | cookies:hruc | allow\n"               // 4
				+ "no-action      | uri~^/x\n");                          // 5

		assertEquals("expected one error per bad line, got " + errors, 4, errors.size());
		assertTrue(errors.get(0).startsWith("line 2:"));
		assertTrue(errors.get(1).startsWith("line 3:"));
		assertTrue(errors.get(2).startsWith("line 4:"));
		assertTrue(errors.get(3).startsWith("line 5:"));
	}

	/**
	 * Validation must not touch anything live.
	 *
	 * It parses rate-limit and pace rules, whose counters live in process-wide registries, and a rule
	 * list the engine is serving from. Validating a file the operator has not saved yet must not swap
	 * the rules, reset a hit counter, create a bucket or rebuild one - otherwise looking at a draft
	 * would change how the node behaves. Until 2.16.0 the parser bound a rate rule's bucket itself, so
	 * a draft changing a live rule's limit rebuilt its bucket: the live rule kept counting in the old
	 * array while the metrics and the guard summary read the new, empty one, until the next reload.
	 */
	@Test
	public void validateLeavesTheLiveRulesAlone() {
		List<GuardRule> before = engine.getRules();
		WindowLimiter liveLimiter = limiter("api-flood");
		org.frontcache.guard.ratelimit.PaceSchedule liveSchedule = schedule("pace-a");
		int limiters = GuardRateLimiterRegistry.getLimiters().size();
		int schedules = org.frontcache.guard.ratelimit.GuardPaceRegistry.getSchedules().size();

		List<String> errors = engine.validate("brand-new | uri~^/nothing/ ; rate:99/1s | reject:429\n"
				+ "api-flood | uri~^/api/ ; rate:50/1m key=prefix | reject:429\n"
				+ "pace-a | uri~^/pace/a/ | pace:5/1s key=prefix\n");

		assertTrue("the draft is a good file: " + errors, errors.isEmpty());
		assertSame("the live rule list must be the same object", before, engine.getRules());
		assertSame("a live bucket the draft changes is not rebuilt", liveLimiter, limiter("api-flood"));
		assertEquals(3, liveLimiter.getLimit());
		assertEquals("ip", liveLimiter.getKey());
		assertSame("nor a live pace schedule", liveSchedule, schedule("pace-a"));
		assertEquals("no bucket is created for a rule only the draft has", limiters, GuardRateLimiterRegistry.getLimiters().size());
		assertEquals(schedules, org.frontcache.guard.ratelimit.GuardPaceRegistry.getSchedules().size());
	}

	private static WindowLimiter limiter(String bucket) {
		for (WindowLimiter limiter : GuardRateLimiterRegistry.getLimiters())
			if (bucket.equals(limiter.getBucket()))
				return limiter;
		throw new AssertionError("no live rate-limit bucket '" + bucket + "'");
	}

	private static org.frontcache.guard.ratelimit.PaceSchedule schedule(String bucket) {
		for (org.frontcache.guard.ratelimit.PaceSchedule schedule : org.frontcache.guard.ratelimit.GuardPaceRegistry.getSchedules())
			if (bucket.equals(schedule.getBucket()))
				return schedule;
		throw new AssertionError("no live pace bucket '" + bucket + "'");
	}

	private static RequestContext requestContext(String url, final Cookie[] cookies) {
		RequestContext context = GuardRuleEngine.probeContext(url);

		HttpServletRequest request = (HttpServletRequest) Proxy.newProxyInstance(
				GuardRuleEngineTest.class.getClassLoader(),
				new Class[] { HttpServletRequest.class },
				new InvocationHandler() {
					@Override
					public Object invoke(Object proxy, Method method, Object[] args) {
						switch (method.getName())
						{
						case "getCookies":
							return cookies;
						case "getMethod":
							return "GET";
						case "getServerPort":
							return Integer.valueOf(443);
						case "getHeader":
							return null;
						default:
							return null;
						}
					}
				});

		context.setRequest(request);
		return context;
	}

}
