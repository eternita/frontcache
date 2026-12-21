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
package org.frontcache.metrics;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;

import org.frontcache.FCConfig;
import org.frontcache.FrontCacheEngine;
import org.frontcache.cache.CacheManager;
import org.frontcache.cache.CacheProcessor;
import org.frontcache.cache.CacheStats;
import org.frontcache.cache.FcCacheMetrics;
import org.frontcache.guard.GuardAction;
import org.frontcache.guard.GuardHold;
import org.frontcache.include.combine.FcCombineMetrics;
import org.frontcache.guard.GuardRule;
import org.frontcache.guard.GuardRuleEngine;
import org.frontcache.guard.GuardTraffic;
import org.frontcache.guard.ratelimit.GuardRateLimiterRegistry;
import org.frontcache.guard.ratelimit.WindowLimiter;
import org.frontcache.resilience.FcCommandMetrics;
import org.frontcache.resilience.FcEventType;
import org.frontcache.resilience.FcThreadPools;
import org.frontcache.plugin.host.FrontcachePlugins;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.binder.jvm.ExecutorServiceMetrics;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.micrometer.registry.otlp.OtlpMeterRegistry;
import io.micrometer.registry.otlp.OtlpConfig;

/**
 * Prometheus / OTLP export, additive alongside the SSE stream.
 *
 * The SSE stream stays the source of truth for the Hystrix dashboard: Micrometer's model does not carry
 * Hystrix's event taxonomy, so choosing it INSTEAD would mean hand-writing the same JSON from a poorer
 * data model. So {@link FcCommandMetrics} keeps producing the dashboard's numbers and this class exports
 * the same counters through Micrometer.
 *
 * <h2>Off by default</h2>
 *
 * {@code front-cache.metrics.export=none} is the default. A node that starts a listener or an OTLP push
 * loop merely because it was upgraded is not acceptable behaviour, and an OTLP registry with no endpoint
 * configured would log a failure every step.
 *
 * <h2>Cardinality</h2>
 *
 * Series are labelled by command key and event name, and by nothing else. {@code RequestLogger} has
 * URL-level data and labelling with it would be tempting; on a page cache the URL space is unbounded by
 * construction, so that is a cardinality explosion rather than an observability feature.
 */
public class FcMetricsExport {

	static final String EXPORT_KEY = "front-cache.metrics.export";
	static final String OTLP_URL_KEY = "front-cache.metrics.otlp.url";
	static final String OTLP_STEP_KEY = "front-cache.metrics.otlp.step";
	static final String OTLP_HEADERS_KEY = "front-cache.metrics.otlp.headers";

	static final String EXPORT_NONE = "none";
	static final String EXPORT_PROMETHEUS = "prometheus";
	static final String EXPORT_OTLP = "otlp";
	static final String EXPORT_BOTH = "both";

	/** Every series carries this prefix, including the meters Resilience4j's own binders register. */
	private static final String PREFIX = "frontcache.";

	private static final Logger logger = LoggerFactory.getLogger(FcMetricsExport.class);

	private static volatile FcMetricsExport instance;

	private final CompositeMeterRegistry registry = new CompositeMeterRegistry();
	private final PrometheusMeterRegistry prometheus;
	private final OtlpMeterRegistry otlp;

	private FcMetricsExport(boolean withPrometheus, boolean withOtlp) {
		// Prefix everything, rather than only our own meters. resilience4j-micrometer registers
		// resilience4j.* names and ExecutorServiceMetrics registers executor.*; a single series prefix is
		// what makes the whole set findable and greppable in one query.
		registry.config().meterFilter(new MeterFilter() {
			@Override
			public io.micrometer.core.instrument.Meter.Id map(io.micrometer.core.instrument.Meter.Id id)
			{
				return id.getName().startsWith(PREFIX) ? id : id.withName(PREFIX + id.getName());
			}
		});

		this.prometheus = withPrometheus ? new PrometheusMeterRegistry(PrometheusConfig.DEFAULT) : null;
		this.otlp = withOtlp ? new OtlpMeterRegistry(otlpConfig(), io.micrometer.core.instrument.Clock.SYSTEM) : null;

		if (null != prometheus)
			registry.add(prometheus);
		if (null != otlp)
			registry.add(otlp);
	}

	/**
	 * Starts the exporter if configured. Idempotent, and cheap when export is off - which is why the
	 * engine can call it unconditionally at startup.
	 */
	public static synchronized void start()
	{
		if (null != instance)
			return;

		String mode = FCConfig.getProperty(EXPORT_KEY, EXPORT_NONE).trim().toLowerCase();

		boolean withPrometheus = EXPORT_PROMETHEUS.equals(mode) || EXPORT_BOTH.equals(mode);
		boolean withOtlp = EXPORT_OTLP.equals(mode) || EXPORT_BOTH.equals(mode);

		if (!withPrometheus && !withOtlp)
		{
			if (!EXPORT_NONE.equals(mode))
				logger.warn(EXPORT_KEY + "=" + mode + " is not one of none|prometheus|otlp|both"
						+ " - metrics export stays OFF");
			return;
		}

		if (withOtlp && isEmpty(FCConfig.getProperty(OTLP_URL_KEY)))
		{
			logger.error(EXPORT_KEY + " asks for OTLP but " + OTLP_URL_KEY + " is not set"
					+ " - OTLP export is disabled (a push registry with no endpoint just logs failures)");
			withOtlp = false;
			if (!withPrometheus)
				return;
		}

		FcMetricsExport export = new FcMetricsExport(withPrometheus, withOtlp);
		export.bindMeters();
		instance = export;

		logger.info("Metrics export started: prometheus=" + withPrometheus + " otlp=" + withOtlp
				+ " (all series prefixed " + PREFIX + ")");
	}

	/** Test seam - closes the registries and forgets the instance. */
	public static synchronized void stop()
	{
		if (null == instance)
			return;

		instance.registry.close();
		instance = null;
	}

