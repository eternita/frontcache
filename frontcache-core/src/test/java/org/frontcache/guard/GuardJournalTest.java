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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Collections;
import java.util.List;

import jakarta.servlet.http.HttpServletRequest;

import org.frontcache.core.ClientIpResolver;
import org.frontcache.core.FCHeaders;
import org.frontcache.core.RequestContext;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * The guard journal (2.17.0): what is recorded, in which ring, what an entry keeps and leaves out, how far a
 * ring reaches, and that a write never throws into the request.
 */
public class GuardJournalTest {

	private static final String HTML = "text/html,application/xhtml+xml,*/*;q=0.8";

	private final GuardRuleParser parser = new GuardRuleParser(Collections.<String>emptySet());

	@Before
	public void setUp() {
		ClientIpResolver.install(new ClientIpResolver("", "X-Forwarded-For"));
		GuardJournal.configure(4, 4);
	}

	@After
	public void tearDown() {
		GuardJournal.reset();
		ClientIpResolver.reload();
	}

	static RequestContext context(String id, String type, String method, String accept, String address) {
		HttpServletRequest request = mock(HttpServletRequest.class);
		when(request.getMethod()).thenReturn(method);
		when(request.getHeader("Accept")).thenReturn(accept);
		when(request.getHeader("User-Agent")).thenReturn("Mozilla/5.0 (test)");
		when(request.getRemoteAddr()).thenReturn(address);
		RequestContext context = new RequestContext();
		context.setRequest(request);
		context.setRequestType(type);
		context.setRequestId(id);
		context.setFrontCacheHost("www.example.com");
		context.setRequestURI("/en/checkout.htm");
		context.setRequestQueryString("?reset-token=s3cret");
		context.setClientType("guest");
		context.setGuardSummary("listed:rejected");
		return context;
	}

	private static RequestContext browser(String id, String address) {
		return context(id, FCHeaders.COMPONENT_TOPLEVEL, "GET", HTML, address);
	}

	private GuardRule listed() {
		return parser.parse("listed | uri~^/en/ | reject:403");
	}

	@Test
	public void anAnswerKeepsWhatTheLogLineSaysButTheQuery() {
		GuardRule rule = listed();
		GuardJournal.answer(browser("id-1", "203.0.113.7"), rule, rule.getAction(), 403, 0, true);

		List<GuardJournalEntry> found = GuardJournal.byRequestId("id-1", 10);
		assertEquals(1, found.size());
		GuardJournalEntry entry = found.get(0);
		assertEquals(GuardJournalEntry.ANSWER, entry.kind());
		assertEquals("203.0.113.7", entry.address());
		assertEquals("GET", entry.method());
		assertEquals("www.example.com", entry.host());
		assertEquals("/en/checkout.htm", entry.path());
		assertEquals("listed", entry.rule());
		assertEquals(GuardAction.DISPOSITION_REJECTED, entry.disposition());
		assertEquals(403, entry.status());
		assertEquals("listed:rejected", entry.guard());
		assertEquals("guest", entry.clientType());
		assertEquals("Mozilla/5.0 (test)", entry.userAgent());
		assertTrue(entry.page());
		assertNull(entry.provider());
		assertFalse("a query can carry a token: the journal never keeps it", entry.toString().contains("s3cret"));
	}

	@Test
	public void aBrowsersNavigationAndEverythingElseFillTwoRings() {
		GuardRule rule = listed();
		for (int i = 0; i < 10; i++) // a curl flood: no Accept naming text/html
			GuardJournal.answer(context("curl-" + i, FCHeaders.COMPONENT_TOPLEVEL, "GET", "*/*", "198.51.100.9"), rule,
					rule.getAction(), 403, 0, false);
		GuardJournal.answer(browser("person", "203.0.113.7"), rule, rule.getAction(), 403, 0, true);
		for (int i = 0; i < 10; i++)
			GuardJournal.answer(context("curl-more-" + i, FCHeaders.COMPONENT_TOPLEVEL, "GET", "*/*", "198.51.100.9"),
					rule, rule.getAction(), 403, 0, false);

		assertEquals("the flood never pushes the person's entry out", 1, GuardJournal.byRequestId("person", 10).size());
		assertEquals(4, GuardJournal.byAddress("198.51.100.9", 100).size());
	}

	@Test
	public void anIncludeAndAHeadAreNotNavigations() {
		assertFalse(GuardJournal.isNavigation(context("a", FCHeaders.COMPONENT_INCLUDE, "GET", HTML, "203.0.113.7")));
		assertFalse(GuardJournal.isNavigation(context("a", FCHeaders.COMPONENT_TOPLEVEL, "HEAD", HTML, "203.0.113.7")));
		assertFalse(GuardJournal.isNavigation(context("a", FCHeaders.COMPONENT_TOPLEVEL, "GET", null, "203.0.113.7")));
		assertTrue(GuardJournal.isNavigation(browser("a", "203.0.113.7")));
		RequestContext recycled = new RequestContext();
		recycled.setRequestType(FCHeaders.COMPONENT_TOPLEVEL);
		assertFalse(GuardJournal.isNavigation(recycled));
	}

