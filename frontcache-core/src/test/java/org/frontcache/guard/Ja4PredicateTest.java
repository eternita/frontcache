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

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import org.frontcache.FCConfig;
import org.frontcache.bots.BotRule;
import org.frontcache.bots.BotRuleParser;
import org.frontcache.core.RequestContext;
import org.frontcache.core.TlsFingerprint;
import org.frontcache.core.TlsFingerprint.Resolved;
import org.frontcache.core.TlsFingerprint.State;
import org.frontcache.plugin.host.ServletFakes;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The {@code ja4:} / {@code ja4~} predicates. The load-time refusals and, above all, <b>no fingerprint is no
 * answer</b>: a {@code ja4} predicate that answered false on a request without one would make every negated rule
 * ({@code !ja4~^[tq]13d...}, "not a browser's stack") match the whole site - every plain-HTTP request, every include,
 * every request on the day the terminator stops fingerprinting.
 */
public class Ja4PredicateTest {

	private static final String CHROME = "t13d1516h2_8daaf6152771_02713d6af862";
	private static final String PYTHON = "t13d1312h2_e8f1e7e78f70_b26ce05bbdd6";
	private static final String TLS12 = "t12d1209h2_d34a8e72043a_b39be8c56a14";

	/** The forms of §7: an exact stack, a one-part prefix, a cipher list, a regex, a list. */
	private static final String[] FORMS = { "ja4:" + CHROME, "ja4:t12*", "ja4:*_8daaf6152771_*",
			"ja4~^[tq]13d\\d{4}h[23]_", "ja4:" + PYTHON + "," + TLS12 };

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private final String originalHeader = FCConfig.getProperty(TlsFingerprint.HEADER_PROPERTY, "");

	@After
	public void tearDown() {
		FCConfig.setProperty(TlsFingerprint.HEADER_PROPERTY, originalHeader);
		TlsFingerprint.install(null);
	}

	private static RequestContext with(State state, String value) {
		RequestContext context = GuardRuleEngine.probeContext("https://www.example-site.com/search");
		context.setTlsFingerprint(new Resolved(state, value));
		return context;
	}

	private static RequestContext present(String ja4) {
		return with(State.PRESENT, ja4);
	}

	private static boolean test(String expression, RequestContext context) {
		return GuardPredicateFactory.parse(expression).test(context);
	}

	// ---- patterns ----------------------------------------------------------------------------

	@Test
	public void anExactPatternIsOneStack() {
		assertTrue(test("ja4:" + CHROME, present(CHROME)));
		assertFalse(test("ja4:" + CHROME, present(PYTHON)));
		assertTrue("upper case is lower-cased", test("ja4:" + CHROME.toUpperCase(), present(CHROME)));
	}

	@Test
	public void onePartIsShorthandForTheRestAny() {
		assertTrue(test("ja4:t12*", present(TLS12)));
		assertFalse(test("ja4:t12*", present(CHROME)));
		assertTrue(test("ja4:t13d1516h2", present(CHROME)));
		assertFalse(test("ja4:t13d1516h2", present(PYTHON)));
		assertTrue("= t12*_*_*", test("ja4:t12*_*_*", present(TLS12)));
	}

	@Test
	public void eachPartIsExactAnyOrAPrefix() {
		assertTrue(test("ja4:*_8daaf6152771_*", present(CHROME)));
		assertFalse(test("ja4:*_8daaf6152771_*", present(PYTHON)));
		assertTrue(test("ja4:t13d*_8daaf6*_*", present(CHROME)));
		assertFalse(test("ja4:t13d*_8daaf7*_*", present(CHROME)));
		assertTrue(test("ja4:*_*_02713d6af862", present(CHROME)));
	}

	@Test
	public void aListOfPatternsMatchesAny() {
		String list = "ja4:" + PYTHON + ", " + TLS12 + ",q13*";
		assertTrue(test(list, present(PYTHON)));
		assertTrue(test(list, present(TLS12)));
		assertTrue(test(list, present("q13d0312h3_55b375c5d22e_06cda9e17597")));
		assertFalse(test(list, present(CHROME)));
	}

	@Test
	public void theRegexFindsInTheNormalisedValue() {
		assertTrue(test("ja4~^[tq]13d\\d{4}h[23]_", present(CHROME)));
		assertFalse(test("ja4~^[tq]13d\\d{4}h[23]_", present(TLS12)));
		assertTrue("negated", test("!ja4~^[tq]13d\\d{4}h[23]_", present(TLS12)));
	}

