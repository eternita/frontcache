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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.frontcache.core.FCHeaders;
import org.frontcache.core.RequestContext;
import org.frontcache.guard.GuardTraffic.Count;
import org.junit.Before;
import org.junit.Test;

/**
 * The Guard card's counters ({@link GuardTraffic}) as the engine records them ({@link GuardStep#settle}): each counted
 * request is exactly one outcome, so the outcomes add up to arrivals - for every action, held and not, and for a pace
 * within its rate, past {@code max-wait} and past a full bound. What is let through is {@code passed} (on to
 * {@code Input-Request}) or {@code plugin} (a {@code /fc-x/} path); {@code slowed} is every request held, whatever its
 * answer, and adds to nothing. A real {@link GuardHold}, with a hand timer and a mocked container async.
 */
public class GuardTrafficTest {

	private static final GuardRuleParser PARSER = new GuardRuleParser(Collections.singleton("www.example-site.com"));

	private static final GuardRule REJECT = PARSER.parse("listed | uri~^/listed/ | reject:403");
	private static final GuardRule REDIRECT = PARSER.parse("moved | uri~^/old/ | redirect:301 https://www.example-site.com/new/");
	private static final GuardRule CHALLENGE = PARSER.parse("gate | uri~^/gate/ | challenge pow else reject:429");
	private static final GuardRule HELD_REJECT = PARSER.parse("tarpit | uri~^/tarpit/ | delay:2s => reject:403");
	private static final GuardRule SLOW = PARSER.parse("slow | uri~^/slow/ | delay:1s");
	private static final GuardRule PACE = PARSER.parse("pace | uri~^/pace/ | pace:1/10s max-wait=15s else reject:429 Crawl slower");
	private static final GuardRule PACE_TO_REDIRECT = PARSER.parse(
			"pace-away | uri~^/away/ | pace:1/10s max-wait=15s else redirect:302 https://www.example-site.com/busy/");
	private static final GuardRule ALLOW = PARSER.parse("office | uri~^/office/ | allow");
	private static final GuardRule DRY = PARSER.parse("would-refuse | uri~^/ | reject:429 | dry-run");

	/** A timer the test fires by hand. */
	private static final class HandTimer implements GuardHold.Timer {
		final List<Runnable> scheduled = new ArrayList<Runnable>();

		@Override
		public Runnable schedule(Runnable task, long delayMillis) {
			scheduled.add(task);
			return () -> { };
		}

		@Override
		public void shutdown() { }

		void fireAll() {
			List<Runnable> due = new ArrayList<Runnable>(scheduled);
			scheduled.clear();
			for (Runnable task : due)
				task.run();
		}
	}

	private final HandTimer timer = new HandTimer();
	private final List<GuardOutcome> answered = new ArrayList<GuardOutcome>();

	/** What the engine's paceRefusal does: the pace's else, or null when no pace held the request. */
	private static final UnaryOperator<GuardOutcome> PACE_ELSE = passed -> (null == passed.getPaceRule()) ? null
			: GuardOutcome.terminal(passed.getPaceRule(), passed.getPaceRule().getAction().getPaceElse(), null,
					passed.getDryRunMatches());

	@Before
	public void freshCounters() {
		GuardTraffic.reset();
	}

	// ---- one request, one outcome ------------------------------------------------------------------------------------

	@Test
	public void everyTerminalActionIsItsOwnOutcome() {
		GuardHold hold = hold(10, 10);

		assertFalse(settle(request("/listed/x"), GuardOutcome.terminal(REJECT, null, none()), hold));
		assertFalse(settle(request("/old/x"), GuardOutcome.terminal(REDIRECT, "https://www.example-site.com/new/", none()), hold));
		assertFalse(settle(request("/gate/x"), GuardOutcome.challenge(CHALLENGE, "/fc-x/challenge/?p=pow", "challenge", none()), hold));
		// a challenge that fell back to its else is what the visitor got: a rejection
		assertFalse(settle(request("/gate/y"), GuardOutcome.terminal(CHALLENGE, CHALLENGE.getAction().getOtherwise(), null, none()), hold));

		assertCounts(0, 0, 2, 1, 1, 0);
		assertEquals("every terminal outcome is answered at once", 4, answered.size());
	}