	public static boolean isEnabled()
	{
		return null != instance;
	}

	/**
	 * @return the Prometheus text exposition, or null when Prometheus export is not enabled
	 */
	public static String scrape()
	{
		FcMetricsExport local = instance;
		if (null == local || null == local.prometheus)
			return null;

		return local.prometheus.scrape();
	}

	/** Package-private for tests. */
	static MeterRegistry registry()
	{
		FcMetricsExport local = instance;
		return (null == local) ? null : local.registry;
	}

	// ---- what gets exported -------------------------------------------------

	private void bindMeters()
	{
		// Resilience4j's own binders: circuit state, failure rate, bulkhead occupancy, timeout counts.
		io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics
				.ofCircuitBreakerRegistry(org.frontcache.resilience.FcResilienceRegistry.circuitBreakerRegistry())
				.bindTo(registry);
		io.github.resilience4j.micrometer.tagged.TaggedBulkheadMetrics
				.ofBulkheadRegistry(org.frontcache.resilience.FcResilienceRegistry.bulkheadRegistry())
				.bindTo(registry);
		io.github.resilience4j.micrometer.tagged.TaggedTimeLimiterMetrics
				.ofTimeLimiterRegistry(org.frontcache.resilience.FcResilienceRegistry.timeLimiterRegistry())
				.bindTo(registry);

		// Those binders alone would make Prometheus strictly poorer than the SSE stream: no per-event
		// taxonomy and no latency percentiles. We already maintain both for the dashboard, so bridge them.
		bindCommandMetrics();
		bindThreadPools();
		bindCacheMetrics();
		bindCombineMetrics();
		bindGuardMetrics();
		bindVisitorTypeMetrics();
		bindTlsFingerprintMetrics();
		bindIncludeMarkerMetrics();
		bindManagementMetrics();
		bindJvmMetrics();

		bindPluginMetrics();

		// what a plugin (the Pro jar's license and warmer series) adds - after the core's own, so a
		// plugin can never be what a core series' name or description is decided by
		FrontcachePlugins.bindMeters(registry);
	}

	/**
	 * Heap, process CPU and uptime - the JVM numbers {@code get-node-stats} already reports to the
	 * console, exported here so the same three are available to Grafana and to alerting.
	 *
	 * <h3>Why bind them here rather than bridge FcNodeStats</h3>
	 *
	 * {@code FcNodeStats} reads the same beans and deliberately owes nothing to Micrometer, because the
	 * management API has to answer whether or not export is enabled. Bridging it into gauges would put
	 * a second implementation of "what is heap" in the tree; Micrometer's binders are the standard one,
	 * are already on the classpath, and produce the per-pool breakdown a flat heap-used gauge cannot.
	 *
	 * <h3>Bound once, not on refresh</h3>
	 *
	 * Unlike commands, pools and the cache, these exist from JVM start - there is no later moment at
	 * which a heap appears. So this is called from {@link #bindMeters()} only, and {@link #refresh()}
	 * leaves it alone.
	 *
	 * <h3>What is deliberately NOT bound</h3>
	 *
	 * {@code JvmGcMetrics} is the obvious next one and is left out on purpose: it is {@code Closeable}
	 * and registers a GC notification listener, so binding it adds a lifecycle obligation to
	 * {@link #stop()} that nothing else here has, and a leak if that is ever missed. Same for
	 * {@code JvmHeapPressureMetrics}. Threads, class loading and file descriptors are simply out of
	 * this change's scope - each is a line to add once someone wants the series.
	 */
	private void bindJvmMetrics()
	{
		// heap and non-heap, per memory pool. Tags: area (heap|nonheap) and id (pool name) - both
		// bounded by the JVM's own fixed pool set, which is what the cardinality guard cares about.
		new io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics().bindTo(registry);

		// process.cpu.usage and system.cpu.usage, plus system.cpu.count and load average. Untagged.
		new io.micrometer.core.instrument.binder.system.ProcessorMetrics().bindTo(registry);

		// process.uptime and process.start.time - what explains a cache size or a heap that looks wrong
		// because the node restarted four minutes ago. Untagged.
		new io.micrometer.core.instrument.binder.system.UptimeMetrics().bindTo(registry);
	}

	private boolean cacheBound = false;

	/**
	 * L1/L2 hit ratio, eviction rate and index size - the numbers an operator actually alerts on, and
	 * the ones the resilience meters say nothing about. A page cache that has quietly stopped hitting
	 * looks perfectly healthy through circuit-breaker metrics: every origin call succeeds.
	 *
	 * Two different sources, deliberately:
	 * <ul>
	 * <li>the READ COUNTERS come from {@link FcCacheMetrics}, which counts them on the request path, so
	 *     they are exact and monotonic;</li>
	 * <li>the SIZES come from {@link CacheStats}, sampled at scrape time, because a size is a level and
	 *     counting every insert and eviction to track one would cost more than reading it.</li>
	 * </ul>
	 *
	 * Sizes are bound once the cache processor exists, and only for the tiers it actually tracks: a
	 * processor with no disk tier gets no index series rather than a gauge reading a flat zero, which
	 * is a line somebody would eventually alert on.
	 */
	private synchronized void bindCacheMetrics()
	{
		// The read counters do not depend on a cache processor existing, so they are always registered -
		// a zero here means "no reads yet", which is true.
		if (!cacheReadsBound)
		{
			cacheReadsBound = true;
			for (final FcCacheMetrics.Outcome outcome : FcCacheMetrics.Outcome.values())
				FunctionCounter.builder("cache.reads", outcome, o -> FcCacheMetrics.count(o))
						.description("Cache reads by outcome, since JVM start")
						.tags(Tags.of("result", outcome.getResult(), "tier", outcome.getTier()))
						.register(registry);
		}

		if (cacheBound)
			return;

		// existingInstance(), not getInstance(): a scrape must not be what starts the cache. See
		// CacheManager.existingInstance().
		CacheProcessor processor = CacheManager.existingInstance();
		if (null == processor)
			return;

		CacheStats stats = processor.getCacheStats();
		cacheBound = true;

		if (CacheStats.UNKNOWN != stats.getL1Entries())
			cacheGauge("cache.entries", "Entries currently cached", Tags.of("tier", "L1"),
					s -> s.getL1Entries());

		if (CacheStats.UNKNOWN != stats.getL1Evictions())
			FunctionCounter.builder("cache.evictions", processor, p -> p.getCacheStats().getL1Evictions())
					.description("Entries evicted from the in-memory tier, since JVM start")
					.tags(Tags.of("tier", "L1"))
					.register(registry);

		// Content bytes, NOT the tier's retained heap - the meter name says "content" for that reason.
		if (CacheStats.UNKNOWN != stats.getL1ContentBytes())
			cacheGauge("cache.content.bytes", "Bytes of response content held in the in-memory tier",
					Tags.of("tier", "L1"), s -> s.getL1ContentBytes());

		if (CacheStats.UNKNOWN != stats.getL2Entries())
			cacheGauge("cache.entries", "Entries currently cached", Tags.of("tier", "L2"),
					s -> s.getL2Entries());

		if (CacheStats.UNKNOWN != stats.getL2DiskBytes())
			cacheGauge("cache.disk.bytes", "Bytes the on-disk tier occupies", Tags.of("tier", "L2"),
					s -> s.getL2DiskBytes());
	}

