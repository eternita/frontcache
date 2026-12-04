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

import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.frontcache.core.RequestContext;

/**
 * Result of running the guard pipeline for one request: either "carry on to FC_Total" or a
 * terminal action (reject / redirect) together with the rule that produced it.
 *
 * Dry-run rules that matched are carried alongside: they do not stop the request, but each one is
 * written to the failed-requests log so a new rule can be validated against real traffic before it
 * enforces anything.
 *
 * An {@code allow} rule that ended evaluation is carried too ({@link #getAllowRule}): it changes nothing about the
 * request, but the request log names it (see {@link #logSummary}).
 *
 * So are the slow-lane rules that matched ({@code delay:<d>} alone, 2.15.0, {@link #getDelayedMatches}): they answer
 * nothing, so evaluation went on past them, and the request is held for the longest delay among them - once - before
 * whatever the outcome is. A terminal answer is held for the longer of that and its own {@code delay:<d> => ...};
 * a challenge is never held ({@link #getHoldMillis}).
 *
 * A {@code pace:} rule that held a request for its turn is one of them too (2.15.0), named {@code <rule>:paced}; the
 * longest such wait is kept apart ({@link #getPaceRule}), because past a hold bound a paced request gets its pace's
 * {@code else} rather than being served at once - a pace that let the excess through when the node is full would reward
 * the concurrent client it is for.
 */
public class GuardOutcome {

	/** no rule matched - the request continues as usual */
	public static final GuardOutcome CONTINUE = new GuardOutcome(null, null, null, null, Collections.<GuardRule>emptyList(), null);

	/** what a matched rule is called in the request log's guard column - the failed-requests log's dispositions, and this */
	public static final String DISPOSITION_ALLOWED = "allowed";

	private final GuardRule rule;
	private final GuardAction action;    // what is done - the rule's own, or what a challenge rule fell back to
	private final String resolvedTarget; // redirect / challenge only: target with placeholders expanded
	private final String challengePlugin; // challenge only: the plugin whose page the visitor is sent to
	private final List<GuardRule> dryRunMatches;
	private final GuardRule allowRule;   // the allow rule that ended evaluation; null otherwise
	private final long holdMillis;       // how long the request is held: its answer (terminal), or before it is served; 0 - not
	private final GuardRule holdRule;    // the rule whose delay decided holdMillis; null when nothing is held
	private final List<GuardRule> delayedMatches; // the slow-lane rules that matched, in order
	private final List<GuardRule> passOrder;      // dry-run and slow-lane matches in evaluation order; null - dryRunMatches
	private final GuardRule paceRule;    // the pace that asked for the longest wait; null when no pace held the request
	private final long paceWaitMillis;
	private final Map<GuardRule, Long> dryRunHolds; // a dry-run pace's would-be wait; null when none

	private GuardOutcome(GuardRule rule, GuardAction action, String resolvedTarget, String challengePlugin,
			List<GuardRule> dryRunMatches, GuardRule allowRule) {
		this(rule, action, resolvedTarget, challengePlugin, dryRunMatches, allowRule, 0, null, null, null, null, 0, null);
	}

	private GuardOutcome(GuardRule rule, GuardAction action, String resolvedTarget, String challengePlugin,
			List<GuardRule> dryRunMatches, GuardRule allowRule, long holdMillis, GuardRule holdRule,
			List<GuardRule> delayedMatches, List<GuardRule> passOrder, GuardRule paceRule, long paceWaitMillis,
			Map<GuardRule, Long> dryRunHolds) {
		this.rule = rule;
		this.action = action;
		this.resolvedTarget = resolvedTarget;
		this.challengePlugin = challengePlugin;
		this.dryRunMatches = (null != dryRunMatches) ? dryRunMatches : Collections.<GuardRule>emptyList();
		this.allowRule = allowRule;
		this.holdMillis = holdMillis;
		this.holdRule = (0 < holdMillis) ? holdRule : null;
		this.delayedMatches = (null != delayedMatches) ? delayedMatches : Collections.<GuardRule>emptyList();
		this.passOrder = passOrder;
		this.paceRule = (0 < paceWaitMillis) ? paceRule : null;
		this.paceWaitMillis = (null != this.paceRule) ? paceWaitMillis : 0;
		this.dryRunHolds = dryRunHolds;
	}

