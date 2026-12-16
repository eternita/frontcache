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

import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import org.frontcache.core.RequestContext;

/**
 * What the engine does with a request once the guard has evaluated it (2.15.0, taken out of
 * {@code FrontCacheEngine.processRequest} so it can be tested without an engine): answer it now, hold its answer,
 * hold it then serve it, or serve it now.
 *
 * <b>It is also the one place a request's Guard-card outcome is recorded</b> ({@link GuardTraffic}): each path out of
 * {@link #settle} records exactly one, where the request is settled - a held answer when it is decided, not when its
 * hold ends, since the card's rate is a rate of arrivals. A released slow-lane request never comes back here (the
 * engine serves it directly), so nothing is counted twice.
 */
public final class GuardStep {

	/** Writes a terminal outcome's answer: the engine's {@code applyGuardAction}. */
	@FunctionalInterface
	public interface Answer {
		/** @param heldMillis how long the answer was held before this call; 0 - answered at once */
		void answer(GuardOutcome outcome, long heldMillis);
	}

	private GuardStep() { }

	/**
	 * @param outcome     the guard's, for this request - its dry-run rules already logged by the caller
	 * @param hold        the node's parking lot - asked for only when something is to be held
	 * @param paceRefusal a pace's {@code else} for a paced request the node is too full to hold
	 *                    ({@link GuardRuleEngine#paceRefusal}); null when there is none
	 * @param answer      writes a terminal answer
	 * @return true - serve the request now; false - it is answered, or held (and answered or served on release)
	 */
	public static boolean settle(RequestContext context, GuardOutcome outcome, Supplier<GuardHold> hold,
			UnaryOperator<GuardOutcome> paceRefusal, Answer answer)
	{
		// not an outcome, it adds to nothing: the request is counted once, however many dry-run rules matched
		if (!outcome.getDryRunMatches().isEmpty())
			GuardTraffic.dryRun(context);

		if (outcome.isTerminal())
		{
			GuardTraffic.record(context, GuardTraffic.outcomeOf(outcome.getAction()));

			// delay:<d> => <answer>: parked without a thread, answered by GuardHold when its time is up - or now, past a
			// bound (never an allow)
			long holdMillis = outcome.getHoldMillis();
			if (0 < holdMillis && hold.get().park(context, outcome.getHoldRule().getName(), holdMillis,
					heldMillis -> {
						GuardTraffic.held(context, heldMillis);
						answer.answer(outcome, heldMillis);
					}))
			{
				// refused, and slowed: the card's Slowed is every request held, whatever its answer
				GuardTraffic.slowed(context);
				return false;
			}

			answer.answer(outcome, 0);
			return false;
		}

		// delay:<d> alone, the slow lane, and a pace's turn: parked without a thread, then dispatched again by GuardHold and
		// served by the engine - or served now, past a bound (the slow lane is a brake on cheap clients, not worth
		// refusing a person over). A pace past a full bound is its else instead: a pace that let the excess through when
		// the node is full would reward the concurrent client it is for.
		long slowLane = outcome.getHoldMillis();
		if (0 < slowLane)
		{
			GuardHold.Parking parking = hold.get().holdThenServe(context, outcome.getHoldRule().getName(), slowLane,
					heldMillis -> {
						context.setGuardHeldMillis(heldMillis);
						GuardTraffic.held(context, heldMillis);
					});
			if (GuardHold.Parking.PARKED == parking)
			{
				// let through - to Cache-Input (or a plugin's path) when it is released - and slowed
				GuardTraffic.record(context, GuardTraffic.passedOutcome(context));
				GuardTraffic.slowed(context);
				return false;
			}

			GuardOutcome refusal = (GuardHold.Parking.FULL == parking) ? paceRefusal.apply(outcome) : null;
			if (null != refusal)
			{
				context.setGuardSummary(GuardScores.withContributors(context, refusal.logSummary()));
				GuardTraffic.record(context, GuardTraffic.outcomeOf(refusal.getAction()));
				answer.answer(refusal, 0);
				return false;
			}
		}

		// no match, an allow, a pace within its rate, a slow lane the node could not hold - on to Cache-Input, or to a
		// plugin's path
		GuardTraffic.record(context, GuardTraffic.passedOutcome(context));
		return true;
	}
}
