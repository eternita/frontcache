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
import java.util.concurrent.atomic.LongAdder;

import org.frontcache.core.FCHeaders;
import org.frontcache.core.RequestContext;

/**
 * A guard rule: name | condition | action.
 *
 * The name is the rule's identity everywhere else - it is written to the failed-requests log as
 * the reason and becomes the metric in the Kibana "Frontcache Rejected Requests" dashboard.
 * Renaming a rule renames the metric.
 */
public class GuardRule {

	private final String name;
	private final String logName;
	private final List<GuardPredicate> predicates;
	private final List<String> readScores; // the scores the condition reads (score:), empty for most rules
	private final GuardAction action;
	private final boolean dryRun;
	private final boolean onErrorAllow;
	private final boolean trap;

	// hit count since start; in-memory only, reset on restart (by design)
	private final LongAdder hits = new LongAdder();

	// a challenge rule whose provider was found absent has said so - once per rule object, i.e. once per reload
	private final java.util.concurrent.atomic.AtomicBoolean unavailableReported = new java.util.concurrent.atomic.AtomicBoolean();

	public GuardRule(String name, List<GuardPredicate> predicates, GuardAction action, boolean dryRun) {
		this(name, predicates, action, dryRun, false);
	}

	/**
	 * @param onErrorAllow the rule says {@code on-error=allow}: an {@code allow} rule naming a plugin's predicate,
	 *                     whose author accepted that the exemption does not apply when the predicate has no answer
	 */
	public GuardRule(String name, List<GuardPredicate> predicates, GuardAction action, boolean dryRun, boolean onErrorAllow) {
		this(name, predicates, action, dryRun, onErrorAllow, false);
	}

	/**
	 * @param trap the rule says {@code trap}: a honeypot, whose hit identifies the client - it matches a client's
	 *             request only (never an {@code <fc:include>} re-entering the engine, which carries the visitor's
	 *             address but is the origin's page asking, not the visitor), and its log line records the address
	 *             this node resolved (see {@link #logReason})
	 */
	public GuardRule(String name, List<GuardPredicate> predicates, GuardAction action, boolean dryRun, boolean onErrorAllow,
			boolean trap) {
		this.name = name;
		this.logName = logNameOf(name);
		this.predicates = Collections.unmodifiableList(predicates);
		this.readScores = readScoresOf(predicates);
		this.action = action;
		this.dryRun = dryRun;
		this.onErrorAllow = onErrorAllow;
		this.trap = trap;
	}

	/**
	 * @return true when EVERY predicate holds (predicates are AND-ed, evaluation short-circuits) - and, for a trap, the
	 *         request is a client's
	 */
	public boolean matches(RequestContext context)
	{
		if (trap && !isClientRequest(context))
			return false;

		try {
			for (GuardPredicate predicate : predicates)
				if (!predicate.test(context))
					return false;
		} catch (PredicateUndecided e) {
			// a predicate had no answer: the rule does not match, negated or not - and for a plugin's, the Guard card
			// counts a rule error (GuardTraffic ignores a probe); a request with no value for it (no fingerprint) is none
			if (e.isError())
				GuardTraffic.ruleError(context);
			return false;
		}

		return true;
	}

	public String getName() {
		return name;
	}

	/**
	 * The name as the request log's guard column writes it ({@link GuardOutcome#logSummary}): a quoted,
	 * comma-separated list, so a {@code "}, a {@code ,}, a backslash or white space in a name is written as {@code _} -
	 * the one place the name is rewritten. A name is free text to the parser, and one such character would split or
	 * end the column on exactly the lines an operator greps for. Computed once, not per request.
	 */
	public String getLogName() {
		return logName;
	}

	/** @return true when {@link #getLogName} differs from the name - GuardRuleEngine WARNs about it at load */
	public boolean isLogNameRewritten() {
		return !logName.equals(name);
	}

	static String logNameOf(String name)
	{
		StringBuilder sb = null;
		for (int i = 0; i < name.length(); i++)
		{
			char c = name.charAt(i);
			if ('"' == c || ',' == c || '\\' == c || Character.isWhitespace(c) || Character.isISOControl(c))
			{
				if (null == sb)
					sb = new StringBuilder(name);
				sb.setCharAt(i, '_');
			}
		}
		return (null != sb) ? sb.toString() : name;
	}

	public List<GuardPredicate> getPredicates() {
		return predicates;
	}

	/** @return the scores this rule's condition reads ({@code score:<name>>=<n>}, ideas O3), in order; empty for most rules */
	public List<String> getReadScores() {
		return readScores;
	}

	private static List<String> readScoresOf(List<GuardPredicate> predicates)
	{
		List<String> read = null;
		for (GuardPredicate predicate : predicates)
		{
			String name = predicate.readsScore();
			if (null == name)
				continue;
			if (null == read)
				read = new java.util.ArrayList<String>(2);
			if (!read.contains(name))
				read.add(name);
		}
		return (null == read) ? Collections.<String>emptyList() : Collections.unmodifiableList(read);
	}

