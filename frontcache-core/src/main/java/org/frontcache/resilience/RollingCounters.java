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
package org.frontcache.resilience;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

import org.HdrHistogram.ConcurrentHistogram;
import org.HdrHistogram.Histogram;

/**
 * The rolling window the realtime monitor reads: a ring of one-second buckets of {@link LongAdder}, one per constant of
 * an enum, beside a ring of latency histograms, plus monotonic lifetime totals for Prometheus.
 *
 * Extracted from {@link FcCommandMetrics} when the guard got counters of its own ({@code org.frontcache.guard.GuardTraffic},
 * 2.15.0): a guard outcome is not a command event, so it cannot share {@link FcEventType}'s ring, and a second copy of
 * the ring would be one more place for a rotation bug to hide. Both are rotated by {@link FcCommandMetrics}'s
 * scheduler, once a second ({@link FcCommandMetrics#addRotation}).
 *
 * Not synchronized: a rotation may race a write, which then lands in the bucket being reused and is cleared - one
 * request's worth of error in a dashboard number, which is what the ring has always traded for a lock-free request
 * path. The lifetime totals never lose a write.
 *
 * @param <E> what is counted
 */
public final class RollingCounters<E extends Enum<E>> {

	static final long MAX_TRACKED_LATENCY_MS = 300000;

	private static final double[] PERCENTILES = { 0, 25, 50, 75, 90, 95, 99, 99.5, 100 };

	private final int bucketCount;
	private final int eventCount;

	private final LongAdder[][] buckets;              // [bucket][event ordinal]
	/**
	 * Monotonic lifetime totals per event, alongside the rolling ring.
	 *
	 * The ring exists because the dashboard wants a 10-second window; Prometheus wants the opposite - a counter that
	 * only ever goes up, so rate() can be computed over any window the query asks for. Exporting the rolling value as a
	 * counter would be a lie (it decreases), and exporting it as a gauge would make every useful PromQL query wrong.
	 */
	private final LongAdder[] totals;
	private final ConcurrentHistogram[] latencyBuckets;
	private volatile int currentBucket = 0;

	/**
	 * @param type what is counted
	 * @param rollingStatsMs the window; one bucket per {@link FcCommandMetrics#BUCKET_MS}, at least one
	 */
	public RollingCounters(Class<E> type, int rollingStatsMs) {
		this.bucketCount = Math.max(1, rollingStatsMs / (int) FcCommandMetrics.BUCKET_MS);
		this.eventCount = type.getEnumConstants().length;

		this.buckets = new LongAdder[bucketCount][];
		this.latencyBuckets = new ConcurrentHistogram[bucketCount];
		this.totals = new LongAdder[eventCount];
		for (int e = 0; e < eventCount; e++)
			this.totals[e] = new LongAdder();
		for (int i = 0; i < bucketCount; i++)
		{
			this.buckets[i] = new LongAdder[eventCount];
			for (int e = 0; e < eventCount; e++)
				this.buckets[i][e] = new LongAdder();
			this.latencyBuckets[i] = new ConcurrentHistogram(MAX_TRACKED_LATENCY_MS, 3);
		}
	}

	/** The window, in milliseconds - what a dashboard divides a rolling count by. */
	public int getRollingStatsMs() {
		return bucketCount * (int) FcCommandMetrics.BUCKET_MS;
	}

	int bucketCount() {
		return bucketCount;
	}

	/** The bucket being written - for a caller keeping a per-bucket value of its own beside the ring. */
	int currentBucket() {
		return currentBucket;
	}

	// ---- recording ----------------------------------------------------------

	public void increment(E event)
	{
		buckets[currentBucket][event.ordinal()].increment();
		totals[event.ordinal()].increment();
	}

	public void recordLatency(long millis)
	{
		latencyBuckets[currentBucket].recordValue(Math.min(Math.max(millis, 0), MAX_TRACKED_LATENCY_MS));
	}

	// ---- reading ------------------------------------------------------------

	/** Monotonic count since JVM start - what the Prometheus exporter reads. */
	public long getTotal(E event)
	{
		return totals[event.ordinal()].sum();
	}

	public long getRolling(E event)
	{
		long sum = 0;
		for (int i = 0; i < bucketCount; i++)
			sum += buckets[i][event.ordinal()].sum();
		return sum;
	}

	/**
	 * One merge of the latency ring: the mean and the nine percentiles the dashboard expects, with its exact key set
	 * and order.
	 *
	 * The merge is the expensive part - it allocates a {@link Histogram} sized for {@link #MAX_TRACKED_LATENCY_MS} at
	 * three significant digits (on the order of ten thousand counters) and folds every bucket into it - so a caller
	 * reading repeatedly within one logical operation (a dashboard frame, a Prometheus scrape) holds the snapshot. It
	 * is deliberately not cached here: a cache would need a TTL, and a TTL would make "record a latency, then read it
	 * back" quietly wrong.
	 */
	public FcCommandMetrics.LatencySnapshot latencySnapshot()
	{
		Histogram merged = new Histogram(MAX_TRACKED_LATENCY_MS, 3);
		for (int i = 0; i < bucketCount; i++)
			merged.add(latencyBuckets[i]);

		boolean empty = (0 == merged.getTotalCount());

		Map<String, Long> percentiles = new LinkedHashMap<String, Long>();
		for (double p : PERCENTILES)
		{
			String key = (p == Math.floor(p)) ? String.valueOf((int) p) : String.valueOf(p);
			percentiles.put(key, Long.valueOf(empty ? 0 : merged.getValueAtPercentile(p)));
		}

		return new FcCommandMetrics.LatencySnapshot(empty ? 0 : (long) merged.getMean(), percentiles,
				merged.getTotalCount());
	}

	// ---- rotation -----------------------------------------------------------

	/**
	 * Advances the window by one bucket, clearing the bucket being reused.
	 *
	 * @return the bucket now being written
	 */
	public int rotate()
	{
		int next = (currentBucket + 1) % bucketCount;
		for (LongAdder adder : buckets[next])
			adder.reset();
		latencyBuckets[next].reset();
		currentBucket = next;
		return next;
	}
}