	@Test
	public void passedIsNoMatchAnAllowAndAPaceWithinItsRate() {
		GuardHold hold = hold(10, 10);

		assertTrue(settle(request("/a"), GuardOutcome.CONTINUE, hold));
		assertTrue(settle(request("/office/a"), GuardOutcome.allowed(ALLOW, none()), hold));
		// a pace within its rate holds nothing and names nothing - the engine hands over CONTINUE
		assertTrue(settle(request("/pace/a"), GuardOutcome.CONTINUE, hold));

		assertCounts(3, 0, 0, 0, 0, 0);
		assertTrue(answered.isEmpty());
	}

	@Test
	public void aHeldAnswerIsCountedWhenItIsDecidedAndItsHoldIsTheLatency() {
		GuardHold hold = hold(10, 10);
		RequestContext context = request("/tarpit/x");

		assertFalse(settle(context, GuardOutcome.terminal(HELD_REJECT, null, none()).holding(2000), hold));

		assertCounts(0, 0, 1, 0, 0, 1);
		assertTrue("nothing is written while held", answered.isEmpty());
		assertEquals("nothing held has ended yet", 0, traffic().heldSnapshot().getCount());

		timer.fireAll();

		assertEquals(1, answered.size());
		assertCounts(0, 0, 1, 0, 0, 1); // the release is not a second arrival, nor a second hold
		assertEquals(1, traffic().heldSnapshot().getCount());
	}

	@Test
	public void aHeldAnswerPastABoundIsTheSameOutcomeAnsweredAtOnce() {
		GuardHold hold = hold(1, 10);
		settle(request("/tarpit/a"), GuardOutcome.terminal(HELD_REJECT, null, none()).holding(2000), hold);

		assertFalse(settle(request("/tarpit/b"), GuardOutcome.terminal(HELD_REJECT, null, none()).holding(2000), hold));

		assertCounts(0, 0, 2, 0, 0, 1);
		assertEquals("the second was answered at once - not held, so not slowed", 1, answered.size());
	}

	@Test
	public void theSlowLaneIsPassedAndSlowedWhenParkedAndPassedAloneWhenTheNodeCannotHoldIt() {
		GuardHold hold = hold(1, 10);
		GuardOutcome slowLane = GuardOutcome.CONTINUE.passing(list(SLOW), list(SLOW), SLOW, 1000);

		RequestContext parked = request("/slow/a");
		assertFalse("parked: served on its release, not now", settle(parked, slowLane, hold));
		// FULL: the slow lane is a brake, not worth refusing a person over - served now
		assertTrue(settle(request("/slow/b"), slowLane, hold));
		// a container that cannot hold: served now
		assertTrue(settle(request("/slow/c", false), slowLane, hold));

		assertCounts(3, 0, 0, 0, 0, 1);
		assertTrue(answered.isEmpty());

		timer.fireAll();
		assertEquals(1, traffic().heldSnapshot().getCount());
		assertTrue(0 <= parked.getGuardHeldMillis());
		assertCounts(3, 0, 0, 0, 0, 1);
	}

