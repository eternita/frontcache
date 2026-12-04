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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongConsumer;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.http.HttpServletRequest;

import org.frontcache.core.FCHeaders;
import org.frontcache.core.RequestContext;
import org.junit.Test;

/**
 * The parking lot of {@code delay:<d> => <answer>}: what is held, what is answered at once, and that every way a held
 * request ends gives its slots back exactly once. The timer is a hand; the container's async is a mock that runs
 * {@code start} on the calling thread.
 */
public class GuardHoldTest {

	/** A timer the test fires by hand. */
	private static final class HandTimer implements GuardHold.Timer {
		final List<Runnable> scheduled = new ArrayList<Runnable>();
		final List<Long> delays = new ArrayList<Long>();
		int cancelled;
		boolean shutdown;

		@Override
		public Runnable schedule(Runnable task, long delayMillis) {
			scheduled.add(task);
			delays.add(delayMillis);
			return () -> cancelled++;
		}

		@Override
		public void shutdown() {
			shutdown = true;
		}

		void fireAll() {
			for (Runnable task : new ArrayList<Runnable>(scheduled))
				task.run();
		}
	}

	/** A request whose async the test can see into. */
	private static final class Parked {
		final RequestContext context = new RequestContext();
		final HttpServletRequest request = mock(HttpServletRequest.class);
		final AsyncContext async = mock(AsyncContext.class);
		final List<AsyncListener> listeners = new ArrayList<AsyncListener>();
		final AtomicInteger answered = new AtomicInteger();
		long heldMillis = -1;

		Parked(String address, boolean asyncSupported) {
			when(request.getRemoteAddr()).thenReturn(address);
			when(request.isAsyncSupported()).thenReturn(asyncSupported);
			when(request.startAsync()).thenReturn(async);
			doAnswer(inv -> { listeners.add(inv.getArgument(0)); return null; }).when(async).addListener(any(AsyncListener.class));
			doAnswer(inv -> { ((Runnable) inv.getArgument(0)).run(); return null; }).when(async).start(any(Runnable.class));
			context.setRequest(request);
			context.setRequestType(FCHeaders.COMPONENT_TOPLEVEL);
		}

		LongConsumer answer() {
			return millis -> { heldMillis = millis; answered.incrementAndGet(); };
		}

		void fire(java.util.function.BiConsumer<AsyncListener, AsyncEvent> event) {
			for (AsyncListener listener : listeners)
				event.accept(listener, new AsyncEvent(async));
		}
	}

	private final HandTimer timer = new HandTimer();

	private GuardHold hold(int maxHeld, int maxPerClient) {
		return new GuardHold(true, maxHeld, maxPerClient, timer);
	}

	@Test
	public void aHeldRequestReturnsTheThreadAndIsAnsweredWhenTheTimerFires() throws Exception {
		GuardHold hold = hold(10, 10);
		Parked p = new Parked("203.0.113.7", true);

		assertTrue(hold.park(p.context, "listed", 5000, p.answer()));

		assertEquals("nothing is written while held", 0, p.answered.get());
		assertEquals(1, hold.getHeld());
		assertEquals(Long.valueOf(5000), timer.delays.get(0));
		verify(p.async).setTimeout(5000 + GuardHold.CONTAINER_BACKSTOP_MILLIS);

		timer.fireAll();

		assertEquals(1, p.answered.get());
		assertTrue(0 <= p.heldMillis);
		verify(p.async).start(any(Runnable.class));
		verify(p.async).complete();
		assertEquals(0, hold.getHeld());
		assertEquals(0, hold.getHeld("203.0.113.7"));
	}