	private boolean cacheReadsBound = false;

	/**
	 * Each gauge re-reads through {@link CacheManager#existingInstance()} rather than closing over the
	 * processor, so a cache reload that swaps the instance does not leave the series reporting the old
	 * one forever.
	 */
	private void cacheGauge(String name, String description, Tags tags,
			final java.util.function.ToLongFunction<CacheStats> read)
	{
		Gauge.builder(name, () -> {
					CacheProcessor current = CacheManager.existingInstance();
					return (null == current) ? Double.valueOf(Double.NaN)
							: Double.valueOf(read.applyAsLong(current.getCacheStats()));
				})
				.description(description)
				.tags(tags)
				.register(registry);
	}

	/**
	 * Meters are registered lazily, per command, because a command's metrics object does not exist until
	 * it first executes. Re-run on each scrape so a command that starts serving later still appears.
	 */
	private void bindCommandMetrics()
	{
		for (FcCommandMetrics metrics : FcCommandMetrics.all())
			bindCommand(metrics);
	}

	private final Map<String, Boolean> boundCommands = new HashMap<String, Boolean>();
	private final Map<String, Boolean> boundPools = new HashMap<String, Boolean>();

	private synchronized void bindCommand(final FcCommandMetrics metrics)
	{
		if (Boolean.TRUE.equals(boundCommands.get(metrics.getCommandKey())))
			return;
		boundCommands.put(metrics.getCommandKey(), Boolean.TRUE);

		Tags commandTag = Tags.of("command", metrics.getCommandKey());

		// FunctionCounter, not Gauge, even though both would read the same monotonic number. Prometheus
		// treats a counter's drop to zero as a process restart and a gauge's as a real decrease - so as a
		// gauge, every restart would show up as a large negative rate() instead of a reset. This is also
		// what gets it the conventional _total suffix and the counter type in the exposition.
		for (final FcEventType event : FcEventType.values())
			FunctionCounter.builder("command.events", metrics, m -> m.getTotalCount(event))
					.description("Command executions by outcome, since JVM start")
					.tags(commandTag.and("event", event.name().toLowerCase().replace('_', '-')))
					.register(registry);

		Gauge.builder("command.concurrent.executions", metrics, m -> m.getCurrentConcurrentExecutionCount())
				.description("Commands executing right now")
				.tags(commandTag)
				.strongReference(true)
				.register(registry);

		// Seven latency gauges, ONE merge of the rolling histogram ring between them. Micrometer calls
		// each gauge's lambda separately, so reading them straight off the metrics object meant seven
		// full merges per command per scrape - each allocating a ~10k-counter Histogram, and six of them
		// also building a nine-entry map only to pull one value out of it.
		final LatencySnapshotCache latency = new LatencySnapshotCache(metrics);

		Gauge.builder("command.latency.seconds", latency, c -> c.get().getMean() / 1000.0)
				.description("Mean command latency over the rolling window")
				.tags(commandTag.and("quantile", "mean"))
				.strongReference(true)
				.register(registry);

		for (final String percentile : new String[] { "50", "90", "95", "99", "99.5", "100" })
			Gauge.builder("command.latency.seconds", latency,
							c -> value(c.get().getPercentiles().get(percentile)) / 1000.0)
					.description("Command latency percentile over the rolling window")
					.tags(commandTag.and("quantile", percentile))
					.strongReference(true)
					.register(registry);
	}

	/**
	 * Holds one command's latency snapshot for long enough that the seven gauges of a single scrape
	 * share it.
	 *
	 * The TTL exists only to span a scrape, not to smooth the data: it is far shorter than any sane
	 * scrape interval, so consecutive scrapes always see a fresh merge. The lambdas Micrometer holds
	 * reference this object, which is why the gauges are registered against it - with
	 * strongReference(true), as before, so it is not collected out from under the registry.
	 *
	 * Racy by construction: two threads scraping at once may both merge, and the second overwrites the
	 * first. The cost of that is one redundant merge, and the numbers are equally valid either way.
	 */
	private static final class LatencySnapshotCache {

		/** Long enough to cover one scrape's seven reads, far shorter than any scrape interval. */
		private static final long TTL_NANOS = 1_000_000_000L; // 1s

		private final FcCommandMetrics metrics;
		private volatile FcCommandMetrics.LatencySnapshot snapshot;
		private volatile long takenNanos;

