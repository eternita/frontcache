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

import org.frontcache.core.FCHeaders;
import org.frontcache.core.RequestContext;
import org.frontcache.guard.GuardPredicate;
import org.frontcache.guard.GuardScores;
import org.frontcache.plugin.host.CoreEvents;

/**
 * The {@code rate:} predicate - true when this request's client IP (or, with {@code key=prefix}, its network - 2.16.0,
 * {@link RateKey}) has already used up its budget for the current window.
 *
 * <b>This is the one guard predicate with a side effect</b>, and the pipeline assumes predicates
 * have none. Four consequences, each silent when it is wrong:
 *
 * <ol>
 * <li>It must be the LAST predicate of its rule, so the counter is fed only by requests the rest of
 *     the condition already matched. {@code GuardRuleParser} moves it there (the condition is an
 *     AND, so that is semantics-preserving) and refuses a rule holding two.</li>
 * <li>{@code !rate:} is refused at parse time - a negated counting predicate counts on the allowed
 *     path and then keeps evaluating.</li>
 * <li>A load-time probe context counts nothing. {@code GuardRuleEngine} calls
 *     {@code rule.matches(probe)} for redirect-loop detection and the exemption self-check, and
 *     those synthetic requests must not spend a real client's budget.</li>
 * <li>A dry-run rule DOES count. Dry-run is how a limit is sized before it enforces anything, so a
 *     dry-run rate rule that did not count would measure nothing.</li>
 * </ol>
 *
 * Counting also stops at {@code scope=toplevel} (the default): an include re-enters the engine
 * carrying the original visitor's address, so metering includes would spend a visitor's budget once
 * per fragment of the page they asked for.
 *
 * <b>A deferred rule</b> ({@code count-if=}, 2.16.0) counts nothing here: it reads its counter
 * ({@link WindowLimiter#peek}) and leaves a count on the request ({@link OutcomeCounts}), which the engine
 * settles once the request was served, by its answer. Its crossing event is fired then, after the response.
 *
 * <b>A score rule</b> ({@code cost=score:<name>}, 2.16.0, ideas O3) counts on arrival, adding the request's score
 * ({@code GuardScores}, the weights of the score rules above that matched) instead of 1
 * ({@link WindowLimiter#checkAndAddFlagged}); a request that scored nothing (or less) adds nothing and only reads
 * ({@link WindowLimiter#over}), so it is refused while its client is over and never writes a slot.
 */
public class RateLimitPredicate implements GuardPredicate {

	private final RateLimitSpec spec;
	private final boolean enabled;

	private volatile WindowLimiter limiter; // resolved when the rule parser binds the bucket name

	private volatile String ruleName; // the rule that bound it - named by the RateLimitExceeded event

	public RateLimitPredicate(RateLimitSpec spec) {
		this.spec = spec;
		this.enabled = GuardRateLimiterRegistry.isEnabled();
	}

	/**
	 * Resolves the bucket (defaulting to the rule name). Called by {@code GuardRuleParser} once the rule name is known -
	 * the predicate factory does not know it. Touches no limiter: a parse is also how a file is checked
	 * ({@code GuardRuleEngine.validate}, the console's Save, the portal), and a check that looked a bucket up in the
	 * process-wide registry would rebuild a live bucket whose limit, window or key the candidate file changes - the
	 * live rule then counting in an array nothing reports.
	 *
	 * @return an unbound predicate of the rule, which counts nothing until {@link #bindLimiter()}
	 */
	public RateLimitPredicate named(String ruleName)
	{
		RateLimitPredicate named = new RateLimitPredicate(spec.withDefaultBucket(ruleName));
		named.ruleName = ruleName;
		return named;
	}

	/**
	 * Binds the predicate to its bucket's limiter in the process-wide registry - the engine's, at load
	 * ({@code GuardRule.bindCounters}), and a test's. Idempotent.
	 *
	 * @throws org.frontcache.guard.GuardConfigException when the bucket cannot be allocated (max-total-slots)
	 * @throws IllegalStateException                     on a predicate the parser did not name
	 */
	public void bindLimiter()
	{
		if (null == ruleName)
			throw new IllegalStateException("a rate predicate is bound once its rule has named it: " + spec.getSource());
		this.limiter = GuardRateLimiterRegistry.limiter(spec);
	}