	@Test
	public void aPaceTurnIsPassedAndSlowedAndItsElseIsTheOutcomePastMaxWaitOrPastAFullBound() {
		GuardHold hold = hold(1, 10);
		GuardOutcome turn = GuardOutcome.CONTINUE.passing(list(PACE), list(PACE), PACE, 2000, PACE, 2000, null);

		// its turn: held, then served
		assertFalse(settle(request("/pace/a"), turn, hold));
		// past a full bound: the pace's else, at once
		assertFalse(settle(request("/pace/b"), turn, hold));
		// past max-wait: the engine's outcome is already the else, terminal
		assertFalse(settle(request("/pace/c"), GuardOutcome.terminal(PACE, PACE.getAction().getPaceElse(), null, none()), hold));
		// a pace whose else redirects is a redirect
		GuardOutcome away = GuardOutcome.CONTINUE.passing(list(PACE_TO_REDIRECT), list(PACE_TO_REDIRECT), PACE_TO_REDIRECT,
				2000, PACE_TO_REDIRECT, 2000, null);
		assertFalse(settle(request("/away/a"), away, hold));

		assertCounts(1, 0, 2, 0, 1, 1);
		assertEquals(3, answered.size());
	}

	@Test
	public void aPluginPathLetThroughIsPluginNotPassed() {
		GuardHold hold = hold(10, 10);

		// the challenge page, its scripts, the presence beacon: the engine hands them to the plugin, never to
		// Input-Request - fc-us's challenge traffic made "passed" read twice Input-Request before they were apart
		assertTrue(settle(request("/fc-x/challenge/"), GuardOutcome.CONTINUE, hold));
		assertTrue(settle(request("/fc-x/challenge/static/presence.js"), GuardOutcome.CONTINUE, hold));
		assertTrue(settle(request("/fc-x"), GuardOutcome.CONTINUE, hold));
		// a rule refusing a plugin's path is a refusal like any other
		assertFalse(settle(request("/fc-x/challenge/static/fc-challenge.css"), GuardOutcome.terminal(REJECT, null, none()), hold));
		// not the reserved prefix
		assertTrue(settle(request("/fc-xyz/a"), GuardOutcome.CONTINUE, hold));
		// a plugin's path held by the slow lane is still the plugin's when it is released
		GuardRule slowAll = PARSER.parse("slow-all | uri~^/ | delay:1s");
		assertFalse(settle(request("/fc-x/challenge/verify"),
				GuardOutcome.CONTINUE.passing(list(slowAll), list(slowAll), slowAll, 1000), hold));

		assertCounts(1, 4, 1, 0, 0, 1);
		assertSame(Count.PLUGIN, GuardTraffic.passedOutcome(request("/fc-x/challenge/")));
		assertSame(Count.PASSED, GuardTraffic.passedOutcome(request("/a")));
	}

	@Test
	public void slowedIsEveryRequestHeldWhateverItsAnswerAndAddsToNothing() {
		GuardHold hold = hold(10, 10);
		GuardRule heldRedirect = PARSER.parse("held-away | uri~^/away/ | delay:1s => redirect:302 https://www.example-site.com/busy/");

		settle(request("/tarpit/a"), GuardOutcome.terminal(HELD_REJECT, null, none()).holding(2000), hold);
		settle(request("/away/a"), GuardOutcome.terminal(heldRedirect, "https://www.example-site.com/busy/", none()).holding(1000), hold);
		settle(request("/slow/a"), GuardOutcome.CONTINUE.passing(list(SLOW), list(SLOW), SLOW, 1000), hold);
		settle(request("/listed/a"), GuardOutcome.terminal(REJECT, null, none()), hold);

		assertCounts(1, 0, 2, 0, 1, 3);
		assertEquals("slowed is not an arrival", 4, traffic().getRollingArrivals());
		assertEquals(3, traffic().getTotal(Count.SLOWED));
	}

	// ---- not outcomes ------------------------------------------------------------------------------------------------

	@Test
	public void aDryRunMatchIsCountedOnceAndAddsToNothing() {
		GuardHold hold = hold(10, 10);

		assertTrue(settle(request("/a"), GuardOutcome.cont(list(DRY, DRY)), hold));
		assertFalse(settle(request("/listed/a"), GuardOutcome.terminal(REJECT, null, list(DRY)), hold));

		assertCounts(1, 0, 1, 0, 0, 0);
		assertEquals(2, traffic().getRolling(Count.DRY_RUN));
		assertEquals(2, traffic().getRollingArrivals());
	}

