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
import java.util.List;

import jakarta.servlet.http.HttpServletResponse;

import org.frontcache.core.RequestContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The counts a deferred ({@code count-if=}, {@code cost=origin-time}) {@code rate:} rule leaves on a request, and their
 * settling once it was served (2.16.0, ideas O2). A {@code cost=origin-time} rule adds the milliseconds the origin spent
 * on the request ({@link RequestContext#meterOriginTime}, summed over its own fetch and its includes), else 1. A deferred predicate {@link #register registers} one when it is tested - whether or not
 * the client is over, since a dry run or a rule that did not act still lets the request be served - and the engine
 * {@link #settle settles} them at the end of {@code FrontCacheEngine.serve}, the one place every request the guard let
 * through passes, in server and filter mode, held or not. Silent when broken:
 * <ul>
 * <li><b>Settled only from {@code serve}</b>: a response the guard wrote (a reject, a redirect, a challenge, a held
 *     answer) never reaches it, so a rule's own {@code reject:403} cannot feed {@code count-if=status:403} and extend
 *     itself.</li>
 * <li><b>A fallback settles nothing</b>: the origin failing is not the client's answer, nor its timeout the client's
 *     cost.</li>
 * <li><b>The origin time is read once, here, and the meter closed</b>: an async include or a soft refresh finishing
 *     later is never charged (and neither is metered in the first place - {@code FcCommand.isClientOriginCall}).</li>
 * <li><b>Settled in a {@code finally}</b>: a client hanging up after the headers is still counted. The status is read
 *     only when the request returned or its response was committed - otherwise it is the container's default 200.</li>
 * <li><b>One count per bucket per request</b>: an answer is one fact, and two rules sharing a bucket must not count it
 *     twice.</li>
 * <li><b>Taken from the context when settled</b>, so a request settles once; {@code RequestContext.copy} and
 *     {@code forInclude} drop it, so no include carries the page's counts.</li>
 * </ul>
 */
public final class OutcomeCounts {

	private static final Logger logger = LoggerFactory.getLogger(OutcomeCounts.class);

	/** One deferred rule's count, waiting for the answer. */
	static final class Pending {
		final RateLimitPredicate predicate;
		final WindowLimiter limiter;
		final long keyHash;

		Pending(RateLimitPredicate predicate, WindowLimiter limiter, long keyHash) {
			this.predicate = predicate;
			this.limiter = limiter;
			this.keyHash = keyHash;
		}
	}

	private OutcomeCounts() {
	}

	/** Leaves a count on the request - the first rule's per bucket. Called on the request thread, by the guard. */
	@SuppressWarnings("unchecked")
	static void register(RequestContext context, RateLimitPredicate predicate, WindowLimiter limiter, long keyHash)
	{
		List<Pending> pending = (List<Pending>) context.get(RequestContext.GUARD_PENDING_COUNTS);
		if (null == pending)
		{
			pending = new ArrayList<Pending>(2);
			context.put(RequestContext.GUARD_PENDING_COUNTS, pending);
		}
		else
		{
			for (Pending p : pending)
				if (p.limiter == limiter)
					return;
		}
		pending.add(new Pending(predicate, limiter, keyHash));

		// cost=origin-time: meter what this request costs the origin from now on - only for a request such a rule counts
		if (predicate.getSpec().isOriginTime())
			context.meterOriginTime();
	}

	/**
	 * Counts the answer of a served request in every bucket a deferred rule left a count for. Never throws.
	 *
	 * @param returned true when serving returned normally - the status is then read; otherwise only when the response
	 *                 was committed
	 */
	@SuppressWarnings("unchecked")
	public static void settle(RequestContext context, boolean returned)
	{
		try {
			List<Pending> pending = (List<Pending>) context.remove(RequestContext.GUARD_PENDING_COUNTS);
			if (null == pending || pending.isEmpty())
				return;

			if (context.isFallbackUsed())
				return;

			int status = -1;
			HttpServletResponse response = context.getResponse();
			if (null != response && (returned || response.isCommitted()))
				status = response.getStatus();

			boolean miss = context.isToplevelMiss();
			long originMillis = context.closeOriginTime(); // closed now: a fetch finishing later is not this answer's
			long now = WindowLimiter.nowMillis();

			for (Pending p : pending)
			{
				RateLimitSpec spec = p.predicate.getSpec();
				if (null != spec.getCountIf() && !spec.getCountIf().matches(status, miss))
					continue;
				long amount = spec.isOriginTime() ? originMillis : 1L; // a hit costs the origin nothing, and adds nothing
				if (p.limiter.add(p.keyHash, now, amount))
					p.predicate.crossed(context, p.limiter);
			}
		} catch (RuntimeException e) {
			// a count is never worth failing a request that was already served
			logger.debug("Deferred rate counts not settled: " + e);
		}
	}

}
