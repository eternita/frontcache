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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

/**
 * The counter itself. Time is passed in rather than read, so nothing here sleeps and the window
 * boundary can be stepped over exactly.
 */
public class WindowLimiterTest {

	private static final int SLOTS = 4096;
	private static final long WINDOW = 10000L; // the 10-second slot the limiter was designed around

	private static long key(String address) {
		return WindowLimiter.hash("test-bucket", address);
	}

	// ---- an amount: cost=score: (2.16.0) ---------------------------------------------------------

	@Test
	public void anAmountOfOneIsTheCountOfArrivals() {
		WindowLimiter counted = new WindowLimiter("test-bucket", 3, WINDOW, SLOTS);
		WindowLimiter added = new WindowLimiter("test-bucket", 3, WINDOW, SLOTS);
		long ip = key("203.0.113.7");
		for (int i = 0; i < 6; i++)
			assertEquals("request " + i, counted.checkAndCountFlagged(ip, 1000), added.checkAndAddFlagged(ip, 1000, 1));
		assertEquals(counted.getOverLimitCount(), added.getOverLimitCount());
	}

	@Test
	public void theAddThatGoesAboveTheLimitIsTheOneCrossing() {
		WindowLimiter limiter = new WindowLimiter("test-bucket", 10, WINDOW, SLOTS);
		long ip = key("203.0.113.7");

		assertEquals(0, limiter.checkAndAddFlagged(ip, 1000, 4));
		assertEquals("at the limit is within it", 0, limiter.checkAndAddFlagged(ip, 1000, 6));
		long crossing = limiter.checkAndAddFlagged(ip, 1000, 1);
		assertTrue(0 != (crossing & WindowLimiter.FIRST_OVER_LIMIT));
		long after = limiter.checkAndAddFlagged(ip, 1000, 3);
		assertTrue(0 < after);
		assertEquals("once per window", 0, after & WindowLimiter.FIRST_OVER_LIMIT);
		assertEquals(1, limiter.getOverLimitCount());

		long other = key("198.51.100.9");
		assertTrue("one add larger than the limit crosses",
				0 != (limiter.checkAndAddFlagged(other, 1000, 25) & WindowLimiter.FIRST_OVER_LIMIT));
	}

	@Test
	public void anAmountSaturatesInsteadOfOverflowingIntoTheWindowId() {
		WindowLimiter limiter = new WindowLimiter("test-bucket", 10, WINDOW, SLOTS);
		long ip = key("203.0.113.7");
		for (int i = 0; i < 4; i++)
			limiter.checkAndAddFlagged(ip, 1000, WindowLimiter.MAX_LIMIT);
		assertTrue("still over, in the same window", 0 < limiter.over(ip, 1000));
		assertEquals("and the next window starts afresh", 0, limiter.over(ip, 1000 + WINDOW));
	}

	@Test
	public void overReadsAboveTheLimitAndNeverWrites() {
		WindowLimiter limiter = new WindowLimiter("test-bucket", 2, WINDOW, 1); // one slot: every key collides
		long a = key("203.0.113.7");
		long b = key("198.51.100.9");

		assertEquals("an empty slot", 0, limiter.over(a, 1000));
		limiter.checkAndAddFlagged(a, 1000, 2);
		assertEquals("at the limit is not over it", 0, limiter.over(a, 1000));
		assertEquals("another key's slot reads as 0", 0, limiter.over(b, 1000));
		assertEquals("and is not taken over", 0, limiter.getTakeovers());
		limiter.checkAndAddFlagged(a, 1000, 1);
		assertTrue(0 < limiter.over(a, 1000));
	}

	@Test(expected = IllegalArgumentException.class)
	public void anAmountIsAtLeastOne() {
		new WindowLimiter("test-bucket", 2, WINDOW, SLOTS).checkAndAddFlagged(key("203.0.113.7"), 1000, 0);
	}

	// ---- the basic contract: N per window ----------------------------------------------------

	@Test
	public void limitRequestsAreAllowedAndTheNextOneIsNot() {
		WindowLimiter limiter = new WindowLimiter("test-bucket", 100, WINDOW, SLOTS);
		long ip = key("203.0.113.7");

		for (int i = 1; i <= 100; i++)
			assertEquals("request " + i + " of 100 must be allowed", 0, limiter.checkAndCount(ip, 1000));

		assertTrue("request 101 must be limited", 0 < limiter.checkAndCount(ip, 1000));
	}