	@Test
	public void aRequestIdFindsThePageItsIncludesAndItsChallengeResultNewestFirst() throws InterruptedException {
		GuardRule rule = listed();
		GuardRule challenge = parser.parse("gate | uri~^/en/ | challenge pow");
		GuardJournal.answer(browser("page-1", "203.0.113.7"), challenge, challenge.getAction(), 302, 0, false);
		Thread.sleep(2);
		GuardJournal.challengeResult(browser("page-1", "203.0.113.7"), "pow", "fail");
		Thread.sleep(2);
		GuardJournal.answer(context("page-1", FCHeaders.COMPONENT_INCLUDE, "GET", HTML, "203.0.113.7"), rule,
				rule.getAction(), 403, 0, false);
		GuardJournal.answer(browser("page-2", "203.0.113.7"), rule, rule.getAction(), 403, 0, false);

		List<GuardJournalEntry> found = GuardJournal.byRequestId("page-1", 10);
		assertEquals(3, found.size());
		assertEquals(FCHeaders.COMPONENT_INCLUDE, found.get(0).requestType());
		assertEquals(GuardJournalEntry.CHALLENGE_RESULT, found.get(1).kind());
		assertEquals("fail", found.get(1).outcome());
		assertEquals("pow", found.get(1).provider());
		assertNull(found.get(1).rule());
		assertEquals("pow", found.get(2).provider());
		assertEquals(GuardAction.DISPOSITION_CHALLENGED, found.get(2).disposition());
		assertEquals(4, GuardJournal.byAddress("203.0.113.7", 10).size());
		assertEquals(2, GuardJournal.byAddress("203.0.113.7", 2).size());
	}

	@Test
	public void aRingSaysHowFarBackItReaches() throws InterruptedException {
		GuardRule rule = listed();
		long before = System.currentTimeMillis();
		GuardJournal.answer(browser("first", "203.0.113.7"), rule, rule.getAction(), 403, 0, false);
		GuardJournal.Coverage navigations = GuardJournal.coverage().get(0);
		assertEquals(GuardJournal.RING_NAVIGATIONS, navigations.ring());
		assertEquals(1, navigations.written());
		assertFalse(navigations.wrapped());
		assertTrue(navigations.oldest() >= before);
		assertEquals("an empty ring reaches nowhere", 0, GuardJournal.coverage().get(1).oldest());

		Thread.sleep(5);
		long later = System.currentTimeMillis();
		for (int i = 0; i < 4; i++)
			GuardJournal.answer(browser("later-" + i, "203.0.113.7"), rule, rule.getAction(), 403, 0, false);
		navigations = GuardJournal.coverage().get(0);
		assertTrue(navigations.wrapped());
		assertTrue("the oldest kept is after the overwritten one", navigations.oldest() >= later);
		assertTrue(GuardJournal.byRequestId("first", 10).isEmpty());
	}

	@Test
	public void aRingOfZeroKeepsNothing() {
		GuardJournal.configure(0, 4);
		GuardRule rule = listed();
		GuardJournal.answer(browser("person", "203.0.113.7"), rule, rule.getAction(), 403, 0, false);
		assertTrue(GuardJournal.byRequestId("person", 10).isEmpty());
		assertEquals(0, GuardJournal.coverage().get(0).size());
	}

	@Test
	public void aLongPathAndUserAgentAreCut() {
		GuardRule rule = listed();
		RequestContext context = browser("long", "203.0.113.7");
		context.setRequestURI("/" + "a".repeat(1000));
		when(context.getRequest().getHeader("User-Agent")).thenReturn("b".repeat(1000));
		GuardJournal.answer(context, rule, rule.getAction(), 403, 0, false);
		GuardJournalEntry entry = GuardJournal.byRequestId("long", 1).get(0);
		assertEquals(GuardJournal.MAX_PATH, entry.path().length());
		assertEquals(GuardJournal.MAX_USER_AGENT, entry.userAgent().length());
	}

	@Test
	public void aWriteThatFailsIsCountedAndNeverThrown() {
		GuardRule rule = listed();
		GuardJournal.answer(browser("x", "203.0.113.7"), null, rule.getAction(), 403, 0, false);
		assertEquals(1, GuardJournal.failed());
		assertTrue(GuardJournal.byRequestId("x", 1).isEmpty());
	}

	@Test
	public void aHeldAnswerKeepsItsHold() {
		GuardRule rule = parser.parse("slow | uri~^/en/ | delay:2s => reject:403");
		GuardJournal.answer(browser("held", "203.0.113.7"), rule, rule.getAction(), 403, 2000, false);
		assertEquals(2000, GuardJournal.byRequestId("held", 1).get(0).heldMillis());
	}
}
