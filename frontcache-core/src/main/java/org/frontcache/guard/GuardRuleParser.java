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

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.frontcache.guard.ratelimit.PaceSpec;
import org.frontcache.guard.ratelimit.RateKey;
import org.frontcache.guard.ratelimit.RateLimitPredicate;
import org.frontcache.guard.ratelimit.RateLimitSpec;

/**
 * Parses one line of guard-rules.conf into a {@link GuardRule}.
 *
 * Line format (see docs/guard-getting-started.md):
 *
 *   &lt;name&gt; | &lt;predicate&gt; ; &lt;predicate&gt; ... | &lt;action&gt; [| dry-run] [| on-error=allow] [| trap]
 *
 * A {@code rate:} predicate is moved to the END of its condition here (see
 * {@link #parseCondition}); a rule may hold at most one.
 *
 * Actions:
 *   allow
 *   reject:&lt;status&gt; [body | @pages/&lt;file&gt;]               (2.17.0: a page of the operator's own - {@link GuardPage})
 *   redirect:&lt;301|302|303|307|308&gt; &lt;target&gt;
 *   challenge &lt;provider&gt; [else &lt;reject:...|redirect:...&gt;]
 *   delay:&lt;d&gt;[..&lt;d&gt;] =&gt; &lt;reject:...|redirect:...&gt;   (2.15.0: the answer, held - see {@link #parseDelay})
 *   delay:&lt;d&gt;[..&lt;d&gt;]                                  (2.15.0: the slow lane - held, then served)
 *   pace:&lt;n&gt;/&lt;window&gt; [burst=&lt;n&gt;] [max-wait=&lt;d&gt;] [bucket=&lt;name&gt;] [key=&lt;key&gt;] [else &lt;reject:...|redirect:...&gt;]
 *                                                        (2.15.0: an enforced rate - see {@link #parsePace})
 *   score &lt;name&gt; [+&lt;n&gt;|-&lt;n&gt;]                        (ideas O3: adds to the request's score - see {@link #parseScore})
 *   mark                                                  (tells observing plugins the rule matched - nothing else)
 *
 * Every score read ({@code score:<name>>=<n>}) must be added to by a rule above the reader, and no rule may add to a
 * score a rule above it already read - see {@link #checkScores}.
 *
 * A bucket has one key (2.16.0, {@code key=} on {@code rate:} and {@code pace:} - {@link RateKey}): a parser is one
 * file's, and refuses a rule naming a bucket an earlier rule of the file counts by another key - see
 * {@link #checkBucketKey}. {@code key=ja4} needs a positive {@code ja4} predicate in its rule - see
 * {@link #checkFingerprintKey}.
 *
 * Every rejection is reported as a {@link GuardConfigException} so the caller can skip that single
 * line and keep the rest of the file working.
 */
public class GuardRuleParser {

	private static final String CHALLENGE = "challenge";

	private static final String SCORE = "score";

	private static final String DELAY = "delay:";

	private static final String PACE = "pace:";

	/** {@code delay:<d>[..<d>] => <answer>} - the arrow has no {@code |}, so splitFields and bots.conf are unaffected. */
	private static final String HELD_BY = "=>";

	/** {@code 500ms}, {@code 5s} - whole numbers, milliseconds or seconds. */
	private static final java.util.regex.Pattern DURATION = java.util.regex.Pattern.compile("([0-9]{1,6})(ms|s)");

	/**
	 * The flag an {@code allow} rule naming a plugin's predicate ({@code ext:}) must carry: its author has accepted that
	 * when the predicate has no answer - the plugin threw, is over its budget, or is absent - the rule does not match,
	 * so the exemption does not apply to that request.
	 */
	public static final String ON_ERROR_ALLOW = "on-error=allow";

	/**
	 * The flag of a honeypot rule - a path no visitor is ever sent to, whose fetch identifies the client: the rule
	 * matches a client's request only, never an include, and its log line names the address this node resolved
	 * ({@link GuardRule#logReason}). Refused on an {@code allow} rule, which records nothing.
	 */
	public static final String TRAP = "trap";

	/** A provider's name - as a plugin's manifest names it in {@code challenges}. */
	private static final java.util.regex.Pattern PROVIDER = java.util.regex.Pattern.compile("[a-z][a-z0-9-]{0,30}");

	private static final Set<Integer> REDIRECT_STATUSES = new HashSet<Integer>(java.util.Arrays.asList(301, 302, 303, 307, 308));

	private final Set<String> allowedRedirectHosts;

	/**
	 * @param allowedRedirectHosts hosts an absolute redirect target may point at. Relative targets
	 *                             are always allowed; anything else is refused at load time, so a
	 *                             stray config line cannot point the whole site at another host.
	 */
	public GuardRuleParser(Set<String> allowedRedirectHosts) {
		this(allowedRedirectHosts, null);
	}

	/**
	 * @param visitorTypes what {@code client-type:} is checked against; null - the node's loaded vocabulary, read
	 *                     when each line is parsed. A validator with no node passes the bots.conf declarations.
	 */
	public GuardRuleParser(Set<String> allowedRedirectHosts, org.frontcache.bots.VisitorTypes visitorTypes) {
		this.allowedRedirectHosts = (null != allowedRedirectHosts) ? allowedRedirectHosts : Collections.<String>emptySet();
		this.visitorTypes = visitorTypes;
	}

	private final org.frontcache.bots.VisitorTypes visitorTypes;