	@Test
	public void staysLimitedForTheRestOfTheWindow() {
		WindowLimiter limiter = new WindowLimiter("test-bucket", 3, WINDOW, SLOTS);
		long ip = key("203.0.113.7");

		for (int i = 0; i < 3; i++)
			limiter.checkAndCount(ip, 0);

		assertTrue(0 < limiter.checkAndCount(ip, 1));
		assertTrue(0 < limiter.checkAndCount(ip, 5000));
		assertTrue(0 < limiter.checkAndCount(ip, WINDOW - 1));
	}

	@Test
	public void countResetsWhenTheWindowRollsOver() {
		WindowLimiter limiter = new WindowLimiter("test-bucket", 3, WINDOW, SLOTS);
		long ip = key("203.0.113.7");

		for (int i = 0; i < 3; i++)
			limiter.checkAndCount(ip, 9000);

		assertTrue("over the limit inside the slot", 0 < limiter.checkAndCount(ip, 9999));
		assertEquals("first request of the next slot starts from zero", 0, limiter.checkAndCount(ip, 10000));
	}

	@Test
	public void differentAddressesDoNotShareACount() {
		WindowLimiter limiter = new WindowLimiter("test-bucket", 2, WINDOW, SLOTS);

		limiter.checkAndCount(key("203.0.113.7"), 0);
		limiter.checkAndCount(key("203.0.113.7"), 0);
		assertTrue(0 < limiter.checkAndCount(key("203.0.113.7"), 0));

		assertEquals("a different client has its own budget", 0, limiter.checkAndCount(key("198.51.100.9"), 0));
	}

	@Test
	public void oneBigWindowIsNotSlicedByTheGrid() {
		// a 1h window: two requests an hour apart must land in different slots, two minutes apart
		// in the same one
		WindowLimiter limiter = new WindowLimiter("test-bucket", 1, 3600000L, SLOTS);
		long ip = key("203.0.113.7");

		assertEquals(0, limiter.checkAndCount(ip, 0));
		assertTrue(0 < limiter.checkAndCount(ip, 120000));
		assertEquals(0, limiter.checkAndCount(ip, 3600000));
	}

	// ---- Retry-After -------------------------------------------------------------------------

	@Test
	public void retryAfterIsTheTimeLeftInTheWindowAndNeverZero() {
		WindowLimiter limiter = new WindowLimiter("test-bucket", 1, WINDOW, SLOTS);
		long ip = key("203.0.113.7");

		limiter.checkAndCount(ip, 12000);                         // slot 1, starts at 10000
		assertEquals(WINDOW - 2000, limiter.checkAndCount(ip, 12000));
		assertEquals(1, limiter.checkAndCount(ip, 19999));        // the very last millisecond still says "wait"
	}

	// ---- packing edges -----------------------------------------------------------------------

	@Test
	public void countSaturatesInsteadOfOverflowingIntoTheWindowId() {
		// A count that wrapped past its 20 bits would corrupt the window id and silently reset the
		// client. Drive one key past the ceiling and check it is still limited afterwards.
		WindowLimiter limiter = new WindowLimiter("test-bucket", 1, WINDOW, SLOTS);
		long ip = key("203.0.113.7");

		for (int i = 0; i < WindowLimiter.COUNT_MASK + 16; i++)
			limiter.checkAndCount(ip, 0);

		assertTrue("still limited after saturating", 0 < limiter.checkAndCount(ip, 0));
		assertEquals("and still resets on the next window", 0, limiter.checkAndCount(ip, WINDOW));
	}

	@Test
	public void aTakeoverStartsAFreshCountRatherThanInheritingAForeignOne() {
		// A one-slot array forces every key to collide, which is the case that must not let an
		// attacker get a chosen victim limited by exhausting a colliding slot.
		WindowLimiter limiter = new WindowLimiter("test-bucket", 2, WINDOW, 1);
		long attacker = key("203.0.113.7");
		long victim = key("198.51.100.9");

		for (int i = 0; i < 50; i++)
			limiter.checkAndCount(attacker, 0);

		assertEquals("the colliding client must not inherit an exhausted count",
				0, limiter.checkAndCount(victim, 0));
		assertTrue("collisions are visible as takeovers", 0 < limiter.getTakeovers());
	}