		LatencySnapshotCache(FcCommandMetrics metrics) {
			this.metrics = metrics;
		}

		FcCommandMetrics.LatencySnapshot get() {
			FcCommandMetrics.LatencySnapshot current = snapshot;
			long now = System.nanoTime();
			if (null == current || TTL_NANOS < now - takenNanos)
			{
				current = metrics.latencySnapshot();
				snapshot = current;
				takenNanos = now;
			}
			return current;
		}
	}

	// ---- guard rules ---------------------------------------------------------

	private final Map<String, Boolean> boundGuardRules = new HashMap<String, Boolean>();
	private final Map<String, Boolean> boundRateLimitBuckets = new HashMap<String, Boolean>();
	private final Map<String, Boolean> boundHoldRules = new HashMap<String, Boolean>();
	private final Map<String, Boolean> boundPaceRules = new HashMap<String, Boolean>();
	private final Map<String, Boolean> boundPaceBuckets = new HashMap<String, Boolean>();
	private boolean boundHeld;
	private boolean boundGuardTraffic;
	private boolean boundTlsFingerprint;
	private final Map<String, Boolean> boundVisitorTypes = new HashMap<String, Boolean>();

	private final Map<String, Boolean> boundManagementSeries = new HashMap<String, Boolean>();

	private boolean combineBound = false;

	/**
	 * Combine-and-reduce: batches, members and envelope errors.
	 *
	 * <h3>The number these exist for</h3>
	 *
	 * <pre>
	 * rate(frontcache_include_combine_members_total{result="combined"}[5m])
	 *   / rate(frontcache_include_combine_batches_total{result="ok"}[5m])
	 * </pre>
	 *
	 * Average fragments per origin request - the feature's entire claim, and a number nothing else in
	 * the process can produce. The command metrics count origin calls but not how many fragments each
	 * carried; the cache metrics count hits, and a batch IS the miss path.
	 *
	 * <h3>What to alert on</h3>
	 *
	 * {@code frontcache_include_combine_errors_total}. Every value of its {@code kind} label is an
	 * origin that claims to implement the contract and does not, and there is no other signal for it:
	 * the page still renders, out of fallbacks, and every other meter reads healthy.
	 * {@code batches_total{result="unsupported"}} is the softer version - an origin with the markup but
	 * not the handler - which costs one wasted request per group per memo window and otherwise hides.
	 *
	 * <h3>Bound unconditionally</h3>
	 *
	 * Like the cache read counters and unlike the cache SIZE gauges, these need no cache processor and
	 * no engine: a zero means "no combining yet", which is true and is itself worth being able to see
	 * on a node whose markup was supposed to have been switched over.
	 */
	private synchronized void bindCombineMetrics()
	{
		if (combineBound)
			return;
		combineBound = true;

		for (final FcCombineMetrics.Batch outcome : FcCombineMetrics.Batch.values())
			FunctionCounter.builder("include.combine.batches", outcome, o -> FcCombineMetrics.count(o))
					.description("Combined origin calls by outcome, since JVM start")
					.tags(Tags.of("result", outcome.getResult()))
					.register(registry);

		for (final FcCombineMetrics.Member outcome : FcCombineMetrics.Member.values())
			FunctionCounter.builder("include.combine.members", outcome, o -> FcCombineMetrics.count(o))
					.description("Combinable includes by how they were resolved, since JVM start")
					.tags(Tags.of("result", outcome.getResult()))
					.register(registry);

		for (final FcCombineMetrics.Error kind : FcCombineMetrics.Error.values())
			FunctionCounter.builder("include.combine.errors", kind, k -> FcCombineMetrics.count(k))
					.description("Combine envelopes rejected as malformed, since JVM start - an origin bug")
					.tags(Tags.of("kind", kind.getKind()))
					.register(registry);
	}

	/**
	 * What the guard pipeline rejected, redirected, exempted or would have caught.
	 *
	 * Until now these counts existed only behind {@code get-guard-rules}, i.e. reachable by the console
	 * and by nothing else. They answer the questions an operator asks of a guard rule - is it firing at
	 * all, is a new dry-run rule about to refuse real visitors, did the rate limit start biting after a
	 * traffic change - and none of those should require opening a web UI to see.
	 *
	 * <h3>One counter per rule, with the outcome as a fixed label</h3>
	 *
	 * A rule has one action and one dry-run flag, both decided at load time, so its outcome never varies
	 * per request: the single hit counter plus a constant {@code result} label is the whole truth. The
	 * label vocabulary is the log's, not a new one - {@code rejected} / {@code redirected} / {@code
	 * dry-run} are exactly the dispositions written to frontcache-failed-requests.log, so a Grafana panel
	 * and a Kibana panel name the same thing the same way. {@code allowed} is the one addition, for
	 * exemption rules, which are never logged but are worth counting: an {@code allow} rule with no hits
	 * is dead config sitting in front of the rules that matter.
	 *
	 * <h3>Read by name, not by reference</h3>
	 *
	 * {@code reload-guard-rules} builds new GuardRule objects and resets their counters, so a meter
	 * closing over a rule instance would silently freeze at the pre-reload value. Each counter therefore
	 * looks its rule up by name on every read - the same reason {@link #cacheGauge} re-reads through
	 * {@code CacheManager.existingInstance()}. The reset that a reload causes is real and is reported as
	 * one: these are counters, and Prometheus already understands a counter going backwards as a reset.
	 */
	/**
	 * Per plugin: its state, its errors and the events its listeners dropped - {@code frontcache_plugin_*}. Plugins
	 * are found once per process, so the set is fixed by the time this runs; each meter reads the plugin's stats at
	 * scrape time. A node without plugins exports none of these series.
	 */
	private void bindPluginMetrics()
	{
		for (String id : FrontcachePlugins.loadedIds())
		{
			Tags tags = Tags.of("plugin", id);
			Gauge.builder("plugin.state", id, p -> pluginStarted(p))
					.description("1 while the plugin is started, 0 when it failed, was refused, is stopped or is degraded (a list it"
							+ " writes cannot be written, or it reports that it is not doing its job)")
					.tags(tags)
					.register(registry);
			FunctionCounter.builder("plugin.errors", id, p -> pluginStat(p, org.frontcache.io.PluginStats::getErrors))
					.description("Exceptions a plugin threw into the node - start, stop, its listeners, its contributions")
					.tags(tags)
					.register(registry);
			FunctionCounter.builder("plugin.events.dropped", id,
					p -> pluginStat(p, org.frontcache.io.PluginStats::getEventsDropped))
					.description("Events a plugin's listeners did not receive because their queue was full")
					.tags(tags)
					.register(registry);

			org.frontcache.io.PluginStats declared = FrontcachePlugins.stats(id);
			if (null != declared && declared.getKinds().contains("decide"))
				bindDecideMetrics(id, tags);
			if (null == declared || !declared.getKinds().contains("serve"))
				continue;
			FunctionCounter.builder("plugin.serve.requests", id, p -> pluginStat(p, org.frontcache.io.PluginStats::getServed))
					.description("Requests to /fc-x/<plugin>/ - answered by the plugin, refused before it (over its"
							+ " concurrency cap or body limit), or failed by it")
					.tags(tags.and("outcome", "served"))
					.register(registry);
			FunctionCounter.builder("plugin.serve.requests", id,
					p -> pluginStat(p, org.frontcache.io.PluginStats::getServeRefused))
					.description("Requests to /fc-x/<plugin>/ - answered by the plugin, refused before it (over its"
							+ " concurrency cap or body limit), or failed by it")
					.tags(tags.and("outcome", "refused"))
					.register(registry);
			FunctionCounter.builder("plugin.serve.requests", id,
					p -> pluginStat(p, org.frontcache.io.PluginStats::getServeFailed))
					.description("Requests to /fc-x/<plugin>/ - answered by the plugin, refused before it (over its"
							+ " concurrency cap or body limit), or failed by it")
					.tags(tags.and("outcome", "failed"))
					.register(registry);
		}
	}

