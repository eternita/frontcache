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

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Rolling metrics for one command, shaped to the Hystrix dashboard JSON rather than to Resilience4j's
 * data model.
 *
 * Resilience4j's CircuitBreaker.Metrics carries failure and slow-call rates and buffered/failed/
 * successful/not-permitted counts - and no per-event-type rolling counters and no latency
 * percentiles. The dashboard asserts 36 keys and throws on the first missing one, so the counter set
 * has to be shaped like the JSON. That is what this class is: a ring of 1-second buckets of LongAdder
 * per {@link FcEventType} plus an HdrHistogram ring, read as a merged snapshot - the ring itself is
 * {@link RollingCounters}, which the guard's own counters share (2.15.0).
 *
 * Keyed by command key alone. One Frontcache node serves one site, so there is exactly one group at
 * runtime and nothing to disambiguate - the composite (domain, commandKey) key an earlier design
 * needed became unnecessary when multi-domain support was retired.
 *
 * This class also owns the in-flight registry, which does double duty: it produces
 * currentConcurrentExecutionCount for the dashboard, and it is what the semaphore-path watchdog sweeps
 * for budget overruns. Keeping one registry rather than two means the watchdog costs no per-request
 * allocation beyond what the concurrency gauge already needs.
 */
public class FcCommandMetrics {

	private static final Logger logger = LoggerFactory.getLogger(FcCommandMetrics.class);

	/** How often buckets rotate. The window length is rollingStatsMs, so 10 buckets by default. */
	static final long BUCKET_MS = 1000;

	/** Watchdog cadence. Fine-grained enough to be useful on a 1.5s budget, coarse enough to be free. */
	static final long SWEEP_MS = 250;

	private static final ConcurrentMap<String, FcCommandMetrics> INSTANCES = new ConcurrentHashMap<String, FcCommandMetrics>();

	/** Other rolling windows the scheduler advances with the commands' - see {@link #addRotation}. */
	private static final List<Runnable> ROTATIONS = new CopyOnWriteArrayList<Runnable>();

	private static volatile ScheduledExecutorService scheduler;

	private final String commandKey;
	private final String group;
	private final int bucketCount;

	private final RollingCounters<FcEventType> counters;

	private final AtomicInteger concurrentExecutions = new AtomicInteger(0);
	/** Per-bucket high-water mark of concurrentExecutions, for rollingMaxConcurrentExecutionCount. */
	private final int[] maxConcurrentPerBucket;
	/**
	 * Executions currently being watched by the semaphore-path watchdog.
	 *
	 * An identity Set of the records themselves, not a {@code Map<Long, InFlight>} keyed by a
	 * monotonic id. The id was past the {@link Long} cache within the first few hundred requests, so
	 * every watched execution boxed a Long to register and boxed another to deregister, plus the map
	 * node for each. The record is its own handle; {@link #markStart} hands it back and
	 * {@link #markEnd} removes it.
	 */
	private final Set<InFlight> inFlight = ConcurrentHashMap.newKeySet();

	private FcCommandMetrics(String commandKey, String group, int rollingStatsMs) {
		this.commandKey = commandKey;
		this.group = group;
		this.counters = new RollingCounters<FcEventType>(FcEventType.class, rollingStatsMs);
		this.bucketCount = counters.bucketCount();
		this.maxConcurrentPerBucket = new int[bucketCount];
	}

	public static FcCommandMetrics getInstance(String commandKey, String group, int rollingStatsMs)
	{
		FcCommandMetrics metrics = INSTANCES.get(commandKey);
		if (null != metrics)
			return metrics;

		synchronized (FcCommandMetrics.class) {
			metrics = INSTANCES.get(commandKey);
			if (null == metrics)
			{
				metrics = new FcCommandMetrics(commandKey, group, rollingStatsMs);
				INSTANCES.put(commandKey, metrics);
				startScheduler();
			}
		}
		return metrics;
	}

	public static Collection<FcCommandMetrics> all()
	{
		return Collections.unmodifiableCollection(INSTANCES.values());
	}

	public static FcCommandMetrics existing(String commandKey)
	{
		return INSTANCES.get(commandKey);
	}

	/**
	 * Has the scheduler advance another rolling window once a second, with the commands' - the guard's counters
	 * ({@code GuardTraffic}), which are not a command. Starts the scheduler if nothing has yet. Never removed: a window
	 * registered here lives as long as the JVM, as a command's metrics do.
	 */
	public static void addRotation(Runnable rotation)
	{
		synchronized (FcCommandMetrics.class) {
			ROTATIONS.add(rotation);
			startScheduler();
		}
	}

