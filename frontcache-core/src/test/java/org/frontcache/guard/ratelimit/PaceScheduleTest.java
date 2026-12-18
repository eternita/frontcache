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
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * GCRA, on a hand-held clock (microseconds): what a {@code pace:} rule does with each request's turn.
 */
public class PaceScheduleTest {

	private static final long T = 500_000L;          // pace:2/1s - one request every 500 ms
	private static final long MAX_WAIT = 10_000_000L; // 10 s
	private static final long KEY = WindowLimiter.hash("bucket", "203.0.113.7");

	private static PaceSchedule schedule() {
		return new PaceSchedule("bucket", T, 1024);
	}

	@Test
	public void theFirstRequestIsServedAndTheExcessWaitsItsTurn() {
		PaceSchedule pace = schedule();
		long t = 1_000_000L;

		assertEquals("on the rate: at once", 0, pace.take(KEY, t, 0, MAX_WAIT));
		assertEquals("one ahead: one interval", T, pace.take(KEY, t, 0, MAX_WAIT));
		assertEquals("two ahead: two intervals", 2 * T, pace.take(KEY, t, 0, MAX_WAIT));
	}

	@Test
	public void waitOfReadsTheNextTurnWithoutTakingIt() {
		// the guard-lookup action's read (2.17.0)
		PaceSchedule pace = schedule();
		long t = 1_000_000L;

		assertEquals("an idle client is served now", 0, pace.waitOf(KEY, t, 0));
		pace.take(KEY, t, 0, MAX_WAIT);
		for (int i = 0; i < 10; i++)
			assertEquals(T, pace.waitOf(KEY, t, 0));
		assertEquals("reading it took no turn", T, pace.take(KEY, t, 0, MAX_WAIT));
		assertEquals("a burst's tolerance is taken off", T, pace.waitOf(KEY, t, T));
		assertEquals("another key's slot is a first arrival", 0,
				pace.waitOf(WindowLimiter.hash("bucket", "198.51.100.9"), t, 0));
	}

	@Test
	public void aSequentialClientIsServedAtExactlyTheRate() {
		// each request arrives as the previous one is answered: every one after the first waits one interval
		PaceSchedule pace = schedule();
		long t = 1_000_000L;
		long first = pace.take(KEY, t, 0, MAX_WAIT);
		assertEquals(0, first);
		for (int i = 0; i < 4; i++)
		{
			long wait = pace.take(KEY, t, 0, MAX_WAIT);
			assertEquals(T, wait);
			t += wait;
		}
		assertEquals("five requests in four intervals - two seconds at 2/1s", 1_000_000L + 4 * T, t);
	}

	@Test
	public void aBurstIsServedAtOnceThenTheRateApplies() {
		PaceSchedule pace = schedule();
		long t = 1_000_000L;
		long tolerance = 2 * T; // burst=2

		for (int i = 0; i < 3; i++)
			assertTrue("the request on the rate and two ahead of it", 0 >= pace.take(KEY, t, tolerance, MAX_WAIT));
		assertEquals("the fourth waits", T, pace.take(KEY, t, tolerance, MAX_WAIT));
	}

	@Test
	public void aRefusalLeavesTheTurnWhereItWas() {
		PaceSchedule pace = schedule();
		long t = 1_000_000L;
		long maxWait = T; // max-wait=500ms

		assertEquals(0, pace.take(KEY, t, 0, maxWait));
		assertEquals(T, pace.take(KEY, t, 0, maxWait));

		long refused = pace.take(KEY, t, 0, maxWait);
		assertEquals("past max-wait, the value is when its turn would be", 2 * T, refused);
		assertEquals("a refused request took no turn", 2 * T, pace.take(KEY, t, 0, maxWait));
		assertEquals("nor did the second", 2 * T, pace.take(KEY, t, 0, maxWait));

		// a client that backs off has its turn back at once
		assertEquals(T, pace.take(KEY, t + T, 0, maxWait));
	}

	@Test
	public void anIdleClientStartsAfresh() {
		PaceSchedule pace = schedule();
		long t = 1_000_000L;
		pace.take(KEY, t, 0, MAX_WAIT);
		pace.take(KEY, t, 0, MAX_WAIT);
		pace.take(KEY, t, 0, MAX_WAIT);

		long later = t + 60_000_000L;
		assertTrue("idle for a minute: served at once", 0 >= pace.take(KEY, later, 0, MAX_WAIT));
		assertEquals("and paced from there", T, pace.take(KEY, later, 0, MAX_WAIT));
	}

	@Test
	public void aCollidingKeyNeverInheritsAnotherKeysSchedule() {
		// one slot (the low bits), two tags (the high bits): an attacker who finds an address colliding with a victim's
		// must not be able to push the victim's turns back
		PaceSchedule pace = schedule();
		long attacker = 7L | (5L << 48);
		long victim = 7L | (6L << 48);
		long t = 1_000_000L;

		for (int i = 0; i < 10; i++)
			pace.take(attacker, t, 0, MAX_WAIT);

		assertEquals("the victim starts from its own arrival", 0, pace.take(victim, t, 0, MAX_WAIT));
		assertEquals("a takeover of a schedule still ahead is counted", 1, pace.getTakeovers());

		assertEquals("so does the attacker, who lost its slot - fail open, never a false hold", 0,
				pace.take(attacker, t, 0, MAX_WAIT));
	}

	@Test
	public void takingAnIdleSlotIsNotATakeover() {
		PaceSchedule pace = schedule();
		long a = 7L | (5L << 48);
		long b = 7L | (6L << 48);

		pace.take(a, 1_000_000L, 0, MAX_WAIT);
		pace.take(b, 60_000_000L, 0, MAX_WAIT);
		assertEquals(0, pace.getTakeovers());
	}

	@Test
	public void aKeyWhoseTagIsZeroStillHasASchedule() {
		PaceSchedule pace = schedule();
		long zeroTag = 9L; // the high bits are 0
		long t = 1_000_000L;

		assertEquals(0, pace.take(zeroTag, t, 0, MAX_WAIT));
		assertEquals(T, pace.take(zeroTag, t, 0, MAX_WAIT));
	}

	@Test
	public void theClockIsMonotonicMicroseconds() {
		long a = PaceSchedule.nowMicros();
		long b = PaceSchedule.nowMicros();
		assertTrue(0 <= a && a <= b);
	}
}
