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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;

import org.frontcache.FCConfig;
import org.frontcache.core.FCHeaders;
import org.frontcache.core.RequestContext;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Guard scores (ideas O3, W1): {@code score <name>
 * <weight>} rules add to a request's score and decide nothing; {@code score:<name>>=<n>} reads it. Run through a real
 * engine over a rules file, as a node loads it.
 */
public class GuardScoreTest {

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private String previousHome;

	private static final String DATACENTER = "203.0.113.7";
	private static final String HOME_ADDRESS = "198.51.100.9";

	private static final String RULES = String.join("\n",
			"exempt     | uri~^/fc-ping | allow",
			"s-dc       | client-ip:203.0.113.0/24 | score suspicion +2",
			"s-no-lang  | !header:Accept-Language  | score suspicion +2",
			"s-pass     | header:X-Pass            | score suspicion -4",
			"s-new      | header:X-New             | score suspicion +5 | dry-run",
			"s-other    | header:X-Other           | score other",
			"pair       | score:suspicion>=4       | reject:403 suspicious",
			"");

	@Before
	public void setUp() throws IOException {
		FCConfig.getProperty("front-cache.id"); // see ChallengeRuleTest: FCConfig reads its properties once
		previousHome = System.getProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY);
		FCConfig.setProperty("front-cache.guard-rules.enabled", "true");
		org.frontcache.guard.ratelimit.GuardRateLimiterRegistry.reset();
	}

	@After
	public void tearDown() {
		org.frontcache.guard.ratelimit.GuardRateLimiterRegistry.reset();
		if (null == previousHome)
			System.clearProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY);
		else
			System.setProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY, previousHome);
	}

	private GuardRuleEngine engine(String rules) throws IOException {
		File home = folder.newFolder();
		new File(home, "conf").mkdirs();
		Files.writeString(new File(home, "conf/guard-rules.conf").toPath(), rules, StandardCharsets.UTF_8);
		System.setProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY, home.getAbsolutePath());
		return new GuardRuleEngine(4096);
	}

	/** A client's request from {@code address}, carrying {@code headers}. */
	private static RequestContext request(String address, Map<String, String> headers) {
		RequestContext context = new RequestContext();
		context.setFrontCacheProtocol("https");
		context.setFrontCacheHost("www.example-site.com");
		context.setRequestURI("/en/page.htm");
		context.setRequestQueryString("");
		context.setRequestType(FCHeaders.COMPONENT_TOPLEVEL);
		context.setRequest((HttpServletRequest) Proxy.newProxyInstance(GuardScoreTest.class.getClassLoader(),
				new Class[] { HttpServletRequest.class }, (proxy, method, args) -> {
					switch (method.getName())
					{
					case "getRemoteAddr":
						return address;
					case "getHeader":
						return headers.get((String) args[0]);
					case "getHeaders":
						String value = headers.get((String) args[0]);
						return Collections.enumeration((null != value) ? List.of(value) : List.<String>of());
					case "getMethod":
						return "GET";
					default:
						return null;
					}
				}));
		return context;
	}

	private static Map<String, String> lang(String... more) {
		Map<String, String> headers = new java.util.HashMap<String, String>();
		headers.put("Accept-Language", "en");
		for (String header : more)
			headers.put(header, "1");
		return headers;
	}

	private static GuardRule rule(GuardRuleEngine engine, String name) {
		for (GuardRule rule : engine.getRules())
			if (name.equals(rule.getName()))
				return rule;
		throw new AssertionError("no rule " + name);
	}

	// ---- weak alone, strong in pairs -------------------------------------------------------------------

	@Test
	public void aWeakSignalAloneNeverReachesTheThresholdTwoDo() throws IOException {
		GuardRuleEngine engine = engine(RULES);

		RequestContext oneSignal = request(DATACENTER, lang());
		GuardOutcome served = engine.evaluate(oneSignal);
		assertFalse("a datacenter address alone (2) is below 4", served.isTerminal());
		assertEquals(2, GuardScores.total(oneSignal, "suspicion"));

		RequestContext twoSignals = request(DATACENTER, Map.of());
		GuardOutcome refused = engine.evaluate(twoSignals);
		assertTrue("a datacenter address with no Accept-Language (2 + 2) is 4", refused.isTerminal());
		assertEquals("pair", refused.getRule().getName());
		assertEquals(4, GuardScores.total(twoSignals, "suspicion"));

		RequestContext clean = request(HOME_ADDRESS, lang());
		assertFalse(engine.evaluate(clean).isTerminal());
		assertEquals(0, GuardScores.total(clean, "suspicion"));
		assertNull("a request no score rule matched allocates no scores", GuardScores.existing(clean));
	}

	@Test
	public void aNegativeWeightTakesAway() throws IOException {
		GuardRuleEngine engine = engine(RULES);
		Map<String, String> passHolder = new java.util.HashMap<String, String>();
		passHolder.put("X-Pass", "1");

		RequestContext context = request(DATACENTER, passHolder);
		assertFalse(engine.evaluate(context).isTerminal());
		assertEquals(0, GuardScores.total(context, "suspicion"));
	}

	@Test
	public void scoresAreKeptApartByName() throws IOException {
		GuardRuleEngine engine = engine(RULES);
		RequestContext context = request(HOME_ADDRESS, lang("X-Other"));
		engine.evaluate(context);
		assertEquals("the default weight is +1", 1, GuardScores.total(context, "other"));
		assertEquals(0, GuardScores.total(context, "suspicion"));
	}

	// ---- what a score rule does not do -------------------------------------------------------------------

	@Test
	public void aScoreRuleCountsAHitAndIsNeitherLoggedNorADryRunMatch() throws IOException {
		GuardRuleEngine engine = engine(RULES);
		GuardRule dc = rule(engine, "s-dc");
		long hits = dc.getHits();

		RequestContext context = request(DATACENTER, lang());
		GuardOutcome outcome = engine.evaluate(context);

		assertEquals(hits + 1, dc.getHits());
		assertTrue(outcome.getDryRunMatches().isEmpty());
		assertNull("the request log's guard column names nothing - no rule read the score and matched",
				GuardScores.withContributors(context, outcome.logSummary()));
		assertEquals(GuardAction.DISPOSITION_SCORED, dc.getAction().getDisposition());
		assertEquals(GuardAction.Type.SCORE, dc.getAction().getType());
	}

	@Test
	public void aDryRunScoreRuleCountsItsHitsAndAddsNothing() throws IOException {
		GuardRuleEngine engine = engine(RULES);
		GuardRule fresh = rule(engine, "s-new");
		long hits = fresh.getHits();

		RequestContext context = request(HOME_ADDRESS, lang("X-New"));
		GuardOutcome outcome = engine.evaluate(context);

		assertEquals(hits + 1, fresh.getHits());
		assertEquals(0, GuardScores.total(context, "suspicion"));
		assertFalse(outcome.isTerminal());
		assertTrue("a dry-run signal is not a dry-run match: it would write a line per request",
				outcome.getDryRunMatches().isEmpty());
	}

	@Test
	public void anIncludeAndAProbeAreScoredByNobody() throws IOException {
		GuardRuleEngine engine = engine(RULES);
		GuardRule dc = rule(engine, "s-dc");
		long hits = dc.getHits();

		RequestContext include = request(DATACENTER, Map.of());
		include.setRequestType(FCHeaders.COMPONENT_INCLUDE);
		assertFalse(engine.evaluate(include).isTerminal());
		assertEquals(0, GuardScores.total(include, "suspicion"));

		RequestContext probe = request(DATACENTER, Map.of());
		probe.setGuardProbe();
		assertFalse(engine.evaluate(probe).isTerminal());
		assertEquals(0, GuardScores.total(probe, "suspicion"));

		assertEquals(hits, dc.getHits());
	}

	@Test
	public void anExemptionAboveScoresNobody() throws IOException {
		GuardRuleEngine engine = engine(RULES);
		RequestContext ping = request(DATACENTER, Map.of());
		ping.setRequestURI("/fc-ping.jsp");
		GuardOutcome outcome = engine.evaluate(ping);
		assertEquals("exempt", outcome.getAllowRule().getName());
		assertEquals(0, GuardScores.total(ping, "suspicion"));
	}

	@Test
	public void aContextEvaluatedTwiceIsNotSummedTwice() throws IOException {
		GuardRuleEngine engine = engine(RULES);
		RequestContext context = request(DATACENTER, lang());
		engine.evaluate(context);
		engine.evaluate(context);
		assertEquals(2, GuardScores.total(context, "suspicion"));
	}

	@Test
	public void aCopyAndAnIncludeCarryNoScores() throws IOException {
		GuardRuleEngine engine = engine(RULES);
		RequestContext context = request(DATACENTER, lang());
		engine.evaluate(context);
		assertEquals(2, GuardScores.total(context, "suspicion"));
		assertEquals(0, GuardScores.total(context.copy(), "suspicion"));
		assertEquals(0, GuardScores.total(context.forInclude(FCHeaders.COMPONENT_INCLUDE), "suspicion"));
	}

	// ---- a decision names its contributors ----------------------------------------------------------------

	@Test
	public void aRefusalNamesTheRulesThatAddedAndItsLineTheTotal() throws IOException {
		GuardRuleEngine engine = engine(RULES);
		RequestContext context = request(DATACENTER, Map.of());
		GuardOutcome outcome = engine.evaluate(context);

		assertEquals("s-dc:scored,s-no-lang:scored,pair:rejected",
				GuardScores.withContributors(context, outcome.logSummary()));
		assertEquals("pair#score:suspicion=4", outcome.getRule().logReason(context, false));
	}

	@Test
	public void aDryRunReaderNamesItsContributorsToo() throws IOException {
		GuardRuleEngine engine = engine(String.join("\n",
				"s-dc  | client-ip:203.0.113.0/24 | score suspicion +2",
				"s-x   | header:X-Other           | score other +3",
				"watch | score:suspicion>=2       | reject:403 | dry-run",
				""));
		RequestContext context = request(DATACENTER, lang("X-Other"));
		GuardOutcome outcome = engine.evaluate(context);

		assertFalse(outcome.isTerminal());
		assertEquals("watch", outcome.getDryRunMatches().get(0).getName());
		assertEquals("only the contributors of the score the matching rule read",
				"s-dc:scored,watch:dry-run", GuardScores.withContributors(context, outcome.logSummary()));
		assertEquals("watch:dry-run#score:suspicion=2", outcome.getDryRunMatches().get(0).logReason(context, true));
	}

	@Test
	public void belowIsTheNegation() throws IOException {
		GuardRuleEngine engine = engine(String.join("\n",
				"s-dc | client-ip:203.0.113.0/24 | score suspicion +2",
				"low  | !score:suspicion>=2 ; uri~^/en/ | reject:404",
				""));
		assertTrue(engine.evaluate(request(HOME_ADDRESS, lang())).isTerminal());
		assertFalse(engine.evaluate(request(DATACENTER, lang())).isTerminal());
		assertEquals("!score:suspicion>=2 ; uri~^/en/", rule(engine, "low").getCondition());
	}

	// ---- the window: cost=score: (W2) -------------------------------------------------------------------

	private static final String WINDOW = String.join("\n",
			"s-bot  | header:X-Bot | score suspicion +3",
			"heavy  | rate:10/1m cost=score:suspicion | reject:429 slow down",
			"");

	@Test
	public void theWindowSumsAClientsScoresAndRefusesAboveTheLimit() throws IOException {
		GuardRuleEngine engine = engine(WINDOW);
		for (int i = 1; i <= 3; i++)
			assertFalse("score " + (3 * i) + " of 10", engine.evaluate(request(HOME_ADDRESS, lang("X-Bot"))).isTerminal());

		RequestContext fourth = request(HOME_ADDRESS, lang("X-Bot"));
		GuardOutcome refused = engine.evaluate(fourth);
		assertTrue("12 is over 10", refused.isTerminal());
		assertEquals("heavy", refused.getRule().getName());
		assertTrue(0 < fourth.getGuardRetryAfterSeconds());
		assertEquals("s-bot:scored,heavy:rejected", GuardScores.withContributors(fourth, refused.logSummary()));
		assertEquals("heavy#" + HOME_ADDRESS + "#score:suspicion=3", refused.getRule().logReason(fourth, false));

		assertTrue("a client over its score has every request refused - one that scored nothing too",
				engine.evaluate(request(HOME_ADDRESS, lang())).isTerminal());
		assertFalse("another client keeps its own window", engine.evaluate(request(DATACENTER, lang())).isTerminal());
		assertEquals("heavy reads suspicion", List.of("suspicion"), rule(engine, "heavy").getReadScores());
	}

	@Test
	public void aThresholdBeforeTheWindowSparesTheClientsCleanRequests() throws IOException {
		GuardRuleEngine engine = engine(String.join("\n",
				"s-bot  | header:X-Bot | score suspicion +3",
				"heavy  | score:suspicion>=3 ; rate:5/1m cost=score:suspicion | reject:429 slow down",
				""));
		assertFalse(engine.evaluate(request(HOME_ADDRESS, lang("X-Bot"))).isTerminal());
		assertTrue("6 is over 5", engine.evaluate(request(HOME_ADDRESS, lang("X-Bot"))).isTerminal());
		assertFalse("a request that scored nothing never reaches the counter",
				engine.evaluate(request(HOME_ADDRESS, lang())).isTerminal());
	}

	@Test
	public void aPrefixKeySumsTheScoresOfANetwork() throws IOException {
		GuardRuleEngine engine = engine(String.join("\n",
				"s-bot  | header:X-Bot | score suspicion +3",
				"heavy  | rate:10/1m cost=score:suspicion key=prefix | reject:429 slow down",
				""));
		assertFalse(engine.evaluate(request("198.51.100.1", lang("X-Bot"))).isTerminal());
		assertFalse(engine.evaluate(request("198.51.100.2", lang("X-Bot"))).isTerminal());
		assertFalse(engine.evaluate(request("198.51.100.3", lang("X-Bot"))).isTerminal());
		assertTrue("the /24's fourth scored request, from a fourth address",
				engine.evaluate(request("198.51.100.4", lang("X-Bot"))).isTerminal());
	}

	@Test
	public void aDryRunWindowCountsAndRefusesNobody() throws IOException {
		GuardRuleEngine engine = engine(String.join("\n",
				"s-bot  | header:X-Bot | score suspicion +6",
				"heavy  | rate:10/1m cost=score:suspicion | reject:429 slow down | dry-run",
				""));
		assertFalse(engine.evaluate(request(HOME_ADDRESS, lang("X-Bot"))).isTerminal());
		RequestContext second = request(HOME_ADDRESS, lang("X-Bot"));
		GuardOutcome outcome = engine.evaluate(second);
		assertFalse(outcome.isTerminal());
		assertEquals("heavy", outcome.getDryRunMatches().get(0).getName());
		assertEquals("s-bot:scored,heavy:dry-run", GuardScores.withContributors(second, outcome.logSummary()));
	}

	@Test
	public void theWindowsGrammarIsChecked() throws IOException {
		engine("");
		String feeder = "s | header:X | score suspicion +1\n";
		assertTrue(refusals(feeder + "r | rate:10/1m cost=score:suspicion | reject:429\n").isEmpty());
		assertRefused(feeder + "r | rate:10/1m cost=score:Suspicion | reject:429\n", "not a score name");
		assertRefused(feeder + "r | rate:10/1m cost=score: | reject:429\n", "not a score name");
		assertRefused(feeder + "r | rate:10/1m cost=score:suspicion count-if=status:404 | reject:429\n",
				"count-if=status:404 is refused");
		assertRefused(feeder + "r | rate:10/1m cost=score:suspicion scope=all | reject:429\n", "scope=all is refused");
		assertRefused(feeder + "r | rate:10s/1m cost=score:suspicion | reject:429\n", "is a time");
		assertRefused(feeder + "r | rate:10/1m cost=score:other | reject:429\n", "no rule above");
		assertRefused("r | rate:10/1m cost=score:suspicion | reject:429\n" + feeder, "line 1", "no rule above");
		assertRefused(feeder + "a | uri~^/a ; rate:10/1m bucket=shared cost=score:suspicion | reject:429\n"
				+ "b | uri~^/b ; rate:10/1m bucket=shared | reject:429\n", "line 3", "cost=score:suspicion");
	}

	// ---- the file: grammar and order ----------------------------------------------------------------------

	@Test
	public void theRulesAreReportedAsWritten() throws IOException {
		GuardRuleEngine engine = engine(RULES);
		assertEquals("s-dc | client-ip:203.0.113.0/24 | score suspicion +2", rule(engine, "s-dc").toString());
		assertEquals("s-pass | header:X-Pass | score suspicion -4", rule(engine, "s-pass").toString());
		assertEquals("s-other | header:X-Other | score other +1", rule(engine, "s-other").toString());
		assertEquals("s-new | header:X-New | score suspicion +5 | dry-run", rule(engine, "s-new").toString());
		assertEquals("pair | score:suspicion>=4 | reject:403", rule(engine, "pair").toString());
		assertEquals(List.of("suspicion"), rule(engine, "pair").getReadScores());
	}

	@Test
	public void theWholeFixtureLoads() throws IOException {
		GuardRuleEngine engine = engine(RULES);
		assertEquals(7 + 2, engine.getRules().size()); // and the two built-ins
	}

	private static List<String> refusals(String rules) throws IOException {
		return new GuardRuleEngine(4096).validate(rules);
	}

	private static void assertRefused(String rules, String... fragments) throws IOException {
		List<String> errors = refusals(rules);
		assertEquals(rules + " -> " + errors, 1, errors.size());
		for (String fragment : fragments)
			assertTrue(errors.get(0) + " should say " + fragment, errors.get(0).contains(fragment));
	}

	@Test
	public void aReaderNeedsAFeederAboveIt() throws IOException {
		engine(""); // a home for FCConfig
		assertRefused("pair | score:suspicion>=4 | reject:403\ns-dc | client-ip:203.0.113.0/24 | score suspicion +2\n",
				"line 1", "no rule above");
		assertRefused("s-dc | client-ip:203.0.113.0/24 | score suspicion +2\npair | score:suspicon>=4 | reject:403\n",
				"line 2", "'suspicon'");
	}

	@Test
	public void aFeederBelowAReaderIsRefusedNamingIt() throws IOException {
		engine("");
		List<String> errors = refusals(String.join("\n",
				"s-dc   | client-ip:203.0.113.0/24 | score suspicion +2",
				"pair   | score:suspicion>=4       | reject:403",
				"s-lang | !header:Accept-Language  | score suspicion +2",
				""));
		assertEquals(errors.toString(), 1, errors.size());
		assertTrue(errors.get(0), errors.get(0).startsWith("line 3"));
		assertTrue(errors.get(0), errors.get(0).contains("move this rule above 'pair'"));
	}

	@Test
	public void aRuleMayReadAScoreAndAddToIt() throws IOException {
		engine("");
		assertTrue(refusals(String.join("\n",
				"s-dc     | client-ip:203.0.113.0/24 | score suspicion +2",
				"escalate | score:suspicion>=2 ; header:X-Other | score suspicion +2",
				"pair     | score:suspicion>=4 | reject:403",
				"")).isEmpty());
	}

	@Test
	public void aFileNamesAtMostSixteenScores() throws IOException {
		engine("");
		List<String> lines = new ArrayList<String>();
		for (int i = 1; i <= GuardScores.MAX_SCORES + 1; i++)
			lines.add("s" + i + " | header:X-" + i + " | score score" + i + " +1");
		List<String> errors = refusals(String.join("\n", lines) + "\n");
		assertEquals(errors.toString(), 1, errors.size());
		assertTrue(errors.get(0), errors.get(0).startsWith("line 17"));
		assertTrue(errors.get(0), errors.get(0).contains("16 scores"));
	}

	@Test
	public void theGrammarIsChecked() throws IOException {
		engine("");
		assertRefused("s | header:X | score\n", "needs a name");
		assertRefused("s | header:X | score Suspicion\n", "not a score name");
		assertRefused("s | header:X | score suspicion 0\n", "-100..-1 or +1..+100");
		assertRefused("s | header:X | score suspicion +101\n", "-100..-1 or +1..+100");
		assertRefused("s | header:X | score suspicion -101\n", "-100..-1 or +1..+100");
		assertRefused("s | header:X | score suspicion two\n", "not a weight");
		assertRefused("s | header:X | score suspicion +1 +2\n", "a name and a weight");
		assertRefused("s | header:X | score suspicion +1 | trap\n", "answers nothing");
		assertRefused("s | header:X | delay:1s => score suspicion\n", "a score is not held");
		assertRefused("s | header:X | challenge pow else score suspicion\n", "reject or redirect");
		assertRefused("s | header:X | score suspicion | on-error=allow\n", "on-error=allow");

		String feeder = "s | header:X | score suspicion +1\n";
		assertRefused(feeder + "r | score:suspicion | reject:403\n", "needs <name>>=<n>");
		assertRefused(feeder + "r | score:suspicion>=0 | reject:403\n", "1..10000");
		assertRefused(feeder + "r | score:suspicion>=10001 | reject:403\n", "1..10000");
		assertRefused(feeder + "r | score:suspicion>=x | reject:403\n", "not a whole number");
		assertTrue(refusals(feeder + "r | score:suspicion>=10000 | reject:403\n").isEmpty());
		assertTrue("a bare weight is a positive one", refusals("s | header:X | score suspicion 3\n").isEmpty());
	}

	@Test
	public void aScoreIsNotReadInBotsConf() {
		try {
			GuardPredicateFactory.parse("score:suspicion>=4", GuardPredicateFactory.Scope.BOTS);
			throw new AssertionError("refused");
		} catch (GuardConfigException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("guard-rules.conf"));
		}
	}
}