	@Test
	public void whatIsNotAPatternIsRefused() {
		String[] refused = {
				"ja4:",                                                  // empty
				"ja4:1d8f1a3e1d8f1a3e1d8f1a3e1d8f1a3e",                 // a JA3
				"ja4:t13d1516h2_002f,0035,009c_0005,000a",              // JA4_r - its commas split into parts
				"ja4:t13d1516h2_002f_0035_009c",                        // more than three parts
				"ja4:t13d1516h2_8daaf6152771",                          // two parts
				"ja4:t13d1516h2__02713d6af862",                         // an empty part
				"ja4:t1*d1516h2",                                       // * inside a part
				"ja4:*",                                                // only wildcards: "has a fingerprint"
				"ja4:*_*_*",
				"ja4:t13d1516h2_8daaf615277_*",                         // 11 hex, not a prefix
				"ja4:x13*",                                             // not t / q / d
				"ja4:t13d1516h2x*",                                     // a prefix longer than the part
				"ja4:@../secret.txt",                                   // out of conf/
				"ja4~[unclosed" };
		for (String expression : refused)
			try {
				GuardPredicateFactory.parse(expression);
				fail("'" + expression + "' should be refused");
			} catch (GuardConfigException expected) {
				assertTrue(expression, null != expected.getMessage());
			}
	}