	/**
	 * A {@code decide} plugin's predicates - their calls, the calls that threw, the p99 of the last minute judged
	 * against its budget, and whether it is switched off for going over it ({@code frontcache_plugin_decide_*}).
	 */
	private void bindDecideMetrics(String id, Tags tags)
	{
		FunctionCounter.builder("plugin.decide.calls", id, p -> pluginStat(p, org.frontcache.io.PluginStats::getDecideCalls))
				.description("Calls into a plugin's ext: predicates, on the request thread")
				.tags(tags)
				.register(registry);
		FunctionCounter.builder("plugin.decide.errors", id, p -> pluginStat(p, org.frontcache.io.PluginStats::getDecideErrors))
				.description("Calls into a plugin's ext: predicates that threw - the rule did not match")
				.tags(tags)
				.register(registry);
		FunctionCounter.builder("plugin.decide.switched.off", id,
				p -> pluginStat(p, org.frontcache.io.PluginStats::getDecideSwitchedOff))
				.description("Times a plugin was switched off for going over its decide budget or throwing")
				.tags(tags)
				.register(registry);
		Gauge.builder("plugin.decide.p99", id, p -> {
					org.frontcache.io.PluginStats stats = FrontcachePlugins.stats(p);
					return (null == stats || 0 > stats.getDecideP99Micros()) ? Double.NaN : stats.getDecideP99Micros() / 1e6;
				})
				.description("The p99 of a plugin's ext: predicates over the last minute judged, against its decide budget")
				.baseUnit("seconds")
				.tags(tags)
				.register(registry);
		Gauge.builder("plugin.decide.over.budget", id, p -> {
					org.frontcache.io.PluginStats stats = FrontcachePlugins.stats(p);
					return (null != stats && org.frontcache.io.PluginStats.DECIDE_OVER_BUDGET.equals(stats.getDecideState())) ? 1 : 0;
				})
				.description("1 while a plugin is switched off for going over its decide budget - the rules naming its"
						+ " predicates do not match")
				.tags(tags)
				.register(registry);
	}

	private static double pluginStarted(String id) {
		org.frontcache.io.PluginStats stats = FrontcachePlugins.stats(id);
		return (null != stats && "started".equals(stats.getState())) ? 1 : 0;
	}

	private static double pluginStat(String id, java.util.function.ToLongFunction<org.frontcache.io.PluginStats> stat) {
		org.frontcache.io.PluginStats stats = FrontcachePlugins.stats(id);
		return (null == stats) ? 0 : stat.applyAsLong(stats);
	}

