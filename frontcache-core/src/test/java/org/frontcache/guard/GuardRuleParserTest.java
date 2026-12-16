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
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import org.frontcache.core.RequestContext;
import org.junit.Test;

/**
 * Parsing and validation of single guard-rules.conf lines, plus the predicates they compile to.
 *
 * No FCConfig / FRONTCACHE_HOME involved: the parser takes its allowed-redirect-hosts set directly,
 * so these tests stay independent of whichever fixture home another test class installed first.
 */
public class GuardRuleParserTest {

	private static final Set<String> ALLOWED_HOSTS = new HashSet<String>(java.util.Arrays.asList("www.example-site.com"));

	private final GuardRuleParser parser = new GuardRuleParser(ALLOWED_HOSTS);

	private static RequestContext context(String url) {
		return GuardRuleEngine.probeContext(url);
	}

	@Test
	public void redirectRuleIsParsed() {
		GuardRule rule = parser.parse("ip-access | host:ip | redirect:301 https://www.example-site.com/en/welcome.htm");

		assertEquals("ip-access", rule.getName());
		assertEquals(GuardAction.Type.REDIRECT, rule.getAction().getType());
		assertEquals(301, rule.getAction().getStatus());
		assertEquals("https://www.example-site.com/en/welcome.htm", rule.getAction().getTarget());
		assertFalse(rule.isDryRun());
		assertEquals(GuardAction.DISPOSITION_REDIRECTED, rule.getAction().getDisposition());
	}

	@Test
	public void rejectRuleKeepsCustomBodyAndDryRunFlag() {
		GuardRule rule = parser.parse("noisy | uri~^/search\\.htm | reject:429 429 Slow Down | dry-run");

		assertEquals(GuardAction.Type.REJECT, rule.getAction().getType());
		assertEquals(429, rule.getAction().getStatus());
		assertEquals("429 Slow Down", rule.getAction().getBody());
		assertTrue(rule.isDryRun());
	}

	@Test
	public void allowRuleNeedsNoStatus() {
		GuardRule rule = parser.parse("ping | uri~^/fc-ping\\.jsp$ | allow");

		assertEquals(GuardAction.Type.ALLOW, rule.getAction().getType());
		// allow is an exemption, not an event - nothing to log
		assertEquals(null, rule.getAction().getDisposition());
	}

	@Test
	public void predicatesAreAndedAndNegationIsHonoured() {
		GuardRule rule = parser.parse("anon | uri~^/en/ccc/va/ ; !cookie:hruc | redirect:302 /login.htm");

		assertEquals(2, rule.getPredicates().size());
		// no servlet request behind a probe context -> no cookies -> !cookie:hruc holds
		assertTrue(rule.matches(context("https://www.example-site.com/en/ccc/va/visited-coins-analytics.htm")));
		// first predicate fails -> whole condition fails
		assertFalse(rule.matches(context("https://www.example-site.com/en/welcome.htm")));
	}

	@Test
	public void hostIpMatchesIpLiteralsOnly() {
		GuardRule rule = parser.parse("ip-access | host:ip | redirect:301 /en/welcome.htm");

		assertTrue(rule.matches(context("http://160.202.254.65/")));
		assertTrue("IPv6 literal", rule.matches(context("http://0:0:0:0:0:0:0:1/")));
		assertFalse(rule.matches(context("https://www.example-site.com/")));
		// a name that merely starts with digits is still a name
		assertFalse(rule.matches(context("https://1and1.example-site.com/")));
	}

	@Test
	public void queryAndUrlPredicatesSeeTheQueryString() {
		GuardRule query = parser.parse("q | query~itemType | reject:400 no");
		GuardRule url = parser.parse("u | url~^https://www\\.example-site\\.com/en/ | reject:400 no");

		RequestContext ctx = context("https://www.example-site.com/en/ccc/va/visited.htm?itemTypeFQ=itemType:coin");
		assertTrue(query.matches(ctx));
		assertTrue(url.matches(ctx));
		assertFalse(query.matches(context("https://www.example-site.com/en/welcome.htm")));
	}

	@Test
	public void relativeRedirectTargetIsAlwaysAllowed() {
		GuardRule rule = parser.parse("r | uri~^/x | redirect:302 /login.htm");
		assertEquals("/login.htm", rule.getAction().getTarget());
	}