	/** bucket -> the first rule of this file counting in it, and its key: one key per bucket (2.16.0) */
	private final Map<String, String[]> rateBucketKeys = new HashMap<String, String[]>();
	private final Map<String, String[]> paceBucketKeys = new HashMap<String, String[]>();

	/** the scores rules of this file added to so far, in order (ideas O3) */
	private final Set<String> scoresFed = new java.util.LinkedHashSet<String>();
	/** score -> the first rule of this file that read it */
	private final Map<String, String> scoreReaders = new HashMap<String, String>();

	public GuardRule parse(String line)
	{
		List<String> parts = splitFields(line);
		if (3 > parts.size())
			throw new GuardConfigException("expected '<name> | <condition> | <action>' but got '" + line + "'"
					+ (-1 < line.indexOf('|')
						? " - the '|' in it is inside a (group) or [class], so it did not separate fields;"
						  + " check for an unbalanced parenthesis or bracket"
						: ""));

		String name = parts.get(0).trim();
		if (0 == name.length())
			throw new GuardConfigException("rule name is empty in '" + line + "'");

		List<GuardPredicate> predicates = parseCondition(parts.get(1), line);
		bindRateLimit(predicates, name, line);
		GuardAction action = parseAction(parts.get(2).trim(), line);
		if (GuardAction.Type.PACE == action.getType())
		{
			action = resolvePace(action, predicates, name, line);
			checkBucketKey(paceBucketKeys, "pace", action.getPace().getBucket(), action.getPace().getKey(), name, line);
		}

		boolean dryRun = false;
		boolean onErrorAllow = false;
		boolean trap = false;
		for (int i = 3; i < parts.size(); i++)
		{
			String flag = parts.get(i).trim();
			if ("dry-run".equalsIgnoreCase(flag) && !dryRun)
				dryRun = true;
			else if (ON_ERROR_ALLOW.equalsIgnoreCase(flag.replace(" ", "")) && !onErrorAllow)
				onErrorAllow = true;
			else if (TRAP.equalsIgnoreCase(flag) && !trap)
				trap = true;
			else if (0 < flag.length())
				throw new GuardConfigException("unknown or repeated flag '" + flag + "' in '" + line + "' (the flags are 'dry-run', '"
						+ ON_ERROR_ALLOW + "' and '" + TRAP + "')");
		}

		checkPluginPredicates(predicates, action, onErrorAllow, line);
		checkFingerprintKey(predicates, action, name, line);
		if (trap && GuardAction.Type.ALLOW == action.getType())
			throw new GuardConfigException("'" + TRAP + "' is for a rule that answers the request - reject, redirect or"
					+ " challenge, or a dry run of one - not an allow rule, which records nothing, in '" + line + "'");
		if (trap && GuardAction.Type.DELAY == action.getType())
			throw new GuardConfigException("'" + TRAP + "' is for a rule that answers the request - reject, redirect or"
					+ " challenge, or a dry run of one - not a delay that serves it, in '" + line + "' - a held trap is"
					+ " 'delay:<d> => reject:<status> | " + TRAP + "'");
		if (trap && GuardAction.Type.PACE == action.getType())
			throw new GuardConfigException("'" + TRAP + "' is for a rule that answers the request - reject, redirect or"
					+ " challenge, or a dry run of one - not a pace that serves it, in '" + line + "'");
		if (trap && GuardAction.Type.SCORE == action.getType())
			throw new GuardConfigException("'" + TRAP + "' is for a rule that answers the request - reject, redirect or"
					+ " challenge, or a dry run of one - not a score, which answers nothing, in '" + line + "'");
		if (trap && GuardAction.Type.MARK == action.getType())
			throw new GuardConfigException("'" + TRAP + "' is for a rule that answers the request - reject, redirect or"
					+ " challenge, or a dry run of one - not a mark, which answers nothing, in '" + line + "'");

		GuardRule rule = new GuardRule(name, predicates, action, dryRun, onErrorAllow, trap);
		checkScores(rule, line);
		recordBucketKeys(rule);
		recordScores(rule);
		return rule;
	}

	/**
	 * A bucket has one key: two rules counting in one bucket by different keys would each hash its own keyspace into
	 * the other's slots, and the registry - whose identity of a bucket includes its key - would rebuild the bucket for
	 * every second rule bound, resetting the first's counts at every load. Refused, naming the rule that set the key.
	 * The parser binds no bucket at all (the engine does, at load - {@link GuardRule#bindCounters}), so this is a check of
	 * the file alone, the same in the engine, its {@code validate} and the portal.
	 */
	private static void checkBucketKey(Map<String, String[]> seen, String kind, String bucket, RateKey key, String name,
			String line)
	{
		String[] first = seen.get(bucket);
		if (null != first && !first[1].equals(key.id()))
			throw new GuardConfigException("rule '" + name + "' counts " + kind + " bucket '" + bucket + "' by key=" + key.id()
					+ ", but rule '" + first[0] + "' counts it by key=" + first[1] + ", in '" + line + "' - a bucket has one key:"
					+ " give this rule a bucket of its own");
	}