	private synchronized void bindGuardMetrics()
	{
		// existingInstance(), not getFrontCache(): a scrape must not be what starts the node. Early in
		// startup this is legitimately null - the engine calls start() from its own constructor - and the
		// rules are picked up by the next refresh(), like commands and pools.
		FrontCacheEngine engine = FrontCacheEngine.existingInstance();
		if (null == engine)
			return;

		bindGuardTraffic();

		GuardRuleEngine guards = engine.getGuardRuleEngine();
		if (null != guards)
			for (GuardRule rule : guards.getRules())
			{
				final String name = rule.getName();
				String key = name + "|" + resultOf(rule);

				if (Boolean.TRUE.equals(boundGuardRules.get(key)))
					continue;
				boundGuardRules.put(key, Boolean.TRUE);

				FunctionCounter.builder("guard.actions", name, n -> guardHits(n))
						.description("Requests matched by a guard rule, since the rules were last loaded")
						.tags(Tags.of("name", name, "result", resultOf(rule)))
						.register(registry);
			}

		if (null != guards)
			for (GuardRule rule : guards.getRules())
			{
				if (rule.getAction().holdsRequests())
					bindHoldMetrics(rule.getName());
				if (GuardAction.Type.PACE == rule.getAction().getType())
					bindPaceMetrics(rule.getName());
			}

		for (org.frontcache.guard.ratelimit.PaceSchedule schedule : org.frontcache.guard.ratelimit.GuardPaceRegistry.getSchedules())
		{
			final String bucket = schedule.getBucket();
			if (Boolean.TRUE.equals(boundPaceBuckets.get(bucket)))
				continue;
			boundPaceBuckets.put(bucket, Boolean.TRUE);

			// the undersizing signal, as rate-limit takeovers are: an arriving address took the slot of another whose turn
			// was still ahead, and starts from its own arrival - front-cache.guard-rules.pace.slots is too small
			FunctionCounter.builder("guard.pace.takeovers", bucket, b -> paceTakeovers(b))
					.description("Pace slot takeovers - a rising rate means the slot array is undersized")
					.tags(Tags.of("name", bucket))
					.register(registry);
		}

		for (WindowLimiter limiter : GuardRateLimiterRegistry.getLimiters())
		{
			final String bucket = limiter.getBucket();

			if (Boolean.TRUE.equals(boundRateLimitBuckets.get(bucket)))
				continue;
			boundRateLimitBuckets.put(bucket, Boolean.TRUE);

			// The undersizing signal. A rate-limit bucket is a fixed slot array with no eviction, so two
			// addresses hashing to one slot make the arriving one take it over and start a fresh count.
			// That is deliberate and it fails safe - it can only under-count, never refuse a visitor
			// wrongly - but a takeover rate climbing with traffic means front-cache.guard-rules.rate-limit.slots
			// is too small for the address space actually being seen.
			FunctionCounter.builder("guard.ratelimit.takeovers", bucket, b -> rateLimitTakeovers(b))
					.description("Rate-limit slot takeovers - a rising rate means the slot array is undersized")
					.tags(Tags.of("name", bucket))
					.register(registry);
		}
	}

	/**
	 * A {@code delay:} rule's holds (2.15.0) - bound once a loaded rule holds anything, so a node without such a rule
	 * exports nothing new: {@code frontcache_guard_held} (parked now), {@code frontcache_guard_hold_seconds_total{name}}
	 * and {@code frontcache_guard_hold_skipped_total{name,reason}} (answered without the hold: a bound, a container that
	 * cannot hold, a client that hung up) - {@code name} is the rule's, as on {@code frontcache_guard_actions_total}. Read through {@code GuardHold.existingInstance()} - a scrape never builds it.
	 */
	/**
	 * {@code frontcache_guard_pace_refused_total{name}} (2.15.0): requests a {@code pace:} rule answered with its
	 * {@code else} because their turn was past max-wait - since the node started. A pace past a full hold bound is
	 * counted in {@code frontcache_guard_hold_skipped_total} instead.
	 */
	private void bindPaceMetrics(String rule)
	{
		if (Boolean.TRUE.equals(boundPaceRules.get(rule)))
			return;
		boundPaceRules.put(rule, Boolean.TRUE);

		FunctionCounter.builder("guard.pace.refused", rule, r -> org.frontcache.guard.ratelimit.GuardPaceRegistry.getRefused(r))
				.description("Requests a pace: guard rule refused because their turn was past max-wait")
				.tags(Tags.of("name", rule))
				.register(registry);
	}

	/** Takeovers of every schedule currently in a pace bucket of this name. */
	private static double paceTakeovers(String bucket)
	{
		long total = 0;
		for (org.frontcache.guard.ratelimit.PaceSchedule schedule : org.frontcache.guard.ratelimit.GuardPaceRegistry.getSchedules())
			if (bucket.equals(schedule.getBucket()))
				total += schedule.getTakeovers();
		return total;
	}

	/**
	 * {@code frontcache_guard_requests_total{outcome}}, {@code frontcache_guard_slowed_total} and
	 * {@code frontcache_guard_rule_errors_total} (2.15.0): the Guard card's counters ({@link GuardTraffic}), lifetime.
	 * The five outcomes ({@code passed}, {@code plugin}, {@code rejected}, {@code challenged}, {@code redirected}) add
	 * up to the top-level requests that reached the guard - the arrivals denominator
	 * {@code frontcache_guard_actions_total} lacks, so a Grafana panel can draw what the card draws. Bound once, with the engine's other guard series (none before an engine exists) and
	 * before the first request: each reads {@code GuardTraffic.existingInstance()} at scrape time and is 0 until a
	 * request reaches the guard.
	 */
	private void bindGuardTraffic()
	{
		if (boundGuardTraffic)
			return;
		boundGuardTraffic = true;

		for (final GuardTraffic.Count count : GuardTraffic.Count.values())
		{
			if (!count.isOutcome())
				continue;
			FunctionCounter.builder("guard.requests", count, c -> guardTraffic(c))
					.description("Top-level requests that reached the guard, by what became of them - the outcomes add up"
							+ " to arrivals")
					.tags(Tags.of("outcome", count.label()))
					.register(registry);
		}

		// not an outcome: a held reject is in rejected above AND here
		FunctionCounter.builder("guard.slowed", GuardTraffic.Count.SLOWED, c -> guardTraffic(c))
				.description("Top-level requests a guard rule held - delay:, a pace's turn or a held answer - whatever"
						+ " their answer; not an outcome")
				.register(registry);

		FunctionCounter.builder("guard.rule.errors", GuardTraffic.Count.RULE_ERROR, c -> guardTraffic(c))
				.description("Guard rule evaluations skipped for an error - a predicate that threw, or a plugin predicate"
						+ " with no answer (fail open)")
				.register(registry);
	}

	private static double guardTraffic(GuardTraffic.Count count)
	{
		GuardTraffic traffic = GuardTraffic.existingInstance();
		return (null == traffic) ? 0 : traffic.getTotal(count);
	}

