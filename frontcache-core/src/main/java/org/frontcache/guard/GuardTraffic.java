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

import org.frontcache.core.FCHeaders;
import org.frontcache.core.RequestContext;
import org.frontcache.plugin.host.PluginEndpoints;
import org.frontcache.resilience.FcCommandKeys;
import org.frontcache.resilience.FcCommandMetrics;
import org.frontcache.resilience.FcResilienceConfig;
import org.frontcache.resilience.RollingCounters;

/**
 * What arrives at the guard and what becomes of it (2.15.0) - the counters behind the realtime monitor's Guard card
 * and {@code frontcache_guard_requests_total{outcome}}.
 *
 * <b>Not a command.</b> The guard has no breaker with a correct open state (open and failing open switches the guard
 * off under the load it exists for; failing closed refuses every visitor), its outcomes are not a command's events, and
 * a command key is a config and metrics contract. So these are counters of their own, on the ring commands use
 * ({@link RollingCounters}), rotated by the same scheduler, and the dashboard stream emits them as a frame of their own
 * type ({@code FrontcacheGuard}), never as a {@code HystrixCommand}.
 *
 * <b>What is counted</b>: top-level requests that reach the guard - {@code Input-Request}'s classification. Not a warm
 * request (it skips the guard), not an include (the node talking to itself: counting includes would stop the card's
 * rate matching client traffic), not a probe, and not a slow-lane request's second dispatch (it was counted when it was
 * decided, and runs no guard).
 *
 * <b>Each counted request is exactly one outcome</b> ({@link Count#isOutcome()}), recorded where the engine settles
 * it, so the five add up to arrivals - the card's rate. A held answer is counted when it is decided, not when its hold
 * ends: the rate is a rate of arrivals. {@link Count#SLOWED}, {@link Count#DRY_RUN} and {@link Count#RULE_ERROR} are
 * not outcomes and add to nothing.
 *
 * <b>{@link Count#PASSED} is what goes on to {@code Input-Request}</b>, and {@link Count#PLUGIN} what goes to a
 * plugin's path ({@code /fc-x/<id>/}), which never reaches it - on a node running the challenge plugin as many requests
 * as the site's own (fc-us, 2026-12-08: 493 {@code /fc-x/challenge/} against 496 site requests in a minute), which
 * made one "passed" read twice {@code Input-Request}. {@link Count#SLOWED} is every request held, whatever its answer:
 * a {@code delay:<d> => reject} is rejected AND slowed.
 */
public final class GuardTraffic {

	/** What is counted. The first five are outcomes: each counted request is exactly one of them. */
	public enum Count {
		/**
		 * Let through to the cache and the origin - {@code Input-Request}: no enforcing rule acted (no match, an allow, a
		 * pace within its rate, a slow lane the node could not hold), or held by {@code delay:<d>} alone or a pace's turn
		 * and then served. Counted when decided; a held one reaches {@code Input-Request} when it is released.
		 */
		PASSED("passed", true),
		/** Let through to a plugin's path, {@code /fc-x/<id>/} - the challenge page, its scripts, the presence beacon. */
		PLUGIN("plugin", true),
		/** A {@code reject:<status>} - held or not, and a pace's {@code else} that rejects. */
		REJECTED("rejected", true),
		/** A {@code challenge <provider>}. */
		CHALLENGED("challenged", true),
		/** A {@code redirect} - held or not. */
		REDIRECTED("redirected", true),
		/**
		 * Not an outcome: a request held - by {@code delay:<d>} alone or a pace's turn (then passed), or a held answer
		 * ({@code delay:<d> => <answer>}, then rejected, challenged or redirected). Counted when it is parked; a request
		 * a full node could not hold is not slowed.
		 */
		SLOWED("slowed", false),
		/** Not an outcome: a request one or more dry-run rules matched - what enforcing them would act on. */
		DRY_RUN("dry-run", false),
		/**
		 * Not an outcome: a rule evaluation that threw, or a plugin predicate with no answer (threw, unbound, switched
		 * off for going over its decide budget) - the rule was skipped (fail open). The guard's one real failure.
		 */
		RULE_ERROR("rule-error", false);

		private final String label;
		private final boolean outcome;

		Count(String label, boolean outcome) {
			this.label = label;
			this.outcome = outcome;
		}

		/** The {@code outcome} label of {@code frontcache_guard_requests_total}. */
		public String label() {
			return label;
		}

		public boolean isOutcome() {
			return outcome;
		}
	}

	private static volatile GuardTraffic instance;

	/** Whether the scheduler rotates {@link #instance} yet - registered once per JVM, however often a test resets it. */
	private static boolean rotating;

	private final RollingCounters<Count> counters;
	private final String group;

	private GuardTraffic(String group, int rollingStatsMs) {
		this.group = group;
		this.counters = new RollingCounters<Count>(Count.class, rollingStatsMs);
	}