	/**
	 * A bucket counts one thing (2.16.0, {@code count-if=}, {@code cost=}): two rules on one bucket, one counting arrivals and
	 * one answers - or two different answers, or requests and milliseconds - would add up quantities that mean nothing together, and the registry, whose identity of a
	 * bucket includes what it counts, would rebuild it for every second rule bound. Refused, naming the first rule.
	 */
	private void checkBucketCounts(RateLimitSpec spec, String name, String line)
	{
		String[] first = rateBucketKeys.get(spec.getBucket());
		if (null != first && !first[2].equals(spec.countsId()))
			throw new GuardConfigException("rule '" + name + "' counts rate bucket '" + spec.getBucket() + "' as "
					+ counted(spec.countsId()) + ", but rule '" + first[0] + "' counts it as " + counted(first[2]) + ", in '"
					+ line + "' - a bucket counts one thing: give this rule a bucket of its own");
	}

	private static String counted(String countsId) {
		if (RateLimitSpec.COUNTS_REQUESTS.equals(countsId))
			return "every request (no count-if, no cost)";
		if (countsId.startsWith(RateLimitSpec.COST_SCORE))
			return "cost=" + countsId;
		String cost = RateLimitSpec.COST_ORIGIN_TIME;
		if (countsId.equals(cost))
			return "cost=" + cost;
		if (countsId.startsWith(cost + "+"))
			return "cost=" + cost + " count-if=" + countsId.substring(cost.length() + 1);
		return "count-if=" + countsId;
	}

	/**
	 * Rules run top to bottom (ideas O3, §4.6): a rule reading a score above one adding to it would read part of it, and
	 * a reader of a score nothing adds to never matches - a misspelt name, most likely. So every score read must be added
	 * to by a rule ABOVE the reader, a rule may not add to a score a rule above it already read, and a file names at most
	 * {@link GuardScores#MAX_SCORES} scores. A rule that reads a score and adds to it is allowed: it reads what the rules
	 * above added. A check of the file alone, as {@link #checkBucketKey} is.
	 */
	private void checkScores(GuardRule rule, String line)
	{
		for (String read : rule.getReadScores())
			if (!scoresFed.contains(read))
				throw new GuardConfigException("rule '" + rule.getName() + "' reads score '" + read + "', which no rule above"
						+ " it adds to, in '" + line + "' - a score is the sum of the 'score " + read + " <weight>' rules above"
						+ " the rule reading it");

		GuardAction action = rule.getAction();
		if (GuardAction.Type.SCORE != action.getType())
			return;

		String fed = action.getScoreName();
		String reader = scoreReaders.get(fed);
		if (null != reader)
			throw new GuardConfigException("rule '" + reader + "' reads score '" + fed + "' above rule '" + rule.getName()
					+ "', which adds to it, in '" + line + "' - move this rule above '" + reader + "'");
		if (!scoresFed.contains(fed) && GuardScores.MAX_SCORES <= scoresFed.size())
			throw new GuardConfigException("rule '" + rule.getName() + "' adds to score '" + fed + "', but this file already"
					+ " names " + GuardScores.MAX_SCORES + " scores " + scoresFed + ", the most it may, in '" + line + "'");
	}

	/** Remembers the scores a rule that parsed added to and read - after every check, as {@link #recordBucketKeys}. */
	private void recordScores(GuardRule rule)
	{
		for (String read : rule.getReadScores())
			scoreReaders.putIfAbsent(read, rule.getName());
		if (GuardAction.Type.SCORE == rule.getAction().getType())
			scoresFed.add(rule.getAction().getScoreName());
	}

	/** Remembers the buckets of a rule that parsed - after every check, so a refused line claims no bucket. */
	private void recordBucketKeys(GuardRule rule)
	{
		for (GuardPredicate predicate : rule.getPredicates())
			if (predicate instanceof RateLimitPredicate)
			{
				RateLimitSpec spec = ((RateLimitPredicate) predicate).getSpec();
				rateBucketKeys.putIfAbsent(spec.getBucket(), new String[] { rule.getName(), spec.getKey().id(), spec.countsId() });
			}
		if (GuardAction.Type.PACE == rule.getAction().getType())
		{
			PaceSpec pace = rule.getAction().getPace();
			paceBucketKeys.putIfAbsent(pace.getBucket(), new String[] { rule.getName(), pace.getKey().id() });
		}
	}

	/**
	 * Splits a rule line into its {@code name | condition | action [| flag]} fields.
	 *
	 * Public because bots.conf uses the same line format and must split it the same way - see
	 * {@link org.frontcache.bots.BotRuleParser}. One splitter, so the alternation bug below cannot
	 * be re-introduced in the second file.
	 *
	 * The obvious {@code line.split("\\|")} is wrong, and was: {@code |} is also regex alternation, so
	 * a perfectly ordinary predicate like {@code uri~^/(recent|user)-contributions\.htm} got shredded
	 * at the alternation and the rule was refused at load time as "invalid regex ... Unclosed group".
	 * The rest of the file kept working, which is what made it invisible: on a production node this
	 * silently disabled 5 of 19 rules - and they were every anti-scraper redirect, i.e. exactly the
	 * rules whose absence costs nothing until a flood arrives.
	 *
	 * So a {@code |} separates fields only where a regex cannot be using it: outside any {@code (...)}
	 * group, outside any {@code [...]} character class, and not backslash-escaped. Fields come back
	 * byte-identical - nothing is unescaped - so {@code \|} still reads as a literal pipe to the regex
	 * engine, and a top-level alternation is written the way it already was, in parentheses.
	 */
	public static List<String> splitFields(String line)
	{
		List<String> fields = new ArrayList<String>();
		StringBuilder field = new StringBuilder();
		int groupDepth = 0;
		boolean inCharClass = false;

		for (int i = 0; i < line.length(); i++)
		{
			char c = line.charAt(i);

			// A backslash escapes whatever follows it, for the regex and for us alike: an escaped
			// pipe is not a separator, and an escaped bracket does not open a group or a class.
			if ('\\' == c && i + 1 < line.length())
			{
				field.append(c).append(line.charAt(++i));
				continue;
			}

			if (inCharClass)
			{
				if (']' == c)
					inCharClass = false;
			}
			else if ('[' == c)
				inCharClass = true;
			else if ('(' == c)
				groupDepth++;
			else if (')' == c && 0 < groupDepth)
				groupDepth--;
			else if ('|' == c && 0 == groupDepth)
			{
				fields.add(field.toString());
				field.setLength(0);
				continue;
			}

			field.append(c);
		}

		fields.add(field.toString());
		return fields;
	}