	@Test
	public void anUncontendedSlotReportsNoTakeovers() {
		WindowLimiter limiter = new WindowLimiter("test-bucket", 100, WINDOW, SLOTS);
		long ip = key("203.0.113.7");

		for (int i = 0; i < 50; i++)
			limiter.checkAndCount(ip, 0);

		assertEquals(0, limiter.getTakeovers());
	}

	@Test
	public void hashSpreadsAcrossIndexAndTag() {
		// index comes from the low bits and the tag from the high ones; if they were correlated the
		// tag would add no collision discrimination at all
		long a = WindowLimiter.hash("bucket", "203.0.113.7");
		long b = WindowLimiter.hash("bucket", "203.0.113.8");
		long c = WindowLimiter.hash("other-bucket", "203.0.113.7");

		assertTrue("neighbouring addresses must not collide", a != b);
		assertTrue("the bucket name must be part of the key", a != c);
	}

	// ---- concurrency -------------------------------------------------------------------------

	@Test
	public void concurrentRequestsForOneKeyDoNotLoseOrTearState() throws Exception {
		final WindowLimiter limiter = new WindowLimiter("test-bucket", 200, WINDOW, SLOTS);
		final long ip = key("203.0.113.7");

		final int threads = 8;
		final int perThread = 100;
		final AtomicInteger allowed = new AtomicInteger();
		final CountDownLatch start = new CountDownLatch(1);
		final CountDownLatch done = new CountDownLatch(threads);

		for (int t = 0; t < threads; t++)
		{
			new Thread(new Runnable() {
				@Override
				public void run() {
					try {
						start.await();
						for (int i = 0; i < perThread; i++)
							if (0 == limiter.checkAndCount(ip, 0))
								allowed.incrementAndGet();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					} finally {
						done.countDown();
					}
				}
			}).start();
		}

		start.countDown();
		assertTrue(done.await(30, TimeUnit.SECONDS));

		// Contention beyond the CAS retries fails OPEN, so the count can drift up but never down:
		// at least the limit is admitted, and never more than the total sent.
		int admitted = allowed.get();
		assertTrue("admitted " + admitted + ", expected at least the limit", 200 <= admitted);
		assertTrue("admitted " + admitted + ", expected no more than everything sent", threads * perThread >= admitted);
	}

	// ---- the first request over the limit is flagged, once per key and window --------------------------------

	@Test
	public void theRequestThatCrossesTheLimitIsFlaggedOncePerWindow() {
		WindowLimiter limiter = new WindowLimiter("test-bucket", 3, WINDOW, SLOTS);
		long ip = key("203.0.113.7");

		for (int i = 0; i < 3; i++)
			assertEquals(0L, limiter.checkAndCountFlagged(ip, 1000));
		long crossing = limiter.checkAndCountFlagged(ip, 1000);
		assertTrue("the fourth request crosses the limit", 0 != (crossing & WindowLimiter.FIRST_OVER_LIMIT));
		assertEquals("the flag masks off to the Retry-After", WINDOW - 1000, crossing & ~WindowLimiter.FIRST_OVER_LIMIT);
		for (int i = 0; i < 5; i++)
			assertEquals("later refusals are not flagged", 0L,
					limiter.checkAndCountFlagged(ip, 1000) & WindowLimiter.FIRST_OVER_LIMIT);
		assertEquals("checkAndCount never shows the flag", WINDOW - 1000, limiter.checkAndCount(ip, 1000));
		assertEquals(1, limiter.getOverLimitCount());

		// the next window: a fresh count, and a fresh crossing
		for (int i = 0; i < 3; i++)
			limiter.checkAndCountFlagged(ip, WINDOW + 1);
		assertTrue(0 != (limiter.checkAndCountFlagged(ip, WINDOW + 1) & WindowLimiter.FIRST_OVER_LIMIT));
		assertEquals(2, limiter.getOverLimitCount());
	}

	@Test
	public void aSaturatedCountIsNotFlaggedAgain() {
		WindowLimiter limiter = new WindowLimiter("test-bucket", WindowLimiter.MAX_LIMIT, WINDOW, 16);
		long ip = key("203.0.113.7");

		int flagged = 0;
		for (int i = 0; i < WindowLimiter.MAX_LIMIT + 10; i++)
			if (0 != (limiter.checkAndCountFlagged(ip, 1) & WindowLimiter.FIRST_OVER_LIMIT))
				flagged++;
		assertEquals(1, flagged);
	}


	// ---- peek and add: a deferred (count-if=) bucket, 2.16.0 -------------------------------------------