	/**
	 * @param holdMillis how long to hold this terminal answer before it is sent ({@code delay:<d> => ...}); the
	 *                   engine may still answer at once, past a bound ({@code GuardHold})
	 * @return this outcome, held - or this one itself for 0
	 */
	public GuardOutcome holding(long holdMillis) {
		if (0 >= holdMillis || null == rule)
			return this;
		return new GuardOutcome(rule, action, resolvedTarget, challengePlugin, dryRunMatches, allowRule, holdMillis, rule,
				delayedMatches, passOrder, paceRule, paceWaitMillis, dryRunHolds);
	}

	/**
	 * The slow-lane rules that matched ({@code delay:<d>} alone): the request is held for {@code slowLaneMillis}, picked
	 * from the longest of their delays - unless this outcome's own hold is longer. A challenge rule's outcome drops
	 * them: a challenge is never held (nor its {@code else}), and a rule that did not act is not named in the log.
	 *
	 * @param delayed       the slow-lane rules that matched, in order
	 * @param passOrder     the dry-run and slow-lane rules that matched, in evaluation order - the log's guard column
	 * @param slowLaneRule  the one whose delay is {@code slowLaneMillis}
	 * @param slowLaneMillis the hold they ask for; 0 for a request that cannot be held (an include, a probe)
	 * @return this outcome with them, or this one itself when there are none
	 */
	public GuardOutcome passing(List<GuardRule> delayed, List<GuardRule> passOrder, GuardRule slowLaneRule,
			long slowLaneMillis) {
		return passing(delayed, passOrder, slowLaneRule, slowLaneMillis, null, 0, null);
	}

	/**
	 * As {@link #passing(List, List, GuardRule, long)}, with the pace rules among them (2.15.0).
	 *
	 * @param paceRule       the {@code pace:} rule that asked for the longest wait, or null - its {@code else} answers
	 *                       the request when a hold bound refuses to hold it
	 * @param paceWaitMillis that wait
	 * @param dryRunHolds    a dry-run pace's would-be wait, by rule - its log line's runtime; null when none
	 */
	public GuardOutcome passing(List<GuardRule> delayed, List<GuardRule> passOrder, GuardRule slowLaneRule,
			long slowLaneMillis, GuardRule paceRule, long paceWaitMillis, Map<GuardRule, Long> dryRunHolds) {
		boolean none = (null == delayed || delayed.isEmpty());
		if (none && null == dryRunHolds)
			return this;
		// a challenge rule's every answer - the page, its else, the 429 to a POST - is sent at once
		if (null != rule && GuardAction.Type.CHALLENGE == rule.getAction().getType())
			return (null == dryRunHolds) ? this : new GuardOutcome(rule, action, resolvedTarget, challengePlugin, dryRunMatches,
					allowRule, holdMillis, holdRule, delayedMatches, this.passOrder, null, 0, dryRunHolds);
		if (none)
			return new GuardOutcome(rule, action, resolvedTarget, challengePlugin, dryRunMatches, allowRule, holdMillis,
					holdRule, delayedMatches, this.passOrder, this.paceRule, this.paceWaitMillis, dryRunHolds);
		boolean longer = slowLaneMillis > holdMillis;
		return new GuardOutcome(rule, action, resolvedTarget, challengePlugin, dryRunMatches, allowRule,
				longer ? slowLaneMillis : holdMillis, longer ? slowLaneRule : holdRule, delayed, passOrder, paceRule,
				paceWaitMillis, dryRunHolds);
	}

	/**
	 * @return the {@code pace:} rule that held this request for the longest turn - whose {@code else} answers it when a
	 *         hold bound refuses to hold it; null when no pace held it
	 */
	public GuardRule getPaceRule() {
		return paceRule;
	}

	/** @return that pace's wait, in milliseconds - the Retry-After of its {@code else}; 0 without one */
	public long getPaceWaitMillis() {
		return paceWaitMillis;
	}

	/**
	 * @return the hold a dry-run rule would have applied to this request - its log line's runtime: a pace's wait for its
	 *         turn, else the rule's delay ({@link GuardRuleEngine#holdMillis}); 0 for none
	 */
	public long dryRunHoldMillis(GuardRule dryRun, RequestContext context) {
		if (null != dryRunHolds)
		{
			Long wait = dryRunHolds.get(dryRun);
			if (null != wait)
				return wait;
		}
		return GuardRuleEngine.holdMillis(dryRun.getAction(), context);
	}

	/**
	 * @return how long the request is to be held, in milliseconds - its answer, for a terminal outcome; the request
	 *         itself before it is served, otherwise (the slow lane); 0 - not held
	 */
	public long getHoldMillis() {
		return holdMillis;
	}