	@Test
	public void redirectToUnlistedHostIsRefused() {
		// open-redirect protection: a stray config line must not be able to point traffic elsewhere
		assertRejected("evil | uri~^/x | redirect:302 https://evil.example.com/");
	}

	@Test
	public void malformedLinesAreRefused() {
		assertRejected("no-action | uri~^/x");                            // missing action
		assertRejected(" | uri~^/x | allow");                             // no name
		assertRejected("empty-cond |  | allow");                          // no condition
		assertRejected("bad-regex | uri~^/[unclosed | allow");            // invalid regex
		assertRejected("unknown-pred | cookies:hruc | allow");            // unknown predicate
		assertRejected("bad-status | uri~^/x | redirect:200 /y");         // 200 is not a redirect
		assertRejected("bad-status2 | uri~^/x | reject:302 nope");        // 302 is not a rejection
		assertRejected("no-target | uri~^/x | redirect:302");             // redirect without target
		assertRejected("unknown-flag | uri~^/x | allow | dry-runn");      // typo in the flag
	}

	@Test
	public void placeholdersExpandAgainstTheRequest() {
		GuardRule rule = parser.parse("anon | uri~^/en/ | redirect:302 /login.htm?return=${url:enc}&from=${host}${uri}${query}");

		String target = rule.getAction().resolveTarget(context("https://www.example-site.com/en/ccc/va/v.htm?a=1"));

		assertEquals("/login.htm?return=https%3A%2F%2Fwww.example-site.com%2Fen%2Fccc%2Fva%2Fv.htm%3Fa%3D1"
				+ "&from=www.example-site.com/en/ccc/va/v.htm?a=1", target);
	}

	/**
	 * "Same path, other host" - what a second layer sends a client that reached it directly. The host
	 * is followed by a placeholder rather than a '/', and was read as 'www.example-site.com${uri}${query}'
	 * and refused.
	 */
	@Test
	public void aPlaceholderRightAfterTheHostEndsTheHost() {
		GuardRule rule = parser.parse("direct | uri~^/en/ ; method:GET | redirect:301 https://www.example-site.com${uri}${query}");

		assertEquals("https://www.example-site.com/en/search.htm?a=1",
				rule.getAction().resolveTarget(context("https://origin.example-site.com/en/search.htm?a=1")));
	}

	@Test
	public void aPlaceholderAfterTheHostDoesNotExcuseADisallowedHost() {
		assertRejected("direct | uri~^/en/ | redirect:301 https://evil.example.com${uri}");
		assertRejected("direct | uri~^/en/ | redirect:301 https://www.example-site.com.evil.example.com${uri}");
		// a target whose whole host is a placeholder is still refused here - there is no host to check
		assertRejected("direct | uri~^/en/ | redirect:301 https://${host}${uri}");
	}

	@Test
	public void aTrapIsAFlagOfARuleThatAnswers() {
		GuardRule trap = parser.parse("honeypot | uri~^/no-crawl/ | reject:404 Not Found | trap");
		assertTrue(trap.isTrap());
		assertFalse(trap.isDryRun());
		assertTrue(trap.toString(), trap.toString().endsWith(" | trap"));

		GuardRule dryRun = parser.parse("honeypot | uri~^/no-crawl/ | reject:404 | TRAP | dry-run");
		assertTrue("flags in any order, any case", dryRun.isTrap());
		assertTrue(dryRun.isDryRun());

		assertTrue(parser.parse("honeypot | uri~^/no-crawl/ | redirect:302 /welcome.htm | trap").isTrap());
		assertFalse(parser.parse("plain | uri~^/no-crawl/ | reject:404").isTrap());

		assertRejected("honeypot | uri~^/no-crawl/ | allow | trap");               // an allow records nothing
		assertRejected("honeypot | uri~^/no-crawl/ | reject:404 | trap | trap");   // repeated
		assertRejected("honeypot | uri~^/no-crawl/ | reject:404 | traps");         // typo
	}

