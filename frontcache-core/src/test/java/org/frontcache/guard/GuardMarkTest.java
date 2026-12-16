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
import java.util.Collections;
import java.util.List;

import jakarta.servlet.http.HttpServletRequest;

import org.frontcache.FCConfig;
import org.frontcache.core.FCHeaders;
import org.frontcache.core.RequestContext;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** {@code mark}: a rule that tells observing plugins it matched, and does nothing else. */
public class GuardMarkTest {

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private String previousHome;

	private static final String RULES = String.join("\n",
			"exempt  | uri~^/fc-ping | allow",
			"seen    | uri~^/fc-x/challenge/static/seen\\.css$ | mark",
			"page    | uri~^/en/ | mark",
			"trial   | uri~^/en/ | mark | dry-run",
			"listed  | uri~^/en/listed | reject:403",
			"");

	@Before
	public void setUp() {
		FCConfig.getProperty("front-cache.id"); // see ChallengeRuleTest: FCConfig reads its properties once
		previousHome = System.getProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY);
		FCConfig.setProperty("front-cache.guard-rules.enabled", "true");
	}

	@After
	public void tearDown() {
		if (null == previousHome)
			System.clearProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY);
		else
			System.setProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY, previousHome);
	}

	private GuardRuleEngine engine() throws IOException {
		File home = folder.newFolder();
		new File(home, "conf").mkdirs();
		Files.writeString(new File(home, "conf/guard-rules.conf").toPath(), RULES, StandardCharsets.UTF_8);
		System.setProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY, home.getAbsolutePath());
		return new GuardRuleEngine(4096);
	}

	private static RequestContext request(String uri) {
		RequestContext context = new RequestContext();
		context.setFrontCacheProtocol("https");
		context.setFrontCacheHost("www.example-site.com");
		context.setRequestURI(uri);
		context.setRequestQueryString("");
		context.setRequestType(FCHeaders.COMPONENT_TOPLEVEL);
		context.setRequest((HttpServletRequest) Proxy.newProxyInstance(GuardMarkTest.class.getClassLoader(),
				new Class[] { HttpServletRequest.class }, (proxy, method, args) -> {
					switch (method.getName())
					{
					case "getRemoteAddr":
						return "203.0.113.7";
					case "getHeaders":
						return Collections.enumeration(List.<String>of());
					case "getMethod":
						return "GET";
					default:
						return null;
					}
				}));
		return context;
	}

	private static GuardRule rule(GuardRuleEngine engine, String name) {
		for (GuardRule rule : engine.getRules())
			if (name.equals(rule.getName()))
				return rule;
		throw new AssertionError("no rule " + name);
	}

	private static List<String> names(List<GuardRule> rules) {
		return rules.stream().map(GuardRule::getName).toList();
	}

	@Test
	public void aMarkIsToldAndCheckingGoesOnPastIt() throws IOException {
		GuardRuleEngine engine = engine();
		GuardRule page = rule(engine, "page");
		long hits = page.getHits();

		RequestContext context = request("/en/listed");
		GuardOutcome outcome = engine.evaluate(context);

		assertTrue("the reject below the mark still answers", outcome.isTerminal());
		assertEquals("listed", outcome.getRule().getName());
		assertEquals(List.of("page"), names(GuardMarks.of(context)));
		assertEquals(hits + 1, page.getHits());
		assertEquals("page:marked,trial:dry-run,listed:rejected",
				GuardMarks.withMarks(context, outcome.logSummary()));
	}

	@Test
	public void aMarkIsNotADryRunMatchSoItWritesNoFailedRequestsLine() throws IOException {
		GuardRuleEngine engine = engine();
		RequestContext context = request("/fc-x/challenge/static/seen.css");
		GuardOutcome outcome = engine.evaluate(context);

		assertFalse(outcome.isTerminal());
		assertTrue("the engine writes a failed-requests line per dry-run match, and only for those",
				outcome.getDryRunMatches().isEmpty());
		assertEquals(List.of("seen"), names(GuardMarks.of(context)));
		assertEquals("seen:marked", GuardMarks.withMarks(context, outcome.logSummary()));
	}

	@Test
	public void aDryRunMarkIsADryRunAndNotAMark() throws IOException {
		GuardRuleEngine engine = engine();
		RequestContext context = request("/en/page.htm");
		GuardOutcome outcome = engine.evaluate(context);

		assertEquals(List.of("trial"), names(outcome.getDryRunMatches()));
		assertEquals(List.of("page"), names(GuardMarks.of(context)));
	}

	@Test
	public void anIncludeAProbeAndAnExemptRequestAreMarkedByNobody() throws IOException {
		GuardRuleEngine engine = engine();
		GuardRule page = rule(engine, "page");
		long hits = page.getHits();

		RequestContext include = request("/en/page.htm");
		include.setRequestType(FCHeaders.COMPONENT_INCLUDE);
		engine.evaluate(include);
		assertTrue(GuardMarks.of(include).isEmpty());

		RequestContext probe = request("/en/page.htm");
		probe.setGuardProbe();
		engine.evaluate(probe);
		assertTrue(GuardMarks.of(probe).isEmpty());

		RequestContext ping = request("/fc-ping.jsp");
		assertEquals("exempt", engine.evaluate(ping).getAllowRule().getName());
		assertTrue(GuardMarks.of(ping).isEmpty());

		assertEquals(hits, page.getHits());
	}

	@Test
	public void aRequestNoMarkMatchedAllocatesNothingAndKeepsItsColumn() throws IOException {
		GuardRuleEngine engine = engine();
		RequestContext context = request("/other");
		GuardOutcome outcome = engine.evaluate(context);
		assertNull(context.get(RequestContext.GUARD_MARKS));
		assertNull(GuardMarks.withMarks(context, outcome.logSummary()));
	}

	@Test
	public void aContextEvaluatedTwiceIsMarkedOnceAndACopyCarriesNone() throws IOException {
		GuardRuleEngine engine = engine();
		RequestContext context = request("/en/page.htm");
		engine.evaluate(context);
		engine.evaluate(context);
		assertEquals(List.of("page"), names(GuardMarks.of(context)));
		assertTrue(GuardMarks.of(context.copy()).isEmpty());
		assertTrue(GuardMarks.of(context.forInclude(FCHeaders.COMPONENT_INCLUDE)).isEmpty());
	}
}