	/** @return the rule whose delay is {@link #getHoldMillis} - the one its metrics are counted on; null when not held */
	public GuardRule getHoldRule() {
		return holdRule;
	}

	/** @return the slow-lane rules ({@code delay:<d>} alone) that matched, in order; empty when none */
	public List<GuardRule> getDelayedMatches() {
		return delayedMatches;
	}

	public static GuardOutcome terminal(GuardRule rule, String resolvedTarget, List<GuardRule> dryRunMatches) {
		return new GuardOutcome(rule, rule.getAction(), resolvedTarget, null, dryRunMatches, null);
	}

	/**
	 * @param action what is done instead of the rule's own action - a challenge rule's {@code else}, or the 429 a
	 *               challenge answers a request it cannot redirect
	 */
	public static GuardOutcome terminal(GuardRule rule, GuardAction action, String resolvedTarget,
			List<GuardRule> dryRunMatches) {
		return new GuardOutcome(rule, action, resolvedTarget, null, dryRunMatches, null);
	}

	/** A challenge: a redirect to {@code challengePlugin}'s page, at {@code target}. */
	public static GuardOutcome challenge(GuardRule rule, String target, String challengePlugin,
			List<GuardRule> dryRunMatches) {
		return new GuardOutcome(rule, rule.getAction(), target, challengePlugin, dryRunMatches, null);
	}

	public static GuardOutcome cont(List<GuardRule> dryRunMatches) {
		if (null == dryRunMatches || dryRunMatches.isEmpty())
			return CONTINUE;

		return new GuardOutcome(null, null, null, null, dryRunMatches, null);
	}

	/** An {@code allow} rule matched: the request carries on, exempt from every rule after it. */
	public static GuardOutcome allowed(GuardRule allowRule, List<GuardRule> dryRunMatches) {
		return new GuardOutcome(null, null, null, null, dryRunMatches, allowRule);
	}

	public boolean isTerminal() {
		return null != rule;
	}

	public GuardRule getRule() {
		return rule;
	}

	/**
	 * @return what is done - the rule's action, except where a challenge rule fell back to its {@code else} action or
	 *         answered a non-GET with a 429; null for CONTINUE
	 */
	public GuardAction getAction() {
		return action;
	}

	/** @return the plugin a challenge sends the visitor to; null for every other outcome */
	public String getChallengePlugin() {
		return challengePlugin;
	}

	/**
	 * @return redirect target with placeholders expanded, or null for non-redirect outcomes
	 */
	public String getResolvedTarget() {
		return resolvedTarget;
	}

	public List<GuardRule> getDryRunMatches() {
		return dryRunMatches;
	}

	/** @return the {@code allow} rule that ended evaluation, or null */
	public GuardRule getAllowRule() {
		return allowRule;
	}

	/**
	 * The request log's guard column: every rule that matched, as {@code <rule>:<disposition>}, in evaluation order,
	 * comma separated - the dry-run and slow-lane matches, then the allow rule or the terminal rule.
	 * {@code presence-gate:dry-run}, {@code office:allowed}, {@code presence-gate:dry-run,listed:rejected},
	 * {@code slowed:delayed}, {@code slowed:delayed,listed:rejected}. The disposition of a terminal rule is
	 * what was done ({@link #getAction}), so a challenge that fell back to its {@code else} reads as that action, as it
	 * does on the failed-requests log.
	 *
	 * @return the column's value, or null when no rule matched (the shared {@link #CONTINUE} builds nothing)
	 */
	public String logSummary() {

		if (null == rule && null == allowRule && dryRunMatches.isEmpty() && delayedMatches.isEmpty())
			return null;

		StringBuilder sb = new StringBuilder();
		for (GuardRule passed : (null != passOrder) ? passOrder : dryRunMatches)
			append(sb, passed, !isDelayed(passed) ? GuardAction.DISPOSITION_DRY_RUN
					: GuardAction.Type.PACE == passed.getAction().getType() ? GuardAction.DISPOSITION_PACED
					: GuardAction.DISPOSITION_DELAYED);

		if (null != allowRule)
			append(sb, allowRule, DISPOSITION_ALLOWED);
		else if (null != rule)
			append(sb, rule, action.getDisposition());

		return sb.toString();
	}

	private boolean isDelayed(GuardRule passed) {
		for (GuardRule delayed : delayedMatches)
			if (delayed == passed)
				return true;
		return false;
	}

	private static void append(StringBuilder sb, GuardRule rule, String disposition) {

		if (0 < sb.length())
			sb.append(',');
		sb.append(rule.getLogName()).append(':').append(disposition);
	}

}