	/** @return true once bound to a limiter - an unbound predicate counts nothing */
	public boolean isBound() {
		return null != limiter;
	}

	public String getBucket() {
		return spec.getBucket();
	}

	/** @return the bucket's limiter once bound ({@link #bindLimiter}), else null - read by the {@code guard-lookup} action */
	public WindowLimiter getLimiter() {
		return limiter;
	}

	public RateLimitSpec getSpec() {
		return spec;
	}

	@Override
	public boolean test(RequestContext context)
	{
		if (!enabled)
			return false;

		WindowLimiter current = limiter;
		if (null == current)
			return false; // unbound (a predicate built outside the rule parser) - meter nothing

		// A synthetic probe is not traffic. This has to be checked here rather than by the engine's
		// countHits flag, which matches() never sees.
		if (context.isGuardProbe())
			return false;

		if (spec.isToplevelOnly() && !FCHeaders.COMPONENT_TOPLEVEL.equals(context.getRequestType()))
			return false;

		RateKey rateKey = spec.getKey();
		String key = rateKey.keyOf(context);
		if (null == key)
			return false; // address undecidable (recycled request, unparseable header) - fail open

		long keyHash = WindowLimiter.hash(spec.getBucket(), key);
		if (spec.isDeferred())
		{
			// counted by its answer, once served - even when over: a dry run, or a rule that does not act, still serves it
			OutcomeCounts.register(context, this, current, keyHash);
			long retryMillis = current.peek(keyHash, WindowLimiter.nowMillis());
			if (0 == retryMillis)
				return false;
			context.setGuardRetryAfterSeconds((int) Math.max(1, (retryMillis + 999) / 1000));
			return true;
		}

		long answer;
		String score = spec.getScore();
		if (null == score)
			answer = current.checkAndCountFlagged(keyHash, WindowLimiter.nowMillis());
		else
		{
			int amount = GuardScores.total(context, score);
			answer = (0 < amount) ? current.checkAndAddFlagged(keyHash, WindowLimiter.nowMillis(), amount)
					: current.over(keyHash, WindowLimiter.nowMillis());
		}
		long retryMillis = answer & ~WindowLimiter.FIRST_OVER_LIMIT;
		if (0 == retryMillis)
			return false;

		// once per client and window, on the request that crossed the limit - for an observing plugin only. The client
		// key is the ADDRESS whatever the rule counts by: the defense plugin bans it, the alerts plugin hashes it
		if (0 != (answer & WindowLimiter.FIRST_OVER_LIMIT))
			CoreEvents.rateLimitExceeded(context, current.getBucket(), ruleName, current.getLimit(),
					current.getWindowMillis(), context.getRateLimitKey(), rateKey.kind(), rateKey.networkOf(context),
					spec.countsKind());

		// carried to applyGuardAction, which turns it into Retry-After on the 429
		context.setGuardRetryAfterSeconds((int) Math.max(1, (retryMillis + 999) / 1000));
		return true;
	}

	/**
	 * A deferred rule's count took its client to the limit ({@link OutcomeCounts#settle}) - the event, once per client and
	 * window, as the arrival path fires it on the crossing request. After the response, as every event is.
	 */
	void crossed(RequestContext context, WindowLimiter counted)
	{
		RateKey rateKey = spec.getKey();
		CoreEvents.rateLimitExceeded(context, counted.getBucket(), ruleName, counted.getLimit(), counted.getWindowMillis(),
				context.getRateLimitKey(), rateKey.kind(), rateKey.networkOf(context), spec.countsKind());
	}

	@Override
	public String describe() {
		return spec.getSource();
	}

	/** {@code cost=score:<name>} reads the request's score: the parser keeps it below every rule adding to it. */
	@Override
	public String readsScore() {
		return spec.getScore();
	}

}