	/**
	 * Test seam. Forgets every command's metrics and stops the scheduler - which starts again at the next command, or
	 * at once while another window is registered ({@link #addRotation}): those live as long as the JVM.
	 */
	static void reset()
	{
		synchronized (FcCommandMetrics.class) {
			INSTANCES.clear();
			if (null != scheduler)
			{
				scheduler.shutdownNow();
				scheduler = null;
			}
			if (!ROTATIONS.isEmpty())
				startScheduler();
		}
	}

	public String getCommandKey() { return commandKey; }

	public String getGroup() { return group; }

	// ---- recording ----------------------------------------------------------

	public void markEvent(FcEventType event)
	{
		counters.increment(event);
	}

	public void recordLatency(long millis)
	{
		counters.recordLatency(millis);
	}

	/**
	 * Registers an execution and returns its token, which must be handed back to {@link #markEnd}.
	 *
	 * @param budgetMs the configured timeout for the command, or 0 for "not watched". Only the
	 *        semaphore path passes a budget: the thread path is bounded by a real TimeLimiter, so
	 *        watching it too would double-report the same overrun.
	 * @return the token to pass to {@link #markEnd}, or {@code null} when the execution is not watched
	 *         - markEnd accepts null and still maintains the concurrency gauge
	 */
	public InFlight markStart(long budgetMs, String description)
	{
		int concurrent = concurrentExecutions.incrementAndGet();

		// Racy by construction - two threads can read the same bucket and both write. The value is a
		// dashboard high-water mark, not an accounting figure, and a lock on the request path to make it
		// exact would cost more than the number is worth.
		int bucket = counters.currentBucket();
		if (concurrent > maxConcurrentPerBucket[bucket])
			maxConcurrentPerBucket[bucket] = concurrent;

		if (0 >= budgetMs)
			return null; // not watched - nothing to register, and nothing to allocate

		InFlight execution = new InFlight(System.nanoTime(), budgetMs, description);
		inFlight.add(execution);
		return execution;
	}

	/** @param execution the token from {@link #markStart}; null for an execution that was not watched */
	public void markEnd(InFlight execution)
	{
		concurrentExecutions.decrementAndGet();
		if (null != execution)
			inFlight.remove(execution);
	}

	public int getCurrentConcurrentExecutionCount()
	{
		return concurrentExecutions.get();
	}

	public int getRollingMaxConcurrentExecutionCount()
	{
		int max = 0;
		for (int i = 0; i < bucketCount; i++)
			if (maxConcurrentPerBucket[i] > max)
				max = maxConcurrentPerBucket[i];
		return max;
	}

	// ---- reading ------------------------------------------------------------

	/** Monotonic count since JVM start - what the Prometheus exporter reads. */
	public long getTotalCount(FcEventType event)
	{
		return counters.getTotal(event);
	}

	public long getRollingCount(FcEventType event)
	{
		return counters.getRolling(event);
	}

	/**
	 * Hystrix's HealthCounts total: successes plus the outcomes that mean the dependency call did not
	 * complete. Short-circuits are deliberately excluded, matching Hystrix - counting them would let an
	 * open circuit keep its own error rate pinned at 100% and never recover.
	 */
	public long getRollingTotalRequests()
	{
		return getRollingCount(FcEventType.SUCCESS) + getRollingErrorCount();
	}

	public long getRollingErrorCount()
	{
		return getRollingCount(FcEventType.FAILURE)
				+ getRollingCount(FcEventType.TIMEOUT)
				+ getRollingCount(FcEventType.THREAD_POOL_REJECTED)
				+ getRollingCount(FcEventType.SEMAPHORE_REJECTED);
	}

	public int getErrorPercentage()
	{
		long total = getRollingTotalRequests();
		if (0 == total)
			return 0;
		return (int) ((getRollingErrorCount() * 100) / total);
	}

	/**
	 * The mean and the nine percentiles, read from ONE merge of the bucket ring.
	 *
	 * The merge is the expensive part - it allocates a Histogram sized for
	 * {@link RollingCounters#MAX_TRACKED_LATENCY_MS} at three significant digits (on the order of ten thousand
	 * counters) and folds every bucket into it. Both numbers come from the same merge here because
	 * every consumer wants both, and taking them through {@link #getLatencyMean()} and
	 * {@link #getLatencyPercentiles()} separately paid for the merge twice.
	 *
	 * Immutable, so a caller can hold one for the duration of a frame or a scrape.
	 */
	public static final class LatencySnapshot {

		private final long mean;
		private final Map<String, Long> percentiles;
		private final long count;

		LatencySnapshot(long mean, Map<String, Long> percentiles, long count) {
			this.mean = mean;
			this.percentiles = percentiles;
			this.count = count;
		}

		public long getMean() {
			return mean;
		}

		/** How many values the window holds - 0 is "nothing measured", which a 0 mean cannot tell from "0 ms". */
		public long getCount() {
			return count;
		}