	private void bindHoldMetrics(String rule)
	{
		if (!boundHeld)
		{
			boundHeld = true;
			Gauge.builder("guard.held", GuardHold.class, c -> {
						GuardHold hold = GuardHold.existingInstance();
						return (null == hold) ? 0 : hold.getHeld();
					})
					.description("Requests a delay: or pace: guard rule is holding now - parked, no thread each")
					.register(registry);
		}

		if (Boolean.TRUE.equals(boundHoldRules.get(rule)))
			return;
		boundHoldRules.put(rule, Boolean.TRUE);

		FunctionCounter.builder("guard.hold", rule, r -> {
					GuardHold hold = GuardHold.existingInstance();
					return (null == hold) ? 0 : hold.getHeldSeconds(r);
				})
				.description("Wall-clock time a delay: or pace: guard rule held requests")
				.baseUnit("seconds")
				.tags(Tags.of("name", rule))
				.register(registry);

		for (final GuardHold.Skip reason : GuardHold.Skip.values())
			FunctionCounter.builder("guard.hold.skipped", rule, r -> {
						GuardHold hold = GuardHold.existingInstance();
						return (null == hold) ? 0 : hold.getSkipped(r, reason);
					})
					.description("Requests a delay: guard rule answered without the hold - past a bound, in a container"
							+ " that cannot hold, or with the client gone")
					.tags(Tags.of("name", rule, "reason", reason.reason()))
					.register(registry);
	}

	/**
	 * {@code frontcache_management_requests_total{key, result}} (2.17.0): management calls - {@code /frontcache-io},
	 * {@code /fc-metrics}, the dashboard stream - by the key that made them and what the gate concluded
	 * ({@code allowed}, {@code denied-credential}, {@code denied-scope}). {@code key} is a keys file's name,
	 * {@code master} or {@code none}: at most {@code ManagementKeysFile.MAX_KEYS} + 2 at a time and
	 * {@code ManagementGate.MAX_SERIES} series ever - never the credential, never a caller-sent value. Bound as
	 * each series is first counted, so a node nobody manages exports none.
	 */
	private synchronized void bindManagementMetrics()
	{
		for (String series : org.frontcache.management.ManagementGate.series())
		{
			if (Boolean.TRUE.equals(boundManagementSeries.get(series)))
				continue;
			boundManagementSeries.put(series, Boolean.TRUE);

			int split = series.indexOf('\u0000');
			String key = series.substring(0, split);
			String result = series.substring(split + 1);
			FunctionCounter.builder("management.requests", series,
					s -> org.frontcache.management.ManagementGate.count(s))
					.description("Management calls by the key that made them and the gate's answer")
					.tags(Tags.of("key", key, "result", result))
					.register(registry);
		}
	}

	/**
	 * {@code frontcache_visitor_requests_total{type}}: top-level requests by visitor type (the leaf). One series per
	 * root and declared type the node runs - bound before its first request, so a type reads 0 rather than missing -
	 * and per type ever counted, so a type a reload removed keeps its monotonic series. Bounded by
	 * {@code VisitorTypes.MAX_DECLARED} + 2 at a time and {@code VisitorTypeRequests.MAX_NAMES} ever; never a
	 * client-sent value.
	 */
	private synchronized void bindVisitorTypeMetrics()
	{
		java.util.Set<String> names = new java.util.LinkedHashSet<String>();
		names.add(org.frontcache.core.FCHeaders.REQUEST_CLIENT_TYPE_BOT);
		names.add(org.frontcache.core.FCHeaders.REQUEST_CLIENT_TYPE_GUEST);
		names.addAll(org.frontcache.bots.VisitorTypes.active().declared().keySet());
		names.addAll(org.frontcache.bots.VisitorTypeRequests.names());

		for (String type : names)
		{
			if (Boolean.TRUE.equals(boundVisitorTypes.get(type)))
				continue;
			boundVisitorTypes.put(type, Boolean.TRUE);

			FunctionCounter.builder("visitor.requests", type, t -> org.frontcache.bots.VisitorTypeRequests.requests(t))
					.description("Top-level requests by visitor type - the type bots.conf decided, a declared type or bot / guest")
					.tags(Tags.of("type", type))
					.register(registry);
		}
	}

	/**
	 * {@code frontcache_tls_fingerprint_requests_total{state}} (2.16.0): top-level requests by what became of their TLS
	 * fingerprint - {@code present}, {@code absent}, {@code untrusted}, {@code malformed}. Bound only once the node reads
	 * a fingerprint ({@code front-cache.tls-fingerprint.header}), so a node without one exports exactly what it did;
	 * then lifetime, like the other request counters. {@code state} is a fixed set of four.
	 */
	private boolean boundIncludeMarker = false;

	/**
	 * Requests that said they were a Frontcache's ({@code x-frontcache-request-id}) with no proof of it (2.17.0,
	 * {@code IncludeMarker}) - served as a client's. A client probing for the guard bypass, or a chain whose nodes lack
	 * the edge token: either way something to look at.
	 */
	private synchronized void bindIncludeMarkerMetrics()
	{
		if (boundIncludeMarker)
			return;
		boundIncludeMarker = true;
		FunctionCounter.builder("forged.include", org.frontcache.core.IncludeMarker.class,
					c -> org.frontcache.core.IncludeMarker.forgedCount())
				.description("Requests carrying x-frontcache-request-id or x-frontcache-include-level with no edge token,"
						+ " node token or include proof - served as a client's, since JVM start")
				.register(registry);
	}

	private synchronized void bindTlsFingerprintMetrics()
	{
		if (boundTlsFingerprint || !org.frontcache.core.TlsFingerprint.getInstance().isConfigured())
			return;
		boundTlsFingerprint = true;

		for (final org.frontcache.core.TlsFingerprint.State state : org.frontcache.core.TlsFingerprint.State.values())
		{
			if (org.frontcache.core.TlsFingerprint.State.UNCONFIGURED == state)
				continue;
			FunctionCounter.builder("tls.fingerprint.requests", state, s -> org.frontcache.core.TlsFingerprint.count(s))
					.description("Top-level requests by what became of their TLS fingerprint - present (a JA4 from a"
							+ " trusted proxy), absent, untrusted (sent by a peer that is not a trusted proxy - dropped),"
							+ " malformed (dropped)")
					.tags(Tags.of("state", state.label()))
					.register(registry);
		}
	}