	private List<GuardPredicate> parseCondition(String condition, String line)
	{
		List<GuardPredicate> predicates = new ArrayList<GuardPredicate>();

		for (String expr : condition.split(";"))
		{
			if (0 == expr.trim().length())
				continue;

			predicates.add(GuardPredicateFactory.parse(expr, GuardPredicateFactory.Scope.GUARD,
					(null != visitorTypes) ? visitorTypes : org.frontcache.bots.VisitorTypes.active()));
		}

		if (predicates.isEmpty())
			throw new GuardConfigException("rule has no condition in '" + line + "' - a rule matching everything is never what is meant");

		return predicates;
	}

	/**
	 * Puts the rule's {@code rate:} predicate last and names its bucket - never binding it to a counter, which the engine
	 * does at load ({@link GuardRule#bindCounters}): a parse is also a check of a candidate file.
	 *
	 * <b>Order matters here in a way it does not for any other predicate.</b> The condition is an
	 * AND evaluated with short-circuit, so moving the counting predicate to the end is
	 * semantics-preserving for the match - but it is the difference between metering only the
	 * requests the rest of the condition selected and metering every request that reaches the rule.
	 * Written as {@code rate:5/10s ; uri~^/search}, the rule would count the whole site's traffic and
	 * then report hits against a URI it never matched.
	 *
	 * Two rate predicates in one rule are refused rather than silently AND-ed: "over budget A and
	 * over budget B" always consumes both budgets, which is not what anyone means by it.
	 */
	private void bindRateLimit(List<GuardPredicate> predicates, String ruleName, String line)
	{
		RateLimitPredicate rateLimit = null;
		int index = -1;

		for (int i = 0; i < predicates.size(); i++)
		{
			if (!(predicates.get(i) instanceof RateLimitPredicate))
				continue;

			if (null != rateLimit)
				throw new GuardConfigException("rule '" + ruleName + "' has more than one rate predicate in '" + line
						+ "' - split it into two rules, sharing a counter with bucket=<name> if that is what is meant");

			rateLimit = (RateLimitPredicate) predicates.get(i);
			index = i;
		}

		if (null == rateLimit)
			return;

		RateLimitSpec spec = rateLimit.getSpec().withDefaultBucket(ruleName);
		checkBucketKey(rateBucketKeys, "rate", spec.getBucket(), spec.getKey(), ruleName, line);
		checkBucketCounts(spec, ruleName, line);

		predicates.remove(index);
		predicates.add(rateLimit.named(ruleName));
	}

	/**
	 * A rule whose predicate may have no answer - a plugin's {@code ext:}, or a {@code ja4} predicate on a request with
	 * no trusted fingerprint - does not match then. For a reject, redirect or challenge that is fail-open; for an
	 * {@code allow} rule it is an exemption that stops applying - a lockout risk the rule must state in
	 * {@value #ON_ERROR_ALLOW}, which means nothing on any other rule and is refused there. And a positive {@code ja4}
	 * predicate is refused in an {@code allow} rule outright: a browser's fingerprint is anyone's to claim.
	 */
	private static void checkPluginPredicates(List<GuardPredicate> predicates, GuardAction action, boolean onErrorAllow,
			String line)
	{
		boolean undecidable = false;
		boolean exemptsOnFingerprint = false;
		for (GuardPredicate predicate : predicates)
		{
			undecidable |= predicate.mayHaveNoAnswer();
			exemptsOnFingerprint |= predicate.isFingerprintExemption();
		}
		boolean allow = GuardAction.Type.ALLOW == action.getType();

		if (allow && exemptsOnFingerprint)
			throw new GuardConfigException("an allow rule cannot exempt on a TLS fingerprint in '" + line + "' - a"
					+ " browser's JA4 is anyone's to claim (curl-impersonate, uTLS, a headless browser), so the exemption"
					+ " would be too; a negated ja4 (not a listed tool's stack) is accepted with '| " + ON_ERROR_ALLOW + "'");
		if (allow && undecidable && !onErrorAllow)
			throw new GuardConfigException("an allow rule naming a plugin's ext: predicate or a ja4 predicate needs '| "
					+ ON_ERROR_ALLOW + "' in '" + line + "' - when it has no answer (the plugin threw, is over its budget"
					+ " or is absent; the request has no trusted fingerprint) the rule does not match, so the exemption"
					+ " does not apply; the flag says that is accepted");
		if (onErrorAllow && !(allow && undecidable))
			throw new GuardConfigException("'" + ON_ERROR_ALLOW + "' is only for an allow rule naming an ext: or a ja4"
					+ " predicate, in '" + line + "'");
	}