		/** The percentile map the dashboard expects, with its exact key set and order. */
		public Map<String, Long> getPercentiles() {
			return percentiles;
		}
	}

	/**
	 * One merge of the rolling ring.
	 *
	 * This is deliberately NOT cached here. A cache would need a TTL, and a TTL inside the accessor
	 * would make "record a latency, then read it back" quietly wrong for anything that does the two in
	 * quick succession - the tests among them. Callers that read repeatedly within one logical
	 * operation (a dashboard frame, a Prometheus scrape) hold the returned snapshot instead.
	 */
	public LatencySnapshot latencySnapshot()
	{
		return counters.latencySnapshot();
	}

	/** Convenience for a caller that wants only the mean. Costs a full merge - see {@link #latencySnapshot()}. */
	public long getLatencyMean()
	{
		return latencySnapshot().getMean();
	}

	/**
	 * The percentile map the dashboard expects, with its exact key set - it divides and plots these
	 * directly, so the shape matters as much as the numbers.
	 *
	 * Costs a full merge - see {@link #latencySnapshot()}.
	 */
	public Map<String, Long> getLatencyPercentiles()
	{
		return latencySnapshot().getPercentiles();
	}

	// ---- rotation and the watchdog -----------------------------------------

	/** Advances every instance's window by one bucket, clearing the bucket being reused. */
	static void rotateAll()
	{
		for (FcCommandMetrics metrics : INSTANCES.values())
			metrics.rotate();
		for (Runnable rotation : ROTATIONS)
			rotation.run();
	}

	void rotate()
	{
		// the high-water mark first, as before the ring was extracted: a markStart reading the new bucket must not
		// find the old window's maximum in it
		maxConcurrentPerBucket[(counters.currentBucket() + 1) % bucketCount] = 0;
		counters.rotate();
	}

	/**
	 * The semaphore-path watchdog: reports executions that outran their configured budget and does
	 * nothing else. No interrupt, no abort, no fallback, and explicitly no circuit-breaker
	 * notification - see {@link FcEventType#BUDGET_OVERRUN_OBSERVED} for why that last one matters.
	 *
	 * Reports once per execution, not once per sweep, so a request that hangs for an hour produces one
	 * log line rather than 14,400.
	 */
	static void sweepAll()
	{
		for (FcCommandMetrics metrics : INSTANCES.values())
			metrics.sweepOverruns();
	}

	void sweepOverruns()
	{
		long now = System.nanoTime();
		for (InFlight execution : inFlight)
		{
			if (execution.reported || !execution.isOverrun(now))
				continue;

			execution.reported = true;
			markEvent(FcEventType.BUDGET_OVERRUN_OBSERVED);
			logger.warn("Command " + commandKey + " exceeded its configured budget of " + execution.budgetMs
					+ "ms (" + execution.elapsedMs(now) + "ms elapsed, still running) - "
					+ execution.description
					+ ". Not aborted: semaphore-isolated commands run on the request thread and this budget"
					+ " is reported, not enforced.");
		}
	}

	private static void startScheduler()
	{
		if (null != scheduler)
			return;

		ScheduledExecutorService local = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
			@Override
			public Thread newThread(Runnable r)
			{
				Thread t = new Thread(r, "fc-metrics");
				t.setDaemon(true);
				return t;
			}
		});

		local.scheduleAtFixedRate(new Runnable() {
			@Override
			public void run()
			{
				try {
					rotateAll();
				} catch (Throwable t) {
					// a throw here would kill the scheduled task for the life of the JVM, silently
					// freezing every rolling counter - so swallow and log instead
					logger.error("Metrics rotation failed", t);
				}
			}
		}, BUCKET_MS, BUCKET_MS, TimeUnit.MILLISECONDS);

		local.scheduleAtFixedRate(new Runnable() {
			@Override
			public void run()
			{
				try {
					sweepAll();
				} catch (Throwable t) {
					logger.error("Watchdog sweep failed", t);
				}
			}
		}, SWEEP_MS, SWEEP_MS, TimeUnit.MILLISECONDS);

		scheduler = local;
	}

	/**
	 * One watched execution. Package-visible because it IS the token {@link #markStart} returns - see
	 * the {@link #inFlight} field.
	 */
	static class InFlight {

		private final long startNanos;
		private final long budgetMs;
		private final String description;
		private volatile boolean reported = false;

		InFlight(long startNanos, long budgetMs, String description) {
			this.startNanos = startNanos;
			this.budgetMs = budgetMs;
			this.description = (null == description) ? "" : description;
		}

		boolean isOverrun(long nowNanos)
		{
			return elapsedMs(nowNanos) > budgetMs;
		}

		long elapsedMs(long nowNanos)
		{
			return TimeUnit.NANOSECONDS.toMillis(nowNanos - startNanos);
		}
	}
}