	/**
	 * Hits of every currently loaded rule with this name.
	 *
	 * Summed rather than first-match because nothing stops two rules sharing a name, and two meters with
	 * identical tags would be one meter in the registry - so the sum is the only reading that is not
	 * silently wrong. With unique names, which is the norm, it is the rule's own count.
	 *
	 * @return 0 when no rule of that name is loaded any more, which is what a deleted rule should read
	 */
	private static double guardHits(String name)
	{
		FrontCacheEngine engine = FrontCacheEngine.existingInstance();
		if (null == engine)
			return 0;

		GuardRuleEngine guards = engine.getGuardRuleEngine();
		if (null == guards)
			return 0;

		long hits = 0;
		for (GuardRule rule : guards.getRules())
			if (name.equals(rule.getName()))
				hits += rule.getHits();

		return hits;
	}

	private static double rateLimitTakeovers(String bucket)
	{
		for (WindowLimiter limiter : GuardRateLimiterRegistry.getLimiters())
			if (bucket.equals(limiter.getBucket()))
				return limiter.getTakeovers();

		return 0;
	}

	/**
	 * The rule's outcome as a label value, in the log's own vocabulary so a metric and a log line about
	 * the same rule agree on what happened.
	 */
	static String resultOf(GuardRule rule)
	{
		if (rule.isDryRun())
			return GuardAction.DISPOSITION_DRY_RUN;

		String disposition = rule.getAction().getDisposition();
		return (null != disposition) ? disposition : "allowed"; // an 'allow' rule writes no log line
	}

	private synchronized void bindThreadPools()
	{
		for (String poolKey : FcThreadPools.all())
		{
			if (Boolean.TRUE.equals(boundPools.get(poolKey)))
				continue;

			ThreadPoolExecutor pool = FcThreadPools.existing(poolKey);
			if (null == pool)
				continue;

			boundPools.put(poolKey, Boolean.TRUE);

			// Standard executor meters - queue size, active count, completed tasks, task duration.
			new ExecutorServiceMetrics(pool, poolKey, Tags.empty()).bindTo(registry);

			// Not covered by ExecutorServiceMetrics, and the number an operator actually alerts on:
			// rejections mean the node is shedding origin calls.
			FunctionCounter.builder("threadpool.rejections", poolKey, key -> FcThreadPools.rejectionCount(key))
					.description("Origin calls rejected because the pool was saturated, since JVM start")
					.tags(Tags.of("pool", poolKey))
					.register(registry);
		}
	}

	/**
	 * Picks up commands and pools that started serving after the exporter did. Called from the scrape
	 * endpoint and before an OTLP push, so a series never goes missing just because of startup order.
	 */
	public static void refresh()
	{
		FcMetricsExport local = instance;
		if (null == local)
			return;

		local.bindCommandMetrics();
		local.bindThreadPools();
		local.bindCacheMetrics();
		local.bindGuardMetrics();
		local.bindVisitorTypeMetrics();
		local.bindTlsFingerprintMetrics();
		local.bindManagementMetrics();
	}

	// ---- config -------------------------------------------------------------

	private static OtlpConfig otlpConfig()
	{
		final String url = FCConfig.getProperty(OTLP_URL_KEY, "");
		final Duration step = parseStep(FCConfig.getProperty(OTLP_STEP_KEY, "60s"));
		final Map<String, String> headers = parseHeaders(FCConfig.getProperty(OTLP_HEADERS_KEY, ""));

		return new OtlpConfig() {
			@Override
			public String get(String key)
			{
				return null; // everything comes from the overrides below
			}

			@Override
			public String url()
			{
				return url;
			}

			@Override
			public Duration step()
			{
				return step;
			}

			@Override
			public Map<String, String> headers()
			{
				return headers;
			}
		};
	}

	static Duration parseStep(String value)
	{
		String trimmed = (null == value) ? "" : value.trim();
		try {
			if (trimmed.endsWith("ms"))
				return Duration.ofMillis(Long.parseLong(trimmed.substring(0, trimmed.length() - 2).trim()));
			if (trimmed.endsWith("s"))
				return Duration.ofSeconds(Long.parseLong(trimmed.substring(0, trimmed.length() - 1).trim()));
			if (trimmed.endsWith("m"))
				return Duration.ofMinutes(Long.parseLong(trimmed.substring(0, trimmed.length() - 1).trim()));
			return Duration.ofSeconds(Long.parseLong(trimmed));
		} catch (RuntimeException e) {
			logger.warn("Can't read " + OTLP_STEP_KEY + "=" + value + " - using 60s");
			return Duration.ofSeconds(60);
		}
	}

	/**
	 * {@code header1=value1,header2=value2}. Values are usually collector auth tokens, so they are never
	 * logged - only the header names, and only at debug.
	 */
	static Map<String, String> parseHeaders(String value)
	{
		Map<String, String> headers = new HashMap<String, String>();
		if (isEmpty(value))
			return headers;

		for (String pair : value.split(","))
		{
			int eq = pair.indexOf('=');
			if (eq < 1)
				continue;

			headers.put(pair.substring(0, eq).trim(), pair.substring(eq + 1).trim());
		}

		if (!headers.isEmpty())
			logger.debug("OTLP headers configured: " + headers.keySet());

		return headers;
	}

	private static long value(Long boxed)
	{
		return (null == boxed) ? 0 : boxed.longValue();
	}

	private static boolean isEmpty(String value)
	{
		return null == value || 0 == value.trim().length();
	}
}