	@Test
	public void aJa3IsNamedAsOne() {
		try {
			GuardPredicateFactory.parse("ja4:1d8f1a3e1d8f1a3e1d8f1a3e1d8f1a3e");
			fail("a JA3 is not a JA4");
		} catch (GuardConfigException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("JA3"));
		}
	}

	@Test
	public void itIsAllowedInBotsConf() {
		GuardPredicateFactory.parse("!ja4~^[tq]13d", GuardPredicateFactory.Scope.BOTS);
		BotRule rule = BotRuleParser.parse("impostor-tls | !ja4~^[tq]13d\\d{4}h[23]_ | bot");
		assertEquals("impostor-tls", rule.getName());
		assertTrue(rule.matches(present(TLS12)));
	}

	// ---- no fingerprint is no answer ---------------------------------------------------------

	/** Every form, negated and not, through a guard rule and a bots.conf rule: no match without a present value. */
	@Test
	public void everyFormHasNoAnswerForEveryStateButPresent() {
		for (String form : FORMS)
			for (String expression : new String[] { form, "!" + form })
			{
				GuardRule guard = new GuardRuleParser(null).parse("r | " + expression + " | reject:403");
				BotRule bot = BotRuleParser.parse("r | " + expression + " | bot");
				for (State state : new State[] { State.UNCONFIGURED, State.ABSENT, State.UNTRUSTED, State.MALFORMED })
				{
					RequestContext context = with(state, null);
					assertFalse(expression + " / " + state, guard.matches(context));
					assertFalse(expression + " / " + state, bot.matches(context));
					try {
						GuardPredicateFactory.parse(expression).test(context);
						fail(expression + " / " + state + " answered");
					} catch (PredicateUndecided e) {
						assertFalse("no value is not an error", e.isError());
					}
				}
				RequestContext unresolved = GuardRuleEngine.probeContext("https://www.example-site.com/");
				assertFalse(expression + " on a context nobody resolved", guard.matches(unresolved));
			}
	}

	@Test
	public void withAValueTheNegatedFormsAnswer() {
		GuardRule notABrowser = new GuardRuleParser(null).parse("impostor | !ja4~^[tq]13d\\d{4}h[23]_ | reject:403");
		assertTrue(notABrowser.matches(present(TLS12)));
		assertFalse(notABrowser.matches(present(CHROME)));
	}

	/** A request with no fingerprint is most requests on such a node - never a rule error on the Guard card. */
	@Test
	public void noFingerprintIsNotARuleError() {
		GuardRule rule = new GuardRuleParser(null).parse("impostor | !ja4~^[tq]13d | reject:403");
		RequestContext context = new ServletFakes.Request().uri("/search").context();
		GuardTraffic traffic = GuardTraffic.existingInstance();
		long before = (null == traffic) ? 0 : traffic.getTotal(GuardTraffic.Count.RULE_ERROR);

		assertFalse(rule.matches(context));

		traffic = GuardTraffic.existingInstance();
		assertEquals(before, (null == traffic) ? 0 : traffic.getTotal(GuardTraffic.Count.RULE_ERROR));
	}

	// ---- allow rules -------------------------------------------------------------------------

	@Test
	public void anAllowRuleNeverExemptsOnAFingerprint() {
		for (String rule : new String[] { "browsers | ja4~^t13d | allow | on-error=allow", "browsers | ja4:" + CHROME + " | allow",
				"office | client-ip:10.0.0.0/8 ; ja4:t13* | allow | on-error=allow" })
			try {
				new GuardRuleParser(null).parse(rule);
				fail("'" + rule + "' exempts on a fingerprint anyone can claim");
			} catch (GuardConfigException e) {
				assertTrue(e.getMessage(), e.getMessage().contains("anyone's to claim"));
			}
	}

	@Test
	public void aNegatedOneNeedsOnErrorAllow() {
		try {
			new GuardRuleParser(null).parse("not-a-tool | !ja4:@lists/ja4-tools.txt | allow");
			fail("the exemption stops applying to a request with no fingerprint - the rule must say so");
		} catch (GuardConfigException e) {
			assertTrue(e.getMessage(), e.getMessage().contains(GuardRuleParser.ON_ERROR_ALLOW));
		}

		GuardRule rule = new GuardRuleParser(null).parse("not-a-tool | !ja4:" + PYTHON + " | allow | on-error=allow");
		assertTrue(rule.isOnErrorAllow());
		assertTrue(rule.matches(present(CHROME)));
		assertFalse(rule.matches(present(PYTHON)));
		assertFalse("no fingerprint: the exemption does not apply", rule.matches(with(State.ABSENT, null)));
	}

	@Test
	public void onErrorAllowStillMeansNothingOnAReject() {
		try {
			new GuardRuleParser(null).parse("impostor | !ja4~^t13d | reject:403 | on-error=allow");
			fail("refused");
		} catch (GuardConfigException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("only for an allow rule"));
		}
	}

	// ---- header: on the configured name ------------------------------------------------------

	@Test
	public void headerOnTheFingerprintHeaderIsRefused() {
		FCConfig.setProperty(TlsFingerprint.HEADER_PROPERTY, "X-JA4");
		TlsFingerprint.reload();

		for (String expression : new String[] { "header:X-JA4", "header:x-ja4~^t13", "!header:X-Ja4" })
			try {
				GuardPredicateFactory.parse(expression);
				fail("'" + expression + "' reads the raw header - a client's, from an untrusted peer");
			} catch (GuardConfigException e) {
				assertTrue(e.getMessage(), e.getMessage().contains("ja4:"));
			}
		GuardPredicateFactory.parse("header:X-Other~x");

		FCConfig.setProperty(TlsFingerprint.HEADER_PROPERTY, "CloudFront-Viewer-JA4-Fingerprint");
		TlsFingerprint.reload();
		GuardPredicateFactory.parse("header:X-JA4~^t13");
		try {
			GuardPredicateFactory.parse("header:cloudfront-viewer-ja4-fingerprint");
			fail("refused");
		} catch (GuardConfigException expected) {
		}

		FCConfig.setProperty(TlsFingerprint.HEADER_PROPERTY, "");
		TlsFingerprint.reload();
		GuardPredicateFactory.parse("header:CloudFront-Viewer-JA4-Fingerprint");
	}

	@Test
	public void theConsolesSaveRefusesItToo() {
		FCConfig.setProperty(TlsFingerprint.HEADER_PROPERTY, "X-JA4");
		TlsFingerprint.reload();

		List<String> errors = new GuardRuleEngine(4096).validate("spoofable | header:X-JA4~^t12 | reject:403\n"
				+ "impostor | !ja4~^[tq]13d\\d{4}h[23]_ ; uri~^/search | reject:403 | dry-run\n");

		assertEquals(errors.toString(), 1, errors.size());
		assertTrue(errors.get(0), errors.get(0).startsWith("line 1:"));
	}

	// ---- @file -------------------------------------------------------------------------------

	@Test
	public void aFileUnderConfIsReadAtLoad() throws Exception {
		File home = folder.newFolder("home");
		File conf = new File(home, "conf");
		conf.mkdirs();
		Files.writeString(new File(conf, "ja4-tools.txt").toPath(),
				"# python-requests\n" + PYTHON + "\n\nt12*\nnot-a-pattern\n", StandardCharsets.UTF_8);
		String previous = System.getProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY);
		System.setProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY, home.getAbsolutePath());
		try {
			GuardPredicate predicate = GuardPredicateFactory.parse("ja4:@ja4-tools.txt");
			assertTrue(predicate.test(present(PYTHON)));
			assertTrue(predicate.test(present(TLS12)));
			assertFalse(predicate.test(present(CHROME)));

			Files.writeString(new File(conf, "empty.txt").toPath(), "# nothing\n", StandardCharsets.UTF_8);
			try {
				GuardPredicateFactory.parse("ja4:@empty.txt");
				fail("a ja4 rule with an empty list matches nothing, silently");
			} catch (GuardConfigException expected) {
			}
		} finally {
			if (null == previous)
				System.clearProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY);
			else
				System.setProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY, previous);
		}
	}
}