	/**
	 * {@code key=ja4} (2.16.0, K3) counts by TLS stack - and every visitor on one browser build shares one, so alone it
	 * would count a site's Chrome users as one client. Accepted only in a rule that also names a positive {@code ja4}
	 * predicate ({@code ja4:}, {@code ja4:@}, {@code ja4~}): the stack of a listed tool, counted across the addresses it
	 * rotates through. A negated one ("not this stack") is no such statement.
	 */
	private static void checkFingerprintKey(List<GuardPredicate> predicates, GuardAction action, String name, String line)
	{
		RateKey key = null;
		for (GuardPredicate predicate : predicates)
			if (predicate instanceof RateLimitPredicate)
				key = ((RateLimitPredicate) predicate).getSpec().getKey();
		if (GuardAction.Type.PACE == action.getType())
			key = action.getPace().getKey();
		if (null == key || !key.needsFingerprintPredicate())
			return;

		for (GuardPredicate predicate : predicates)
			if (predicate.isFingerprintExemption())
				return;
		throw new GuardConfigException("rule '" + name + "' counts by key=" + key + " without a ja4 predicate, in '" + line
				+ "' - everyone on one browser build shares a fingerprint, so it would count them as one client; name the"
				+ " stacks it counts: ja4:<pattern>, ja4:@lists/<file> or ja4~<regex>");
	}

	private GuardAction parseAction(String action, String line)
	{
		if ("allow".equalsIgnoreCase(action))
			return GuardAction.allow();

		if ("mark".equalsIgnoreCase(action))
			return GuardAction.mark();

		if (action.regionMatches(true, 0, DELAY, 0, DELAY.length()))
			return parseDelay(action.substring(DELAY.length()).trim(), line);

		if (action.regionMatches(true, 0, PACE, 0, PACE.length()))
			return parsePace(action.substring(PACE.length()).trim(), line);

		if (action.regionMatches(true, 0, SCORE, 0, SCORE.length())
				&& (action.length() == SCORE.length() || Character.isWhitespace(action.charAt(SCORE.length()))))
			return parseScore(action.substring(SCORE.length()).trim(), line);

		if (action.regionMatches(true, 0, CHALLENGE, 0, CHALLENGE.length())
				&& (action.length() == CHALLENGE.length() || Character.isWhitespace(action.charAt(CHALLENGE.length()))))
			return parseChallenge(action.substring(CHALLENGE.length()).trim(), line);

		int colon = action.indexOf(':');
		if (-1 == colon)
			throw new GuardConfigException("unknown action '" + action + "' in '" + line + "'");

		String verb = action.substring(0, colon).trim();
		String rest = action.substring(colon + 1).trim();

		int space = rest.indexOf(' ');
		String statusStr = (-1 < space) ? rest.substring(0, space).trim() : rest;
		String argument = (-1 < space) ? rest.substring(space + 1).trim() : "";

		int status;
		try {
			status = Integer.parseInt(statusStr);
		} catch (NumberFormatException e) {
			throw new GuardConfigException("'" + statusStr + "' is not an HTTP status in '" + line + "'");
		}

		if ("reject".equalsIgnoreCase(verb))
		{
			if (400 > status || 599 < status)
				throw new GuardConfigException("reject status must be 4xx/5xx, got " + status + " in '" + line + "'");

			// @pages/<file> (2.17.0): a page of the operator's own; the default body stays the answer to every request
			// the page is not for, and to every request while it cannot be read (GuardPage)
			if (argument.startsWith("@"))
				return GuardAction.reject(status, status + " Rejected", GuardPage.reference(argument.substring(1).trim()));

			String body = (0 < argument.length()) ? argument : status + " Rejected";
			return GuardAction.reject(status, body);
		}

		if ("redirect".equalsIgnoreCase(verb))
		{
			if (!REDIRECT_STATUSES.contains(Integer.valueOf(status)))
				throw new GuardConfigException("redirect status must be one of 301/302/303/307/308, got " + status + " in '" + line + "'");

			if (0 == argument.length())
				throw new GuardConfigException("redirect needs a target in '" + line + "'");

			checkRedirectTarget(argument, line);
			return GuardAction.redirect(status, argument);
		}

		throw new GuardConfigException("unknown action '" + verb + "' in '" + line + "'");
	}

	/**
	 * {@code score <name> [<weight>]} (ideas O3): a signal - a match adds the weight ({@code +<n>} or {@code -<n>}, a bare
	 * {@code <n>} read as {@code +<n>}; default {@code +1}) to the request's score {@code <name>}, and evaluation goes on.
	 * A negative weight is a discount, for evidence the client cannot forge ({@code cookie-hmac:}, a verified crawler's
	 * type) - the docs say so; the parser cannot tell evidence from a claim.
	 */
	private GuardAction parseScore(String rest, String line)
	{
		if (0 == rest.length())
			throw new GuardConfigException("score needs a name in '" + line + "' - e.g. 'score suspicion +2'");

		String[] tokens = rest.split("\\s+");
		if (2 < tokens.length)
			throw new GuardConfigException("score takes a name and a weight, got '" + rest + "' in '" + line
					+ "' - e.g. 'score suspicion +2'");

		String name = tokens[0];
		if (!GuardScores.NAME.matcher(name).matches())
			throw new GuardConfigException("'" + name + "' is not a score name in '" + line
					+ "' (lower-case letters, digits and '-', starting with a letter)");

		int weight = 1;
		if (2 == tokens.length)
		{
			String text = tokens[1].startsWith("+") ? tokens[1].substring(1) : tokens[1];
			try {
				weight = Integer.parseInt(text);
			} catch (NumberFormatException e) {
				throw new GuardConfigException("'" + tokens[1] + "' is not a weight in '" + line + "' - e.g. +2 or -4");
			}
			if (0 == weight || GuardAction.MAX_SCORE_WEIGHT < Math.abs(weight))
				throw new GuardConfigException("a score's weight is -" + GuardAction.MAX_SCORE_WEIGHT + "..-1 or +1..+"
						+ GuardAction.MAX_SCORE_WEIGHT + ", got " + tokens[1] + " in '" + line + "'");
		}

		return GuardAction.score(name, weight);
	}