	// ---- count: the guard-lookup action's read, 2.17.0 -----------------------------------------------

	@Test
	public void countReadsItsOwnKeyThisWindowAndWritesNothing() {
		WindowLimiter limiter = new WindowLimiter("test-bucket", 2, WINDOW, SLOTS);
		long ip = key("203.0.113.7");

		assertEquals("an empty slot", 0L, limiter.count(ip, 1000));
		limiter.checkAndCount(ip, 1000);
		limiter.checkAndCount(ip, 1000);
		limiter.checkAndCount(ip, 1000);
		for (int i = 0; i < 100; i++)
			assertEquals(3L, limiter.count(ip, 1000));
		assertEquals("another key", 0L, limiter.count(key("198.51.100.9"), 1000));
		assertEquals("the next window", 0L, limiter.count(ip, 1000 + WINDOW));
		assertEquals("a count wrote nothing: the fourth arrival is refused as the fourth", WINDOW - 1000,
				limiter.checkAndCount(ip, 1000));
		assertEquals(4L, limiter.count(ip, 1000));
		assertEquals(WINDOW - 1000, limiter.millisLeft(1000));
	}

	@Test
	public void peekNeverCounts() {
		WindowLimiter limiter = new WindowLimiter("test-bucket", 2, WINDOW, SLOTS);
		long ip = key("203.0.113.7");

		for (int i = 0; i < 100; i++)
			assertEquals(0L, limiter.peek(ip, 1000));
		assertEquals("a peek wrote nothing", 0L, limiter.checkAndCount(ip, 1000));
	}

	@Test
	public void addCrossesOnceWhenTheCountReachesTheLimit() {
		WindowLimiter limiter = new WindowLimiter("test-bucket", 3, WINDOW, SLOTS);
		long ip = key("203.0.113.7");

		assertFalse(limiter.add(ip, 1000, 1));
		assertFalse(limiter.add(ip, 1000, 1));
		assertEquals("below the limit the client passes", 0L, limiter.peek(ip, 1000));
		assertTrue("the third answer takes it to the limit", limiter.add(ip, 1000, 1));
		assertEquals("at the limit the next request is refused, told when the window ends", WINDOW - 1000,
				limiter.peek(ip, 1000));
		assertFalse("a crossing is announced once", limiter.add(ip, 1000, 1));
		assertEquals(1, limiter.getOverLimitCount());

		assertEquals("the next window starts afresh", 0L, limiter.peek(ip, WINDOW + 1));
		assertFalse(limiter.add(ip, WINDOW + 1, 1));
	}

	@Test
	public void anAmountOverTheLimitCrossesInOneAdd() {
		WindowLimiter limiter = new WindowLimiter("test-bucket", 3, WINDOW, SLOTS);
		long ip = key("203.0.113.7");

		assertTrue(limiter.add(ip, 1000, 10));
		assertTrue(0 < limiter.peek(ip, 1000));
		assertFalse("nothing is added for nothing", limiter.add(key("198.51.100.9"), 1000, 0));
	}

	@Test
	public void addSaturatesRatherThanOverflowingIntoTheWindow() {
		WindowLimiter limiter = new WindowLimiter("test-bucket", WindowLimiter.MAX_LIMIT, WINDOW, 16);
		long ip = key("203.0.113.7");

		assertTrue(limiter.add(ip, 1000, Long.MAX_VALUE / 2));
		assertFalse(limiter.add(ip, 1000, WindowLimiter.COUNT_MASK));
		assertTrue("still over, still this window", 0 < limiter.peek(ip, 1000));
		assertEquals("and the next window is clean", 0L, limiter.peek(ip, WINDOW + 1));
	}

	@Test
	public void peekReadsAnotherKeysSlotAsNothingAndLeavesIt() {
		// one slot: every key collides
		WindowLimiter limiter = new WindowLimiter("test-bucket", 2, WINDOW, 1);
		long a = key("203.0.113.7");
		long b = key("198.51.100.9");

		limiter.add(a, 1000, 2);
		assertEquals("another key's count is not this key's", 0L, limiter.peek(b, 1000));
		assertTrue("and a peek took nothing over", 0 < limiter.peek(a, 1000));
		assertEquals(0, limiter.getTakeovers());

		limiter.add(b, 1000, 1);
		assertEquals("an add takes the slot over, as an arrival does", 1, limiter.getTakeovers());
	}

}