	/**
	 * The node's counters, built at the first request that reaches the guard - with {@code Input-Request}'s window, so
	 * the two cards side by side share one.
	 */
	static GuardTraffic getInstance(RequestContext context)
	{
		GuardTraffic local = instance;
		if (null != local)
			return local;

		synchronized (GuardTraffic.class) {
			local = instance;
			if (null == local)
			{
				// null pool key: what FC_Total itself asks with, so the config this caches for the key is the same
				int window = FcResilienceConfig.getInstance().forCommand(FcCommandKeys.INPUT_REQUEST, null).getRollingStatsMs();
				local = new GuardTraffic(context.getDomain(), window);
				instance = local;
				if (!rotating)
				{
					rotating = true;
					FcCommandMetrics.addRotation(GuardTraffic::rotateCurrent);
				}
			}
		}
		return local;
	}

	/** @return the node's counters, or null before the first request reached the guard - never builds them */
	public static GuardTraffic existingInstance() {
		return instance;
	}

	/** Test seam: forgets the counters; the next counted request builds new ones, which the scheduler rotates. */
	static void reset() {
		instance = null;
	}

	/** Whether this request is one the card counts: top-level, not warm, not a probe. */
	static boolean counted(RequestContext context)
	{
		if (null == context || context.isGuardProbe() || context.isWarmRequest())
			return false;

		String type = context.getRequestType();
		// unset counts, as FC_Total.commandKeyFor does: an unknown request stays visible in the headline number
		return !(FCHeaders.COMPONENT_INCLUDE.equals(type) || FCHeaders.COMPONENT_ASYNC_INCLUDE.equals(type));
	}

	// ---- recording ----------------------------------------------------------

	/**
	 * The request's outcome - once per counted request, where the engine settles it. Ignores a request the card does not
	 * count.
	 */
	public static void record(RequestContext context, Count outcome)
	{
		if (!outcome.isOutcome())
			throw new IllegalArgumentException(outcome + " is not an outcome");
		if (counted(context))
			getInstance(context).counters.increment(outcome);
	}

	/**
	 * What a request the guard let through is: {@link Count#PLUGIN} for a plugin's path, which the engine hands to the
	 * plugin and never to {@code Input-Request}, else {@link Count#PASSED}.
	 */
	public static Count passedOutcome(RequestContext context) {
		return (null != context && PluginEndpoints.isReserved(context.getRequestURI())) ? Count.PLUGIN : Count.PASSED;
	}

	/** This request is held - parked by the slow lane, a pace's turn or a held answer. Not an outcome. */
	public static void slowed(RequestContext context)
	{
		if (counted(context))
			getInstance(context).counters.increment(Count.SLOWED);
	}

	/** One or more dry-run rules matched this request. Ignores a request the card does not count. */
	public static void dryRun(RequestContext context)
	{
		if (counted(context))
			getInstance(context).counters.increment(Count.DRY_RUN);
	}

	/**
	 * A rule was skipped for an error. Counted for every request but a probe - includes too: a failing rule is the
	 * guard's one real failure, wherever it fails.
	 */
	public static void ruleError(RequestContext context)
	{
		if (null != context && !context.isGuardProbe())
			getInstance(context).counters.increment(Count.RULE_ERROR);
	}

	/**
	 * How long a request was held - a slowed request or a held answer. The card's latency table, which is what an
	 * operator tunes {@code delay:} and {@code max-wait=} by. Ignores a request the card does not count.
	 */
	public static void held(RequestContext context, long heldMillis)
	{
		if (counted(context))
			getInstance(context).counters.recordLatency(heldMillis);
	}

	/**
	 * The outcome a terminal action is: a reject, a redirect or a challenge. A pace's {@code else} and a challenge's
	 * fallback arrive here as the action actually taken ({@link GuardOutcome#getAction()}).
	 */
	public static Count outcomeOf(GuardAction action)
	{
		switch (action.getType()) {
			case REDIRECT:  return Count.REDIRECTED;
			case CHALLENGE: return Count.CHALLENGED;
			case REJECT:    return Count.REJECTED;
			default:
				// ALLOW / DELAY / PACE are never terminal - a request they end with was let through
				return Count.PASSED;
		}
	}

	// ---- reading ------------------------------------------------------------

	public String getGroup() {
		return group;
	}

	/** The window, in milliseconds. */
	public int getRollingStatsMs() {
		return counters.getRollingStatsMs();
	}

	public long getRolling(Count count) {
		return counters.getRolling(count);
	}

	/** Monotonic since the counters were built - what Prometheus reads. */
	public long getTotal(Count count) {
		return counters.getTotal(count);
	}

	/** Arrivals in the window: the five outcomes, which add up. */
	public long getRollingArrivals()
	{
		long sum = 0;
		for (Count count : Count.values())
			if (count.isOutcome())
				sum += counters.getRolling(count);
		return sum;
	}

	/** Refused in the window: rejected, challenged and redirected. */
	public long getRollingRefused() {
		return counters.getRolling(Count.REJECTED) + counters.getRolling(Count.CHALLENGED)
				+ counters.getRolling(Count.REDIRECTED);
	}

	/** One merge of the hold-latency ring - see {@link RollingCounters#latencySnapshot()}. */
	public FcCommandMetrics.LatencySnapshot heldSnapshot() {
		return counters.latencySnapshot();
	}

	/** Advances the window by one bucket - the scheduler's, and a test's. */
	void rotate() {
		counters.rotate();
	}

	private static void rotateCurrent() {
		GuardTraffic local = instance;
		if (null != local)
			local.rotate();
	}
}