	/**
	 * {@code challenge <provider> [else <action>]}. The provider is not looked up here: plugins start after the
	 * rules load, a rule must load the same on a node without the plugin (where it acts as a dry run), and the
	 * console and the portal validate files with no plugin at all. The {@code else} action is a reject or a
	 * redirect - never {@code allow} (a missing provider must not become an exemption) or another challenge.
	 */
	private GuardAction parseChallenge(String rest, String line)
	{
		if (0 == rest.length())
			throw new GuardConfigException("challenge needs a provider in '" + line + "' - e.g. 'challenge pow'");

		String provider = rest;
		GuardAction otherwise = null;

		int space = indexOfWhitespace(rest);
		if (-1 < space)
		{
			provider = rest.substring(0, space);
			String tail = rest.substring(space).trim();
			if (!tail.regionMatches(true, 0, "else", 0, 4) || (4 < tail.length() && !Character.isWhitespace(tail.charAt(4))))
				throw new GuardConfigException("expected 'challenge <provider> [else <action>]' but got 'challenge " + rest
						+ "' in '" + line + "'");
			String elseAction = tail.substring(4).trim();
			if (0 == elseAction.length())
				throw new GuardConfigException("'else' needs an action in '" + line + "' - reject:<status> or redirect:<status> <target>");
			otherwise = parseAction(elseAction, line);
			if (otherwise.hasDelay())
				throw new GuardConfigException("a challenge's 'else' is not held, in '" + line + "' - a held answer is a"
						+ " rule of its own: 'delay:<d> => reject:<status>'");
			if (GuardAction.Type.REJECT != otherwise.getType() && GuardAction.Type.REDIRECT != otherwise.getType())
				throw new GuardConfigException("a challenge's 'else' must be reject or redirect, not '" + elseAction + "', in '" + line
						+ "' - with the provider absent the rule acts as a dry run, which is what leaving 'else' out says");
		}

		if (!PROVIDER.matcher(provider).matches())
			throw new GuardConfigException("'" + provider + "' is not a challenge provider name in '" + line
					+ "' - lower case letters, digits and '-', as a plugin's manifest names it in 'challenges'");

		return GuardAction.challenge(provider, otherwise);
	}

	/**
	 * {@code delay:<d>[..<d>] => <reject|redirect>}: the answer, held. The duration is required (a default would hide
	 * the one number that decides the rule's cost, and differ between nodes), at most
	 * {@value GuardAction#MAX_DELAY_MILLIS} ms - under every timeout in front of a node, where a longer hold becomes
	 * the proxy's 504 - and a range is picked from uniformly per request.
	 *
	 * Without {@code =>} it is the slow lane: the request is held, then served ({@link GuardAction#delay}).
	 *
	 * Refused: a held {@code allow} (an exemption has nothing to hold), a held {@code challenge} (every person the rule
	 * sends to the page would wait as long as the bot it is meant for) and a delay of a delay.
	 */
	private GuardAction parseDelay(String rest, String line)
	{
		int arrow = rest.indexOf(HELD_BY);
		String duration = (-1 == arrow) ? rest : rest.substring(0, arrow).trim();
		String answer = (-1 == arrow) ? null : rest.substring(arrow + HELD_BY.length()).trim();

		long min;
		long max;
		int range = duration.indexOf("..");
		if (-1 < range)
		{
			min = parseDuration(duration.substring(0, range).trim(), line);
			max = parseDuration(duration.substring(range + 2).trim(), line);
			if (min > max)
				throw new GuardConfigException("a delay range runs from the shorter to the longer, not '" + duration + "', in '"
						+ line + "'");
		}
		else
			min = max = parseDuration(duration, line);

		if (GuardAction.MAX_DELAY_MILLIS < max)
			throw new GuardConfigException("a delay is at most " + GuardAction.formatDuration(GuardAction.MAX_DELAY_MILLIS)
					+ ", not '" + duration + "', in '" + line + "' - a longer hold reaches the 30 s timeouts in front of a node"
					+ " (Jetty's idle timeout, a CDN's origin timeout) and the answer becomes the proxy's 504; 10s or less is"
					+ " recommended");

		if (null == answer)
			return GuardAction.delay(min, max);

		if (0 == answer.length())
			throw new GuardConfigException("'" + HELD_BY + "' needs the answer it holds in '" + line
					+ "' - reject:<status> or redirect:<status> <target>");
		if (answer.regionMatches(true, 0, DELAY, 0, DELAY.length()))
			throw new GuardConfigException("a delay holds an answer, not another delay, in '" + line + "'");
		if (answer.regionMatches(true, 0, PACE, 0, PACE.length()))
			throw new GuardConfigException("a delay holds an answer, not a pace, in '" + line + "' - a pace holds a request"
					+ " by its own schedule");

		GuardAction held = parseAction(answer, line);
		if (GuardAction.Type.ALLOW == held.getType())
			throw new GuardConfigException("an allow rule is not held, in '" + line + "' - an exemption has nothing to hold");
		if (GuardAction.Type.CHALLENGE == held.getType())
			throw new GuardConfigException("a challenge is not held, in '" + line + "' - the page is for the people the rule"
					+ " catches as much as for the bot, and every one of them would wait; hold a reject or a redirect");
		if (GuardAction.Type.SCORE == held.getType())
			throw new GuardConfigException("a score is not held, in '" + line + "' - it answers nothing; a delay holds a"
					+ " reject or a redirect");
		if (GuardAction.Type.MARK == held.getType())
			throw new GuardConfigException("a mark is not held, in '" + line + "' - it answers nothing; a delay holds a"
					+ " reject or a redirect");

		return held.withDelay(min, max);
	}