	@Test
	public void aRuleErrorIsCountedButAProbeNever() {
		GuardRule undecided = new GuardRule("plugin-rule", list(new GuardPredicate() {
			@Override
			public boolean test(RequestContext context) {
				throw PredicateUndecided.INSTANCE;
			}

			@Override
			public String describe() {
				return "ext:x";
			}
		}), REJECT.getAction(), false, false);

		assertFalse(undecided.matches(request("/a")));
		assertFalse(undecided.matches(GuardRuleEngine.probeContext("https://www.example-site.com/a")));

		assertEquals(1, traffic().getRolling(Count.RULE_ERROR));
		assertEquals(1, traffic().getTotal(Count.RULE_ERROR));
		assertEquals("a rule error is not an arrival", 0, traffic().getRollingArrivals());
	}

	// ---- what is counted at all --------------------------------------------------------------------------------------

	@Test
	public void includesWarmRequestsAndProbesAreNotCounted() {
		GuardHold hold = hold(10, 10);

		RequestContext include = request("/listed/i");
		include.setRequestType(FCHeaders.COMPONENT_INCLUDE);
		RequestContext async = request("/listed/j");
		async.setRequestType(FCHeaders.COMPONENT_ASYNC_INCLUDE);

		settle(include, GuardOutcome.terminal(REJECT, null, list(DRY)), hold);
		settle(async, GuardOutcome.CONTINUE, hold);
		settle(GuardRuleEngine.probeContext("https://www.example-site.com/listed/p"), GuardOutcome.terminal(REJECT, null, none()), hold);

		assertNull("nothing counted, nothing built", GuardTraffic.existingInstance());
		assertEquals("they are still answered", 2, answered.size());

		// an unset type counts, as FC_Total counts it as Input-Request
		RequestContext unset = request("/a");
		unset.setRequestType(null);
		settle(unset, GuardOutcome.CONTINUE, hold);
		assertCounts(1, 0, 0, 0, 0, 0);
	}

	@Test
	public void refusedIsRejectedChallengedAndRedirected() {
		GuardHold hold = hold(10, 10);
		settle(request("/slow/a"), GuardOutcome.CONTINUE.passing(list(SLOW), list(SLOW), SLOW, 1000), hold);
		settle(request("/listed/a"), GuardOutcome.terminal(REJECT, null, none()), hold);
		settle(request("/old/a"), GuardOutcome.terminal(REDIRECT, "https://www.example-site.com/new/", none()), hold);
		settle(request("/gate/a"), GuardOutcome.challenge(CHALLENGE, "/fc-x/challenge/?p=pow", "challenge", none()), hold);
		settle(request("/a"), GuardOutcome.CONTINUE, hold);

		assertEquals(3, traffic().getRollingRefused());
		assertEquals(5, traffic().getRollingArrivals());
	}

	@Test
	public void theWindowRotatesOutAndTheTotalsDoNot() {
		settle(request("/listed/a"), GuardOutcome.terminal(REJECT, null, none()), hold(10, 10));
		GuardTraffic traffic = traffic();

		for (int i = 0; i < traffic.getRollingStatsMs() / 1000; i++)
			traffic.rotate();

		assertEquals(0, traffic.getRolling(Count.REJECTED));
		assertEquals(1, traffic.getTotal(Count.REJECTED));
	}