	@Test
	public void pastTheNodeBoundTheAnswerIsSentAtOnce() {
		GuardHold hold = hold(2, 10);

		assertTrue(hold.park(new Parked("203.0.113.1", true).context, "listed", 1000, m -> { }));
		assertTrue(hold.park(new Parked("203.0.113.2", true).context, "listed", 1000, m -> { }));

		Parked third = new Parked("203.0.113.3", true);
		assertFalse("past max-held the caller answers now - never an allow", hold.park(third.context, "listed", 1000, third.answer()));
		verify(third.request, never()).startAsync();
		assertEquals(0, third.answered.get());
		assertEquals(2, hold.getHeld());
		assertEquals(1, hold.getSkipped("listed", GuardHold.Skip.NODE_FULL));
	}

	@Test
	public void pastThePerClientBoundTheAnswerIsSentAtOnce() {
		GuardHold hold = hold(100, 2);

		assertTrue(hold.park(new Parked("203.0.113.7", true).context, "listed", 1000, m -> { }));
		assertTrue(hold.park(new Parked("203.0.113.7", true).context, "listed", 1000, m -> { }));
		assertFalse(hold.park(new Parked("203.0.113.7", true).context, "listed", 1000, m -> { }));
		assertEquals(1, hold.getSkipped("listed", GuardHold.Skip.CLIENT_FULL));

		// another client is not affected, and the refused one took no node-wide slot
		assertTrue(hold.park(new Parked("203.0.113.8", true).context, "listed", 1000, m -> { }));
		assertEquals(3, hold.getHeld());
		assertEquals(2, hold.getHeld("203.0.113.7"));

		// a released slot is the client's again
		timer.scheduled.get(0).run();
		assertEquals(1, hold.getHeld("203.0.113.7"));
		assertTrue(hold.park(new Parked("203.0.113.7", true).context, "listed", 1000, m -> { }));
	}

	@Test
	public void aContainerThatCannotHoldAnswersAtOnce() {
		GuardHold hold = hold(10, 10);
		Parked p = new Parked("203.0.113.7", false);

		assertFalse(hold.park(p.context, "listed", 1000, p.answer()));
		assertFalse(hold.park(p.context, "listed", 1000, p.answer()));

		verify(p.request, never()).startAsync();
		assertEquals(2, hold.getSkipped("listed", GuardHold.Skip.NO_ASYNC));
		assertEquals(0, hold.getHeld());
	}

	@Test
	public void aContainerThatRefusesStartAsyncGivesTheSlotsBack() {
		GuardHold hold = hold(10, 10);
		Parked p = new Parked("203.0.113.7", true);
		when(p.request.startAsync()).thenThrow(new IllegalStateException("not async"));

		assertFalse(hold.park(p.context, "listed", 1000, p.answer()));
		assertEquals(0, hold.getHeld());
		assertEquals(0, hold.getHeld("203.0.113.7"));
		assertEquals(1, hold.getSkipped("listed", GuardHold.Skip.NO_ASYNC));
	}

	@Test
	public void holdsOffHoldNothing() {
		GuardHold off = new GuardHold(false, 10, 10, timer);
		Parked p = new Parked("203.0.113.7", true);

		assertFalse(off.park(p.context, "listed", 1000, p.answer()));
		verify(p.request, never()).startAsync();
		assertTrue(timer.scheduled.isEmpty());
	}

	@Test
	public void aClientThatHangsUpIsCountedLoggedAndGivesItsSlotsBack() {
		GuardHold hold = hold(10, 10);
		Parked p = new Parked("203.0.113.7", true);
		assertTrue(hold.park(p.context, "listed", 5000, p.answer()));

		p.fire((listener, event) -> {
			try { listener.onError(event); } catch (Exception e) { throw new RuntimeException(e); }
		});

		assertEquals("the refusal is still logged - its writes fail quietly", 1, p.answered.get());
		assertEquals(1, hold.getSkipped("listed", GuardHold.Skip.DISCONNECTED));
		assertEquals(0, hold.getHeld());
		assertEquals("the timer entry is cancelled", 1, timer.cancelled);

		// the timer firing afterwards (a cancel that lost the race) answers nothing twice
		timer.fireAll();
		assertEquals(1, p.answered.get());
		assertEquals(0, hold.getHeld());
	}