	/**
	 * {@code pace:<n>/<window> [burst=<n>] [max-wait=<d>] [bucket=<name>] [key=<key>] [else <reject|redirect>]}: an
	 * enforced rate per client address (or network, {@code key=prefix} - 2.16.0) - within it served at once, over it held for the client's turn, past {@code max-wait} (default
	 * {@code 10s}, at most {@value GuardAction#MAX_DELAY_MILLIS} ms, for the reason a delay is) the {@code else} answer,
	 * at once ({@code reject:429 Too Many Requests} when there is none).
	 *
	 * The window is read as {@code rate:}'s is; the spacing {@code window / n} is at least 1 ms. Refused: an arrow (a
	 * pace's hold is its own), an {@code else} that is held, an {@code allow}, a challenge or another pace. The bucket
	 * defaults to the rule name, resolved in {@link #parse}, which also refuses {@code rate:} beside it.
	 */
	private GuardAction parsePace(String rest, String line)
	{
		String spec = rest;
		String elseAction = null;
		java.util.regex.Matcher otherwise = java.util.regex.Pattern.compile("(?i)(^|\\s)else(\\s|$)").matcher(rest);
		if (otherwise.find())
		{
			spec = rest.substring(0, otherwise.start()).trim();
			elseAction = rest.substring(otherwise.end()).trim();
			if (0 == elseAction.length())
				throw new GuardConfigException("'else' needs an action in '" + line + "' - reject:<status> or redirect:<status> <target>");
		}

		if (-1 < spec.indexOf(HELD_BY))
			throw new GuardConfigException("a pace holds a request by its own schedule, so it takes no '" + HELD_BY + "', in '"
					+ line + "' - what it answers past max-wait is 'else <reject|redirect>'");

		String[] tokens = spec.split("\\s+");
		if (0 == tokens.length || 0 == tokens[0].length())
			throw new GuardConfigException("pace needs <n>/<window>, e.g. pace:2/1s, in '" + line + "'");

		int slash = tokens[0].indexOf('/');
		if (-1 == slash)
			throw new GuardConfigException("pace needs <n>/<window>, e.g. pace:2/1s, in '" + line + "'");

		int count = parseCount(tokens[0].substring(0, slash).trim(), "pace", line);
		long windowMillis = org.frontcache.guard.ratelimit.RateLimitSpec.parseWindow(tokens[0].substring(slash + 1).trim(),
				line, "pace");
		if (count > windowMillis)
			throw new GuardConfigException("a pace spaces requests window/n apart, at least 1 ms - " + count + " per "
					+ org.frontcache.guard.ratelimit.PaceSpec.formatWindow(windowMillis) + " is closer, in '" + line + "'");

		int burst = 0;
		long maxWait = org.frontcache.guard.ratelimit.PaceSpec.DEFAULT_MAX_WAIT_MILLIS;
		String bucket = null;
		RateKey key = RateKey.ADDRESS;
		Set<String> seen = new HashSet<String>();
		for (int i = 1; i < tokens.length; i++)
		{
			String token = tokens[i];
			int eq = token.indexOf('=');
			if (-1 == eq)
				throw new GuardConfigException("unknown pace attribute '" + token + "' in '" + line
						+ "' (burst=<n>, max-wait=<d>, bucket=<name>, key=<key>, then else <action>)");
			String attribute = token.substring(0, eq).trim().toLowerCase();
			String value = token.substring(eq + 1).trim();
			if (!seen.add(attribute))
				throw new GuardConfigException("pace attribute '" + attribute + "' is repeated in '" + line + "'");
			switch (attribute)
			{
			case "burst":
				try {
					burst = Integer.parseInt(value);
				} catch (NumberFormatException e) {
					throw new GuardConfigException("'" + value + "' is not a request count for burst in '" + line + "'");
				}
				if (0 > burst || org.frontcache.guard.ratelimit.PaceSpec.MAX_BURST < burst)
					throw new GuardConfigException("burst is 0 to " + org.frontcache.guard.ratelimit.PaceSpec.MAX_BURST
							+ " requests, not " + value + ", in '" + line + "'");
				break;
			case "max-wait":
				try {
					maxWait = parseDuration(value, line);
				} catch (GuardConfigException e) {
					throw new GuardConfigException("max-wait is a whole number of ms or s, more than 0, like 5s - not '" + value
							+ "', in '" + line + "' - a pace that never waits is 'rate:' with reject:429");
				}
				if (GuardAction.MAX_DELAY_MILLIS < maxWait)
					throw new GuardConfigException("max-wait is at most " + GuardAction.formatDuration(GuardAction.MAX_DELAY_MILLIS)
							+ ", not '" + value + "', in '" + line + "' - a longer hold reaches the 30 s timeouts in front of a"
							+ " node and the answer becomes the proxy's 504");
				break;
			case "bucket":
				if (0 == value.length())
					throw new GuardConfigException("bucket needs a name in '" + line + "'");
				bucket = value;
				break;
			case "key":
				key = RateKey.parse(value, line);
				break;
			default:
				throw new GuardConfigException("unknown pace attribute '" + attribute + "' in '" + line
						+ "' (burst=<n>, max-wait=<d>, bucket=<name>, key=<key>, then else <action>)");
			}
		}

		GuardAction answer = null;
		if (null != elseAction)
		{
			if (elseAction.regionMatches(true, 0, PACE, 0, PACE.length()))
				throw new GuardConfigException("a pace's 'else' must be reject or redirect, not another pace, in '" + line + "'");
			answer = parseAction(elseAction, line);
			if (answer.hasDelay())
				throw new GuardConfigException("a pace's 'else' is not held, in '" + line + "' - it answers a request whose turn"
						+ " is already too far away; a held answer is a rule of its own: 'delay:<d> => reject:<status>'");
			if (GuardAction.Type.REJECT != answer.getType() && GuardAction.Type.REDIRECT != answer.getType())
				throw new GuardConfigException("a pace's 'else' must be reject or redirect, not '" + elseAction + "', in '" + line
						+ "' - leaving it out answers 429 Too Many Requests");
		}

		return GuardAction.pace(new org.frontcache.guard.ratelimit.PaceSpec(count, windowMillis, burst, maxWait, bucket,
				null != bucket, key), answer);
	}

