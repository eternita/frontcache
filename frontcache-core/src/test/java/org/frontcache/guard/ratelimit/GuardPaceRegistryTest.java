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
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Collections;

import org.frontcache.FCConfig;
import org.frontcache.guard.GuardConfigException;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * The pace schedules' lifecycle: kept across a reload while the rate is unchanged, rebuilt when it changes, released
 * when no rule names the bucket, and bounded together with the rate limiters.
 */
public class GuardPaceRegistryTest {

	private static final long KEY = WindowLimiter.hash("crawl", "203.0.113.7");

	@Before
	public void setUp() {
		GuardPaceRegistry.reset();
		GuardRateLimiterRegistry.reset();
	}

	@After
	public void tearDown() {
		GuardPaceRegistry.reset();
		GuardRateLimiterRegistry.reset();
		FCConfig.setProperty(GuardPaceRegistry.SLOTS_PROPERTY, "");
		FCConfig.setProperty(GuardRateLimiterRegistry.SLOTS_PROPERTY, "");
		FCConfig.setProperty(GuardRateLimiterRegistry.MAX_TOTAL_SLOTS_PROPERTY, "");
	}

	private static PaceSpec spec(int count, long windowMillis, int burst, long maxWaitMillis) {
		return new PaceSpec(count, windowMillis, burst, maxWaitMillis, "crawl", true);
	}

	@Test
	public void aReloadKeepsTheSchedulesWhileTheRateIsUnchanged() {
		PaceSchedule first = GuardPaceRegistry.schedule(spec(2, 1000, 0, 10_000));
		long t = PaceSchedule.nowMicros();
		first.take(KEY, t, 0, 10_000_000L);

		// a burst and a max-wait are applied per request: changing them keeps every client's turn
		PaceSchedule again = GuardPaceRegistry.schedule(spec(2, 1000, 10, 5_000));
		assertSame(first, again);
		assertEquals("the client's turn survived", 500_000L, again.take(KEY, t, 0, 10_000_000L));
	}

	@Test
	public void aChangedRateRebuildsTheSchedule() {
		PaceSchedule first = GuardPaceRegistry.schedule(spec(2, 1000, 0, 10_000));
		long t = PaceSchedule.nowMicros();
		first.take(KEY, t, 0, 10_000_000L);

		PaceSchedule rebuilt = GuardPaceRegistry.schedule(spec(1, 1000, 0, 10_000));
		assertNotSame(first, rebuilt);
		assertEquals(1_000_000L, rebuilt.getIntervalMicros());
		assertEquals("a fresh schedule", 0, rebuilt.take(KEY, t, 0, 10_000_000L));
	}

	@Test
	public void aChangedKeyRebuildsTheSchedule() {
		PaceSchedule first = GuardPaceRegistry.schedule(spec(2, 1000, 0, 10_000));
		assertEquals("ip", first.getKey());
		assertSame(first, GuardPaceRegistry.schedule(spec(2, 1000, 0, 10_000)));

		PaceSchedule rebuilt = GuardPaceRegistry.schedule(new PaceSpec(2, 1000, 0, 10_000, "crawl", true, RateKey.prefix(24, 64)));
		assertNotSame("schedules of one keyspace mean nothing in another", first, rebuilt);
		assertEquals("prefix", rebuilt.getKey());
		assertSame(rebuilt, GuardPaceRegistry.schedule(new PaceSpec(2, 1000, 0, 10_000, "crawl", true, RateKey.prefix(24, 64))));
	}

	@Test
	public void aBucketNoRuleNamesIsReleased() {
		GuardPaceRegistry.schedule(spec(2, 1000, 0, 10_000));
		GuardPaceRegistry.retain(Collections.singleton("crawl"));
		assertEquals(1, GuardPaceRegistry.getSchedules().size());

		GuardPaceRegistry.retain(Collections.<String>emptySet());
		assertTrue(GuardPaceRegistry.getSchedules().isEmpty());
	}

	@Test
	public void schedulesCountAgainstTheRateLimitersCeiling() {
		FCConfig.setProperty(GuardPaceRegistry.SLOTS_PROPERTY, "1024");
		FCConfig.setProperty(GuardRateLimiterRegistry.SLOTS_PROPERTY, "1024");
		FCConfig.setProperty(GuardRateLimiterRegistry.MAX_TOTAL_SLOTS_PROPERTY, "2048");

		GuardRateLimiterRegistry.limiter(RateLimitSpec.parse("10/1s", "rate:10/1s").withDefaultBucket("flood"));
		GuardPaceRegistry.schedule(spec(2, 1000, 0, 10_000));

		try {
			GuardPaceRegistry.schedule(new PaceSpec(2, 1000, 0, 10_000, "another", true));
			fail("a third 1024-slot array is over 2048");
		} catch (GuardConfigException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains(GuardRateLimiterRegistry.MAX_TOTAL_SLOTS_PROPERTY));
		}
		try {
			GuardRateLimiterRegistry.limiter(RateLimitSpec.parse("10/1s", "rate:10/1s").withDefaultBucket("another"));
			fail("the rate limiters see the pace schedules' slots too");
		} catch (GuardConfigException expected) {
			// as designed
		}
	}

	@Test
	public void theSlotCountIsAPowerOfTwo() {
		FCConfig.setProperty(GuardPaceRegistry.SLOTS_PROPERTY, "3000");
		assertEquals(4096, GuardPaceRegistry.slotCount());
		FCConfig.setProperty(GuardPaceRegistry.SLOTS_PROPERTY, "10");
		assertEquals(GuardRateLimiterRegistry.MIN_SLOTS, GuardPaceRegistry.slotCount());
	}

	@Test
	public void refusalsAreCountedPerRule() {
		GuardPaceRegistry.countRefused("bot-pace");
		GuardPaceRegistry.countRefused("bot-pace");
		assertEquals(2, GuardPaceRegistry.getRefused("bot-pace"));
		assertEquals(0, GuardPaceRegistry.getRefused("other"));
	}
}