	@Test
	public void theContainerBackstopAnswersWhenTheTimerNeverFires() {
		GuardHold hold = hold(10, 10);
		Parked p = new Parked("203.0.113.7", true);
		assertTrue(hold.park(p.context, "listed", 5000, p.answer()));

		p.fire((listener, event) -> {
			try { listener.onTimeout(event); } catch (Exception e) { throw new RuntimeException(e); }
		});

		assertEquals(1, p.answered.get());
		verify(p.async).complete();
		assertEquals(0, hold.getHeld());

		p.fire((listener, event) -> {
			try { listener.onComplete(event); } catch (Exception e) { throw new RuntimeException(e); }
		});
		timer.fireAll();
		assertEquals("exactly once", 1, p.answered.get());
		assertEquals(0, hold.getHeld());
	}

	@Test
	public void releaseAllAnswersEveryHeldRequestNowAndStopsTheTimer() {
		GuardHold hold = hold(10, 10);
		Parked a = new Parked("203.0.113.1", true);
		Parked b = new Parked("203.0.113.2", true);
		assertTrue(hold.park(a.context, "listed", 20000, a.answer()));
		assertTrue(hold.park(b.context, "scanner", 20000, b.answer()));

		hold.releaseAll();

		assertEquals(1, a.answered.get());
		assertEquals(1, b.answered.get());
		assertEquals(0, hold.getHeld());
		assertEquals(2, timer.cancelled);
		assertTrue(timer.shutdown);

		timer.fireAll();
		assertEquals(1, a.answered.get());
	}

	@Test
	public void aContainerThatWillNotDispatchIsAnsweredFromTheReleasingThread() {
		GuardHold hold = hold(10, 10);
		Parked p = new Parked("203.0.113.7", true);
		doAnswer(inv -> { throw new IllegalStateException("stopping"); }).when(p.async).start(any(Runnable.class));
		assertTrue(hold.park(p.context, "listed", 1000, p.answer()));

		timer.fireAll();

		assertEquals(1, p.answered.get());
		verify(p.async, times(1)).complete();
	}

	@Test
	public void theHeldTimeIsCountedPerRule() {
		GuardHold hold = hold(10, 10);
		Parked p = new Parked("203.0.113.7", true);
		assertTrue(hold.park(p.context, "listed", 1000, p.answer()));
		timer.fireAll();

		assertTrue(0 <= hold.getHeldSeconds("listed"));
		assertEquals(0, hold.getHeldSeconds("never-held"), 0);
		assertEquals(0, hold.getSkipped("never-held", GuardHold.Skip.NODE_FULL));
	}

	// ---- what the engine decides to hold ------------------------------------------------------------------------

	@Test
	public void onlyAClientsOwnRequestIsHeld() {
		GuardAction held = GuardAction.reject(403, "Listed").withDelay(1000, 1000);

		Parked toplevel = new Parked("203.0.113.7", true);
		assertEquals(1000, GuardRuleEngine.holdMillis(held, toplevel.context));

		// an include is the origin's page asking, not the visitor
		Parked include = new Parked("203.0.113.7", true);
		include.context.setRequestType(FCHeaders.COMPONENT_INCLUDE);
		assertEquals(0, GuardRuleEngine.holdMillis(held, include.context));

		// a load-time probe is not traffic
		assertEquals(0, GuardRuleEngine.holdMillis(held, GuardRuleEngine.probeContext("http://127.0.0.1/x")));

		// an action without a delay
		assertEquals(0, GuardRuleEngine.holdMillis(GuardAction.reject(403, "Listed"), toplevel.context));
	}

	@Test(expected = IllegalArgumentException.class)
	public void aChallengeCannotBeGivenADelay() {
		GuardAction.challenge("pow", null).withDelay(1000, 1000);
	}

	@Test(expected = IllegalArgumentException.class)
	public void aDelayPastTheCapCannotBeBuilt() {
		GuardAction.reject(403, "x").withDelay(1000, GuardAction.MAX_DELAY_MILLIS + 1);
	}
}