	@Test
	public void aTrapRefusedOnAnAllowSaysWhy() {
		try {
			parser.parse("honeypot | uri~^/no-crawl/ | allow | trap");
			fail("a trap on an allow rule");
		} catch (GuardConfigException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("not an allow rule"));
		}
	}

	@Test
	public void aMarkParsesAndReadsBackAsWritten() {
		GuardRule mark = parser.parse("seen | uri~^/fc-x/challenge/static/seen\\.css$ | mark");
		assertEquals(GuardAction.Type.MARK, mark.getAction().getType());
		assertEquals(GuardAction.DISPOSITION_MARKED, mark.getAction().getDisposition());
		assertEquals("mark", mark.getAction().toString());
		assertFalse(mark.isDryRun());
		assertEquals(GuardAction.Type.MARK, parser.parse("seen | uri~^/x | MARK").getAction().getType());
		assertTrue("a dry-run mark is a dry run", parser.parse("seen | uri~^/x | mark | dry-run").isDryRun());
		assertEquals(GuardAction.Type.MARK, parser.parse(mark.toString()).getAction().getType());
	}

	@Test
	public void aMarkAnswersNothingSoItIsNeitherATrapNorHeldNorAnElse() {
		for (String line : new String[] {
				"seen | uri~^/x | mark | trap",
				"seen | uri~^/x | delay:2s => mark",
				"seen | uri~^/x | challenge pow else mark",
				"seen | uri~^/x | pace:6/1m else mark" })
		{
			try {
				parser.parse(line);
				fail("refused: " + line);
			} catch (GuardConfigException expected) {
				// as designed
			}
		}
	}

	@Test
	public void unparseableLineNeverEscapesAsSomethingElse() {
		// every rejection is a GuardConfigException so the engine can skip exactly one line
		try {
			new GuardRuleParser(Collections.<String>emptySet()).parse("x | uri~^/y | redirect:302 https://www.example-site.com/");
			fail("expected GuardConfigException - no allowed hosts configured");
		} catch (GuardConfigException expected) {
			assertTrue(expected.getMessage().contains("not allowed"));
		}
	}

	// ---- delay:<d> => <answer> (2.15.0) --------------------------------------------------------------------------

	@Test
	public void aDelayHoldsARejectOrARedirectAndKeepsItsType() {
		GuardAction held = parser.parse("listed | client-ip:10.0.0.0/8 | delay:5s => reject:403 Listed").getAction();

		assertEquals(GuardAction.Type.REJECT, held.getType());
		assertEquals(403, held.getStatus());
		assertEquals("Listed", held.getBody());
		assertTrue(held.hasDelay());
		assertEquals(5000, held.getDelayMinMillis());
		assertEquals(5000, held.getDelayMaxMillis());
		assertEquals(5000, held.pickDelayMillis());
		assertEquals(GuardAction.DISPOSITION_REJECTED, held.getDisposition());

		GuardAction redirect = parser.parse("away | uri~^/old/ | delay:500ms => redirect:302 /new/").getAction();
		assertEquals(GuardAction.Type.REDIRECT, redirect.getType());
		assertEquals("/new/", redirect.getTarget());
		assertEquals(500, redirect.getDelayMaxMillis());

		assertFalse(parser.parse("plain | uri~^/x | reject:403").getAction().hasDelay());
	}

	@Test
	public void aRangeIsPickedFromPerRequest() {
		GuardAction held = parser.parse("scanner | uri~\\.(php|asp|env)$ | delay:2s..8s => reject:404").getAction();

		assertEquals(2000, held.getDelayMinMillis());
		assertEquals(8000, held.getDelayMaxMillis());
		for (int i = 0; i < 200; i++)
		{
			long pick = held.pickDelayMillis();
			assertTrue("picked " + pick, 2000 <= pick && pick <= 8000);
		}
	}

	@Test
	public void aDelayIsWrittenBackAsItReads() {
		for (String action : new String[] { "delay:5s => reject:403", "delay:2s..8s => reject:404",
				"delay:500ms => redirect:302 /new/", "delay:1500ms..20s => reject:429", "delay:3s..3s => reject:403" })
		{
			GuardAction parsed = parser.parse("r | uri~^/x | " + action).getAction();
			GuardAction again = parser.parse("r | uri~^/x | " + parsed).getAction();
			assertEquals(parsed.toString(), again.toString());
			assertEquals(parsed.getDelayMinMillis(), again.getDelayMinMillis());
			assertEquals(parsed.getDelayMaxMillis(), again.getDelayMaxMillis());
		}
		assertEquals("delay:2s..8s => reject:404", parser.parse("r | uri~^/x | delay:2s..8s => reject:404").getAction().toString());
		assertEquals("delay:3s => reject:403", parser.parse("r | uri~^/x | DELAY:3s..3s=>reject:403").getAction().toString());
	}

	@Test
	public void aDelayCarriesTheFlags() {
		GuardRule trap = parser.parse("honeypot | uri~^/no-crawl/ | delay:3s => reject:404 | trap");
		assertTrue(trap.isTrap());
		assertTrue(trap.getAction().hasDelay());

		GuardRule dryRun = parser.parse("try | uri~^/x | delay:1s => reject:403 | dry-run");
		assertTrue(dryRun.isDryRun());
	}

	@Test
	public void aDelayIsAtMostTwentySeconds() {
		assertTrue(parser.parse("r | uri~^/x | delay:20s => reject:403").getAction().hasDelay());
		assertTrue(parser.parse("r | uri~^/x | delay:1s..20000ms => reject:403").getAction().hasDelay());

		assertRejectedSaying("r | uri~^/x | delay:21s => reject:403", "at most 20s");
		assertRejectedSaying("r | uri~^/x | delay:1s..20001ms => reject:403", "504");
	}

	@Test
	public void aMalformedDelayIsRefused() {
		assertRejected("r | uri~^/x | delay:0s => reject:403");          // holds nothing
		assertRejected("r | uri~^/x | delay:0ms..1s => reject:403");
		assertRejected("r | uri~^/x | delay:8s..2s => reject:403");      // low > high
		assertRejected("r | uri~^/x | delay:5 => reject:403");           // no unit
		assertRejected("r | uri~^/x | delay:1.5s => reject:403");        // whole numbers
		assertRejected("r | uri~^/x | delay:5m => reject:403");          // minutes are past the cap anyway
		assertRejected("r | uri~^/x | delay: => reject:403");            // the duration is required
		assertRejected("r | uri~^/x | delay:5s =>");                     // the answer is required
		assertRejected("r | uri~^/x | delay:5s => delay:1s => reject:403");
		assertRejected("r | uri~^/x | delay:5s => frobnicate:403");
	}

	@Test
	public void aDelayWithNoAnswerIsTheSlowLane() {
		GuardRule slowed = parser.parse("slowed | client-ip:10.0.0.0/8 | delay:2s..4s");
		GuardAction action = slowed.getAction();

		assertEquals(GuardAction.Type.DELAY, action.getType());
		assertTrue(action.hasDelay());
		assertEquals(2000, action.getDelayMinMillis());
		assertEquals(4000, action.getDelayMaxMillis());
		assertEquals(GuardAction.DISPOSITION_DELAYED, action.getDisposition());
		assertEquals("delay:2s..4s", action.toString());

		assertEquals("delay:1s", parser.parse("ai-slow | client-type:bot | DELAY:1000ms").getAction().toString());
		assertTrue(parser.parse("try | uri~^/x | delay:1s | dry-run").isDryRun());
	}

	@Test
	public void theSlowLaneIsWrittenBackAsItReads() {
		for (String action : new String[] { "delay:5s", "delay:2s..8s", "delay:500ms", "delay:1500ms..20s" })
		{
			GuardAction parsed = parser.parse("r | uri~^/x | " + action).getAction();
			GuardAction again = parser.parse("r | uri~^/x | " + parsed).getAction();
			assertEquals(GuardAction.Type.DELAY, again.getType());
			assertEquals(parsed.toString(), again.toString());
			assertEquals(parsed.getDelayMinMillis(), again.getDelayMinMillis());
			assertEquals(parsed.getDelayMaxMillis(), again.getDelayMaxMillis());
		}
	}

	@Test
	public void theSlowLaneKeepsTheLimitsOfAHeldAnswer() {
		assertRejectedSaying("r | uri~^/x | delay:21s", "at most 20s");
		assertRejected("r | uri~^/x | delay:0s");
		assertRejected("r | uri~^/x | delay:8s..2s");
		assertRejected("r | uri~^/x | delay:");
		assertRejected("r | uri~^/x | delay:5");
	}

	@Test
	public void theSlowLaneIsNotATrap() {
		// a trap identifies the client by answering it; the slow lane answers nothing
		assertRejectedSaying("r | uri~^/no-crawl/ | delay:3s | trap", "not a delay that serves it");
	}

	@Test
	public void anAllowIsNeverHeld() {
		assertRejectedSaying("r | uri~^/x | delay:5s => allow", "an allow rule is not held");
	}

	@Test
	public void aChallengeIsNeverHeld() {
		// held for the bot, but every person the rule sends to the page would wait as long
		assertRejectedSaying("r | uri~^/search ; rate:3/10s | delay:2s => challenge pow", "a challenge is not held");
		assertRejectedSaying("r | uri~^/search | delay:2s => challenge pow else reject:429", "a challenge is not held");
		// nor is its else
		assertRejectedSaying("r | uri~^/search | challenge pow else delay:2s => reject:429", "is not held");
	}

	@Test
	public void aHeldRedirectIsStillHeldToTheOpenRedirectRule() {
		assertRejectedSaying("r | uri~^/x | delay:1s => redirect:302 https://evil.example.com/", "not allowed");
	}

	// ---- pace:<n>/<window> (2.15.0) -----------------------------------------------------------------

	@Test
	public void aPaceIsParsedWithItsDefaults() {
		GuardRule rule = parser.parse("bot-pace | client-type:bot | pace:2/1s");
		GuardAction action = rule.getAction();

		assertEquals(GuardAction.Type.PACE, action.getType());
		assertEquals(GuardAction.DISPOSITION_PACED, action.getDisposition());
		assertEquals(2, action.getPace().getCount());
		assertEquals(1000, action.getPace().getWindowMillis());
		assertEquals(500_000L, action.getPace().getIntervalMicros());
		assertEquals(0, action.getPace().getBurst());
		assertEquals(10_000, action.getPace().getMaxWaitMillis());
		assertEquals("the bucket is the rule's name", "bot-pace", action.getPace().getBucket());
		assertEquals("429 Too Many Requests by default", GuardAction.PACE_DEFAULT_ELSE, action.getPaceElse());
		assertTrue(action.holdsRequests());
		assertFalse("a pace is not a delay", action.hasDelay());
		assertEquals("not bound by the parser - validation allocates nothing", null, action.getPaceSchedule());
		assertEquals("pace:2/1s", action.toString());
	}

	@Test
	public void aPaceTakesItsAttributesAndAnElse() {
		GuardAction action = parser.parse("search-pace | uri~^/search\\.htm | pace:1/3s burst=5 max-wait=2500ms bucket=crawl"
				+ " else reject:429 Crawl slower").getAction();

		assertEquals(5, action.getPace().getBurst());
		assertEquals(2500, action.getPace().getMaxWaitMillis());
		assertEquals("crawl", action.getPace().getBucket());
		assertEquals("five intervals of 3 s", 15 * 1_000_000L, action.getPace().getToleranceMicros());
		assertEquals(GuardAction.Type.REJECT, action.getPaceElse().getType());
		assertEquals(429, action.getPaceElse().getStatus());
		assertEquals("Crawl slower", action.getPaceElse().getBody());
		assertEquals("pace:1/3s burst=5 max-wait=2500ms bucket=crawl else reject:429", action.toString());

		GuardAction redirect = parser.parse("r | uri~^/x | PACE:10/1m else redirect:302 /slow-down.htm").getAction();
		assertEquals(GuardAction.Type.REDIRECT, redirect.getPaceElse().getType());
		assertEquals("/slow-down.htm", redirect.getPaceElse().getTarget());

		assertTrue(parser.parse("r | uri~^/x | pace:2/1s | dry-run").isDryRun());
	}

	@Test
	public void aPaceIsWrittenBackAsItReads() {
		for (String action : new String[] { "pace:2/1s", "pace:1/3s burst=10", "pace:5/1m max-wait=20s",
				"pace:1/1h bucket=b", "pace:3/10s burst=1 max-wait=500ms bucket=x else reject:403",
				"pace:1/1s else redirect:302 /wait.htm" })
		{
			GuardAction parsed = parser.parse("r | uri~^/x | " + action).getAction();
			assertEquals(action, parsed.toString());
			assertEquals(action, parser.parse("r | uri~^/x | " + parsed).getAction().toString());
		}
	}

	@Test
	public void aPaceTakesAKeyAndWritesItBack() {
		for (String action : new String[] { "pace:2/1s key=prefix", "pace:1/3s burst=10 bucket=b key=prefix:22,56",
				"pace:3/10s max-wait=500ms key=prefix else reject:403" })
		{
			GuardRuleParser fresh = new GuardRuleParser(java.util.Collections.<String>emptySet());
			GuardAction parsed = fresh.parse("r | uri~^/x | " + action).getAction();
			assertEquals(action, parsed.toString());
			assertEquals(action, new GuardRuleParser(java.util.Collections.<String>emptySet())
					.parse("r | uri~^/x | " + parsed).getAction().toString());
		}
		assertEquals("key=ip is the default and is not written back", "pace:2/1s",
				parser.parse("r | uri~^/x | pace:2/1s key=ip").getAction().toString());
		assertEquals(org.frontcache.guard.ratelimit.RateKey.ADDRESS,
				parser.parse("r | uri~^/x | pace:2/1s").getAction().getPace().getKey());
		assertRejectedSaying("q | uri~^/x | pace:2/1s key=asn", "unknown key");
		assertRejectedSaying("q | uri~^/x | pace:2/1s key=prefix key=ip", "repeated");
	}

	@Test
	public void aPaceRefusesWhatItCannotDo() {
		assertRejectedSaying("r | uri~^/x ; rate:10/1s | pace:2/1s", "both rate: and pace:");
		assertRejectedSaying("r | uri~^/x | pace:2/1s | trap", "not a pace");
		assertRejectedSaying("r | uri~^/x | pace:2/1s => reject:403", "own schedule");
		assertRejectedSaying("r | uri~^/x | delay:1s => pace:2/1s", "not a pace");
		assertRejectedSaying("r | uri~^/x | pace:2/1s else delay:1s => reject:403", "not held");
		assertRejectedSaying("r | uri~^/x | pace:2/1s else allow", "reject or redirect");
		assertRejectedSaying("r | uri~^/x | pace:2/1s else challenge pow", "reject or redirect");
		assertRejectedSaying("r | uri~^/x | pace:2/1s else pace:1/1s", "another pace");
		assertRejectedSaying("r | uri~^/x | challenge pow else pace:1/1s", "reject or redirect");
		assertRejectedSaying("r | uri~^/x | pace:2/1s else", "needs an action");
		assertRejectedSaying("r | uri~^/x | pace:2/1s max-wait=21s", "at most 20s");
		assertRejectedSaying("r | uri~^/x | pace:2/1s max-wait=0s", "more than 0");
		assertRejectedSaying("r | uri~^/x | pace:2/1s burst=-1", "burst");
		assertRejectedSaying("r | uri~^/x | pace:2/1s burst=100001", "burst");
		assertRejectedSaying("r | uri~^/x | pace:2000/1s", "at least 1 ms");
		assertRejectedSaying("r | uri~^/x | pace:2/1s burst=1 burst=2", "repeated");
		assertRejectedSaying("r | uri~^/x | pace:2/1s delay=5s", "unknown pace attribute");
		assertRejectedSaying("r | uri~^/x | pace:2/1s fast", "unknown pace attribute");
		assertRejected("r | uri~^/x | pace:");
		assertRejected("r | uri~^/x | pace:2");
		assertRejected("r | uri~^/x | pace:0/1s");
		assertRejected("r | uri~^/x | pace:2/1x");
		assertRejected("r | uri~^/x | pace:2/2h");
		assertRejected("r | uri~^/x | pace:2/1s bucket=");
		assertRejected("r | uri~^/x | pace:2/1s max-wait=5");
	}

	private void assertRejectedSaying(String line, String fragment) {
		try {
			parser.parse(line);
			fail("expected GuardConfigException for: " + line);
		} catch (GuardConfigException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains(fragment));
		}
	}

	private void assertRejected(String line) {
		try {
			parser.parse(line);
			fail("expected GuardConfigException for: " + line);
		} catch (GuardConfigException expected) {
			// as designed: one bad line is skipped, the file keeps working
		}
	}

}