	/**
	 * A pace's bucket is the rule's name unless it names one; a rule paces or counts ({@code rate:}), never both - two
	 * schedules for one request, and the count would decide whether the pace applies.
	 */
	private static GuardAction resolvePace(GuardAction action, List<GuardPredicate> predicates, String name, String line)
	{
		for (GuardPredicate predicate : predicates)
			if (predicate instanceof RateLimitPredicate)
				throw new GuardConfigException("rule '" + name + "' has both rate: and pace: in '" + line + "' - a pace is a"
						+ " rate already: keep one, 'pace:' to shape the excess, 'rate:' with reject:429 to refuse it");
		return GuardAction.pace(action.getPace().withDefaultBucket(name), action.getOtherwise());
	}

	private static int parseCount(String text, String kind, String line)
	{
		int count;
		try {
			count = Integer.parseInt(text);
		} catch (NumberFormatException e) {
			throw new GuardConfigException("'" + text + "' is not a request count in '" + line + "'");
		}
		if (1 > count)
			throw new GuardConfigException(kind + " needs at least 1 request per window in '" + line + "'");
		return count;
	}

	/** {@code 500ms} or {@code 5s}, more than 0. */
	private static long parseDuration(String value, String line)
	{
		java.util.regex.Matcher m = DURATION.matcher(value.toLowerCase());
		if (!m.matches())
			throw new GuardConfigException("'" + value + "' is not a delay in '" + line + "' - a whole number of ms or s,"
					+ " like 500ms or 5s, or a range like 2s..8s");

		long amount = Long.parseLong(m.group(1));
		long millis = "s".equals(m.group(2)) ? amount * 1000L : amount;
		if (0 == millis)
			throw new GuardConfigException("a delay of 0 holds nothing, in '" + line + "' - leave the delay out");
		return millis;
	}

	private static int indexOfWhitespace(String value)
	{
		for (int i = 0; i < value.length(); i++)
			if (Character.isWhitespace(value.charAt(i)))
				return i;
		return -1;
	}

	/**
	 * Open-redirect protection: an absolute target must point at a host we published, otherwise the
	 * rule is refused. Relative targets (starting with '/') stay on the current host and are always
	 * fine.
	 */
	private void checkRedirectTarget(String target, String line)
	{
		if (target.startsWith("/"))
			return;

		String lower = target.toLowerCase();
		if (!lower.startsWith("http://") && !lower.startsWith("https://"))
			throw new GuardConfigException("redirect target must be absolute (http/https) or start with '/' in '" + line + "'");

		int schemeEnd = target.indexOf("://") + 3;
		int hostEnd = target.length();
		for (int i = schemeEnd; i < target.length(); i++)
		{
			char c = target.charAt(i);
			// '${' too: no hostname contains it, and 'https://www.example.com${uri}${query}' - the
			// target that sends a request to the same path on another host - was otherwise read as a
			// host named 'www.example.com${uri}${query}' and refused. Whatever the placeholders expand
			// to, GuardRuleEngine.sanitizeTarget re-checks the host of the expanded target.
			if ('/' == c || '?' == c || '#' == c || ('$' == c && i + 1 < target.length() && '{' == target.charAt(i + 1)))
			{
				hostEnd = i;
				break;
			}
		}

		String host = target.substring(schemeEnd, hostEnd);
		int portIdx = host.lastIndexOf(':');
		if (-1 < portIdx && -1 == host.indexOf(']')) // strip :port, keep IPv6 literals intact
			host = host.substring(0, portIdx);

		if (0 == host.length())
			throw new GuardConfigException("redirect target has no host in '" + line + "'");

		if (!allowedRedirectHosts.contains(host.toLowerCase()))
			throw new GuardConfigException("redirect target host '" + host + "' is not allowed in '" + line
					+ "' - add it to front-cache.guard-rules.allowed-redirect-hosts");
	}

}
