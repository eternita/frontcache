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

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

import org.frontcache.FCConfig;
import org.frontcache.guard.GuardConfigException;
import org.frontcache.guard.GuardHold;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Holds the {@link PaceSchedule} of every {@code pace:} bucket (2.15.0), keyed by bucket name - the same lifecycle as
 * {@link GuardRateLimiterRegistry}'s limiters, for the same reason.
 *
 * <b>Process-scoped on purpose.</b> A reload builds a new rule list; if a schedule lived in the rule, an operator editing
 * an unrelated rule would hand every paced crawler its turns back. A schedule survives a reload while its interval
 * ({@code window / n}) is unchanged - a burst or a max-wait is applied per request, so changing one keeps it - and is
 * rebuilt when the interval changes. Buckets no rule names any more are dropped by {@link #retain(Set)}.
 *
 * Bound by the engine at load ({@code GuardRuleEngine}), never by the parser: the console's and the portal's validation
 * parse rules with no node, and must not allocate a schedule for each.
 *
 * Every schedule's slots count against {@value GuardRateLimiterRegistry#MAX_TOTAL_SLOTS_PROPERTY}, with the rate
 * limiters', so the two together are bounded by one number.
 *
 * Static state is otherwise hostile to tests, so {@link #reset()} exists for them.
 */
public final class GuardPaceRegistry {

	public static final String SLOTS_PROPERTY = "front-cache.guard-rules.pace.slots";

	static final int DEFAULT_SLOTS = 262144; // 2 MB

	private static final Logger logger = LoggerFactory.getLogger(GuardPaceRegistry.class);

	private static final Map<String, PaceSchedule> schedules = new ConcurrentHashMap<String, PaceSchedule>();

	// per rule name, since the node started: requests refused past max-wait. Bounded by the names an operator writes.
	private static final Map<String, LongAdder> refused = new ConcurrentHashMap<String, LongAdder>();

	private GuardPaceRegistry() {
	}

	/**
	 * @return false when {@code front-cache.guard-rules.delay.enabled=false} - the kill switch of every hold, read at load:
	 *         then every {@code pace:} serves at once (it fails open; a pace never refuses with holds off)
	 */
	public static boolean isEnabled() {
		return Boolean.parseBoolean(FCConfig.getProperty(GuardHold.ENABLED_PROPERTY, "true"));
	}

	/**
	 * The schedule of a bucket, created on first use and kept across reloads while its interval and key are unchanged.
	 *
	 * @throws GuardConfigException when allocating it would exceed max-total-slots (with the rate limiters'), so the rule
	 *                              is skipped with an error instead of the node running out of heap
	 */
	public static synchronized PaceSchedule schedule(PaceSpec spec)
	{
		String bucket = spec.getBucket();
		long interval = spec.getIntervalMicros();
		String key = spec.getKey().toString();

		PaceSchedule existing = schedules.get(bucket);
		if (null != existing && existing.getIntervalMicros() == interval && existing.getKey().equals(key))
			return existing;

		int slotCount = slotCount();
		long inUse = allocatedSlots() + GuardRateLimiterRegistry.allocatedSlots()
				- ((null != existing) ? existing.getSlotCount() : 0);
		long maxTotal = GuardRateLimiterRegistry.maxTotalSlots();
		if (inUse + slotCount > maxTotal)
			throw new GuardConfigException("pace bucket '" + bucket + "' would need " + slotCount + " slots on top of " + inUse
					+ " already allocated, over the " + maxTotal + " allowed by " + GuardRateLimiterRegistry.MAX_TOTAL_SLOTS_PROPERTY);

		PaceSchedule schedule = new PaceSchedule(bucket, key, interval, slotCount);
		schedules.put(bucket, schedule);

		String keyed = RateKey.IP.equals(key) ? "" : " by " + key;
		if (null != existing)
			logger.info("Pace bucket '" + bucket + "' rebuilt for one request every " + interval + "us" + keyed + " - its"
					+ " schedules were reset because the rate or the key changed");
		else
			logger.info("Pace bucket '" + bucket + "' allocated: one request every " + interval + "us" + keyed + ", "
					+ slotCount + " slots");
		return schedule;
	}

	/** Drops the schedules of buckets no longer named by a loaded rule - called at the end of a load. */
	public static synchronized void retain(Set<String> bucketsInUse)
	{
		if (null == bucketsInUse)
			return;
		for (Iterator<Map.Entry<String, PaceSchedule>> it = schedules.entrySet().iterator(); it.hasNext(); )
		{
			Map.Entry<String, PaceSchedule> entry = it.next();
			if (!bucketsInUse.contains(entry.getKey()))
			{
				it.remove();
				logger.info("Pace bucket '" + entry.getKey() + "' released - no rule refers to it any more");
			}
		}
	}

	public static Collection<PaceSchedule> getSchedules() {
		return new ArrayList<PaceSchedule>(schedules.values());
	}

	/** A request a rule refused past its max-wait. */
	public static void countRefused(String rule) {
		refused.computeIfAbsent(rule, r -> new LongAdder()).increment();
	}

	/** @return requests the rule refused past its max-wait, since the node started */
	public static long getRefused(String rule) {
		LongAdder count = refused.get(rule);
		return (null == count) ? 0 : count.sum();
	}

	/** for tests */
	public static synchronized void reset() {
		schedules.clear();
		refused.clear();
	}

	/** Not synchronized: the rate registry reads it under its own lock, and this one reads the rate's under this one. */
	static long allocatedSlots()
	{
		long total = 0;
		for (PaceSchedule schedule : schedules.values())
			total += schedule.getSlotCount();
		return total;
	}

	/** @return configured slots per bucket, rounded up to a power of two */
	static int slotCount()
	{
		int configured = DEFAULT_SLOTS;
		String value = FCConfig.getProperty(SLOTS_PROPERTY);
		if (null != value && 0 < value.trim().length())
		{
			try {
				configured = Integer.parseInt(value.trim());
			} catch (NumberFormatException e) {
				logger.error("Ignoring non-numeric " + SLOTS_PROPERTY + "='" + value + "', using " + DEFAULT_SLOTS);
			}
		}
		if (GuardRateLimiterRegistry.MIN_SLOTS > configured)
			configured = GuardRateLimiterRegistry.MIN_SLOTS;
		return Integer.highestOneBit(configured - 1) << 1;
	}
}