	@Test
	public void theOutcomeOfEveryActionType() {
		assertSame(Count.REJECTED, GuardTraffic.outcomeOf(REJECT.getAction()));
		assertSame(Count.REDIRECTED, GuardTraffic.outcomeOf(REDIRECT.getAction()));
		assertSame(Count.CHALLENGED, GuardTraffic.outcomeOf(CHALLENGE.getAction()));
		for (GuardRule notTerminal : list(ALLOW, SLOW, PACE))
			assertSame(Count.PASSED, GuardTraffic.outcomeOf(notTerminal.getAction()));

		for (Count notAnOutcome : list(Count.DRY_RUN, Count.SLOWED, Count.RULE_ERROR))
			try {
				GuardTraffic.record(request("/a"), notAnOutcome);
				throw new AssertionError(notAnOutcome + " is not an outcome");
			} catch (IllegalArgumentException expected) { }
	}

	// ---- helpers ------------------------------------------------------------------------------------------------------

	private boolean settle(RequestContext context, GuardOutcome outcome, GuardHold hold) {
		return GuardStep.settle(context, outcome, () -> hold, PACE_ELSE, (o, heldMillis) -> answered.add(o));
	}

	/** the five outcomes - which add up to arrivals - and slowed, which is not one */
	private static void assertCounts(long passed, long plugin, long rejected, long challenged, long redirected, long slowed) {
		GuardTraffic traffic = traffic();
		assertEquals("passed", passed, traffic.getRolling(Count.PASSED));
		assertEquals("plugin", plugin, traffic.getRolling(Count.PLUGIN));
		assertEquals("rejected", rejected, traffic.getRolling(Count.REJECTED));
		assertEquals("challenged", challenged, traffic.getRolling(Count.CHALLENGED));
		assertEquals("redirected", redirected, traffic.getRolling(Count.REDIRECTED));
		assertEquals("slowed", slowed, traffic.getRolling(Count.SLOWED));
		assertEquals("the outcomes add up to arrivals", passed + plugin + rejected + challenged + redirected,
				traffic.getRollingArrivals());
		for (Count count : Count.values())
			if (count.isOutcome())
				assertEquals("lifetime " + count.label(), traffic.getRolling(count), traffic.getTotal(count));
	}

	private static GuardTraffic traffic() {
		GuardTraffic traffic = GuardTraffic.existingInstance();
		assertNotNull("nothing was counted", traffic);
		return traffic;
	}

	private GuardHold hold(int maxHeld, int maxPerClient) {
		return new GuardHold(true, maxHeld, maxPerClient, timer);
	}

	private static List<GuardRule> none() {
		return Collections.<GuardRule>emptyList();
	}

	@SafeVarargs
	private static <T> List<T> list(T... items) {
		List<T> list = new ArrayList<T>();
		Collections.addAll(list, items);
		return list;
	}

	private static RequestContext request(String uri) {
		return request(uri, true);
	}

	/** A top-level request whose container can hold it (or not), answering async on the calling thread. */
	private static RequestContext request(String uri, boolean asyncSupported) {
		HttpServletRequest request = mock(HttpServletRequest.class);
		HttpServletResponse response = mock(HttpServletResponse.class);
		AsyncContext async = mock(AsyncContext.class);
		Map<String, Object> attributes = new HashMap<String, Object>();
		when(request.getRemoteAddr()).thenReturn("203.0.113.7");
		when(request.isAsyncSupported()).thenReturn(asyncSupported);
		when(request.startAsync()).thenReturn(async);
		doAnswer(inv -> null).when(async).addListener(any(AsyncListener.class));
		doAnswer(inv -> { ((Runnable) inv.getArgument(0)).run(); return null; }).when(async).start(any(Runnable.class));
		when(async.getRequest()).thenReturn(request);
		when(async.getResponse()).thenReturn(response);
		doAnswer(inv -> attributes.put(inv.getArgument(0), inv.getArgument(1))).when(request).setAttribute(any(String.class), any());
		doAnswer(inv -> attributes.get(inv.getArgument(0))).when(request).getAttribute(any(String.class));

		RequestContext context = new RequestContext();
		context.setRequest(request);
		context.setResponse(response);
		context.setRequestType(FCHeaders.COMPONENT_TOPLEVEL);
		context.setRequestURI(uri);
		return context;
	}
}