	/**
	 * Binds the rule's counters to the process-wide registries - its {@code rate:} bucket's limiter and its
	 * {@code pace:} bucket's schedule. The engine's, at load, for a rule it is about to run; never the parser's, because
	 * a parse is also a check of a candidate file ({@code GuardRuleEngine.validate}, the console's Save, the portal),
	 * and binding would rebuild a live bucket that file changes. Until bound a rule counts nothing. Idempotent.
	 *
	 * @throws GuardConfigException when a bucket cannot be allocated (max-total-slots) - the rule is skipped
	 */
	public void bindCounters()
	{
		for (GuardPredicate predicate : predicates)
			if (predicate instanceof org.frontcache.guard.ratelimit.RateLimitPredicate)
				((org.frontcache.guard.ratelimit.RateLimitPredicate) predicate).bindLimiter();
		action.bindPaceSchedule();
	}

	public GuardAction getAction() {
		return action;
	}

	public boolean isDryRun() {
		return dryRun;
	}

	/** {@code | on-error=allow} - see the constructor. */
	public boolean isOnErrorAllow() {
		return onErrorAllow;
	}

	/** {@code | trap} - see the constructor. */
	public boolean isTrap() {
		return trap;
	}

	/**
	 * A client's request: top-level. A request with no type is a load-time probe (the exemption warnings, the redirect
	 * loop check), which must see a trap rule as it would see any other.
	 */
	private static boolean isClientRequest(RequestContext context)
	{
		String requestType = context.getRequestType();
		return null == requestType || FCHeaders.COMPONENT_TOPLEVEL.equals(requestType);
	}

	/**
	 * The reason column of this rule's guard log line: the rule name ({@code <rule>:dry-run} for a dry-run match), and
	 * the client address this node resolved as {@code <rule>#<address>} - for a rate-limit rule that refused the
	 * request, and for a trap, acted on or dry-run.
	 *
	 * The address is the one the limiter counts and a {@code client-ip:} rule matches: a forwarding header is read
	 * only from a configured trusted proxy. The log's own client-IP column is best effort - the first forwarding
	 * header, whoever wrote it - so the two CAN disagree, and for the two kinds of rule whose whole point is WHICH
	 * client, the log records the one the node would act on. "Which address was counted?" is the first question
	 * anyone debugging a 429 asks; "who fell into the trap?" is the only question a trap answers, and an address a
	 * scanner can write itself would let it frame anyone. A rate rule's dry-run line keeps the plain reason it always
	 * had.
	 *
	 * A rule reading scores (ideas O3) adds each one's total after that: {@code pair#score:suspicion=4},
	 * {@code heavy#203.0.113.8#score:suspicion=12} - what was seen, beside who it was seen from.
	 */
	public String logReason(RequestContext context, boolean dryRunMatch)
	{
		String reason = dryRunMatch ? name + ":dry-run" : name;
		boolean withAddress = trap || (!dryRunMatch && 0 < context.getGuardRetryAfterSeconds());
		if (withAddress)
		{
			String address = context.getRateLimitKey();
			if (null != address)
				reason = reason + "#" + address;
		}
		return reason + GuardScores.reasonSuffix(context, this);
	}

	public long getHits() {
		return hits.sum();
	}

	public void countHit() {
		hits.increment();
	}

	/** @return true the first time it is called for this rule object, false after */
	boolean firstUnavailableReport() {
		return unavailableReported.compareAndSet(false, true);
	}

	public String getCondition()
	{
		StringBuilder sb = new StringBuilder();
		for (GuardPredicate predicate : predicates)
		{
			if (0 < sb.length())
				sb.append(" ; ");
			sb.append(predicate.describe());
		}
		return sb.toString();
	}

	/**
	 * @return flat, JSON-friendly snapshot of this rule for the management API and the console
	 */
	public GuardRuleEntry toEntry() {
		return new GuardRuleEntry(name, getCondition(), action.toString() + pageProblems(), dryRun, getHits());
	}

	/**
	 * @return the pages this rule may answer with ({@code reject:<status> @pages/<file>}): its own action's, and its
	 *         challenge's or pace's {@code else}'s - empty for most rules
	 */
	public List<GuardPage> getPages()
	{
		List<GuardPage> pages = new java.util.ArrayList<GuardPage>(1);
		if (null != action.getPage())
			pages.add(action.getPage());
		GuardAction otherwise = action.getOtherwise();
		if (null != otherwise && null != otherwise.getPage())
			pages.add(otherwise.getPage());
		return pages;
	}

	/**
	 * Reads this rule's pages - the engine's, at load, as it binds the counters; a file parsed to be checked reads them
	 * only when asked ({@code GuardRuleEngine.validate}).
	 */
	public void loadPages()
	{
		for (GuardPage page : getPages())
			page.load();
	}

	/**
	 * What get-guard-rules says of a page that cannot be read - in the action's text, which every console renders: a
	 * field of its own would fail an older console's reading of the whole answer.
	 */
	private String pageProblems()
	{
		StringBuilder sb = new StringBuilder();
		for (GuardPage page : getPages())
			if (null != page.getProblem())
				sb.append(" (page unreadable: ").append(page.getProblem()).append(" - answering in text)");
		return sb.toString();
	}

	@Override
	public String toString() {
		return name + " | " + getCondition() + " | " + action + (dryRun ? " | dry-run" : "")
				+ (onErrorAllow ? " | " + GuardRuleParser.ON_ERROR_ALLOW : "") + (trap ? " | " + GuardRuleParser.TRAP : "");
	}

}
