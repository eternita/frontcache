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
import java.util.List;
import java.util.regex.Pattern;

import org.frontcache.core.RequestContext;

/**
 * The scores of one request (ideas O3): what its {@code score <name> <weight>} rules added, by name, and which rules
 * added it - read by {@code score:<name>>=<n>} ({@link ScorePredicate}) and named in the request log when a rule
 * reading a score matched.
 *
 * <b>It lives for one evaluation.</b> {@link GuardRuleEngine#evaluate} clears it first (a context evaluated twice must
 * not sum twice), {@code RequestContext.copy} and {@code forInclude} drop it, and it is created on the first score
 * rule that matches - a request matching none allocates nothing. Never shared between threads: the guard runs on the
 * request's own.
 *
 * A file names at most {@link #MAX_SCORES} scores ({@code GuardRuleParser}); a total is an {@code int}, clamped.
 */
public final class GuardScores {

	/** How many scores one guard-rules.conf may name. */
	public static final int MAX_SCORES = 16;

	/** A score's name: lower case, as a bucket or a provider is written. */
	public static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]{0,30}");

	private String[] names = new String[2];
	private long[] totals = new long[2];
	private int size;

	// the rules that added, in order, and the score each added to - the log's contributors
	private final List<GuardRule> contributors = new ArrayList<GuardRule>(4);
	private final List<String> contributedTo = new ArrayList<String>(4);

	// the scores a matching rule read - only theirs are named in the request log
	private List<String> named;

	private GuardScores() { }

	/** @return the request's scores, created on first use */
	static GuardScores of(RequestContext context)
	{
		GuardScores scores = existing(context);
		if (null == scores)
		{
			scores = new GuardScores();
			context.put(RequestContext.GUARD_SCORES, scores);
		}
		return scores;
	}

	/** @return the request's scores, or null when no score rule matched it */
	static GuardScores existing(RequestContext context)
	{
		Object scores = (null != context) ? context.get(RequestContext.GUARD_SCORES) : null;
		return (scores instanceof GuardScores) ? (GuardScores) scores : null;
	}

	/** Forgets the request's scores - the start of every evaluation. */
	static void clear(RequestContext context) {
		context.remove(RequestContext.GUARD_SCORES);
	}

	/** @return the request's score {@code name} - 0 when no rule added to it */
	public static int total(RequestContext context, String name)
	{
		GuardScores scores = existing(context);
		if (null == scores)
			return 0;
		int index = scores.indexOf(name);
		return (0 > index) ? 0 : (int) scores.totals[index];
	}

	/** Adds a score rule's weight - for a rule that matched and is not a dry run. */
	void add(String name, int weight, GuardRule rule)
	{
		int index = indexOf(name);
		if (0 > index)
		{
			if (size == names.length)
			{
				names = java.util.Arrays.copyOf(names, size * 2);
				totals = java.util.Arrays.copyOf(totals, size * 2);
			}
			index = size++;
			names[index] = name;
		}
		totals[index] = Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, totals[index] + weight));
		contributors.add(rule);
		contributedTo.add(name);
	}

	private int indexOf(String name)
	{
		for (int i = 0; i < size; i++)
			if (names[i].equals(name))
				return i;
		return -1;
	}

	/**
	 * A rule reading scores matched (acting or dry): those scores' contributors are named in the request log. Nothing
	 * for a request no score rule matched.
	 */
	static void named(RequestContext context, GuardRule reader)
	{
		GuardScores scores = existing(context);
		if (null == scores)
			return;
		for (String name : reader.getReadScores())
		{
			if (null == scores.named)
				scores.named = new ArrayList<String>(2);
			if (!scores.named.contains(name))
				scores.named.add(name);
		}
	}

	/**
	 * The request log's guard column with the rules that added to a score a matching rule read, before the rest:
	 * {@code s-dc:scored,s-no-lang:scored,pair:challenged}. A request whose scores no matching rule read gets the column
	 * as it was - normal traffic's lines do not grow.
	 *
	 * @param summary the outcome's own column ({@code GuardOutcome.logSummary}), possibly null
	 */
	public static String withContributors(RequestContext context, String summary)
	{
		GuardScores scores = existing(context);
		if (null == scores || null == scores.named)
			return summary;

		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < scores.contributors.size(); i++)
		{
			if (!scores.named.contains(scores.contributedTo.get(i)))
				continue;
			GuardRule contributor = scores.contributors.get(i);
			String entry = contributor.getLogName() + ":" + GuardAction.DISPOSITION_SCORED;
			if (containsEntry(sb, entry))
				continue; // a rule adds once per request; its name once per column
			if (0 < sb.length())
				sb.append(',');
			sb.append(entry);
		}
		if (0 == sb.length())
			return summary;
		if (null != summary && 0 < summary.length())
			sb.append(',').append(summary);
		return sb.toString();
	}

	private static boolean containsEntry(StringBuilder sb, String entry)
	{
		String column = "," + sb + ",";
		return -1 < column.indexOf("," + entry + ",");
	}

	/**
	 * The score rules that added to a score {@code rule} reads, in order, each once - {@code GuardMatched.scoredBy}.
	 * Empty for a rule that reads no score, and for a request no score rule matched.
	 */
	public static List<String> scoredBy(RequestContext context, GuardRule rule)
	{
		List<String> read = rule.getReadScores();
		GuardScores scores = existing(context);
		if (read.isEmpty() || null == scores)
			return java.util.Collections.emptyList();
		List<String> names = new ArrayList<String>(scores.contributors.size());
		for (int i = 0; i < scores.contributors.size(); i++)
		{
			String name = scores.contributors.get(i).getName();
			if (read.contains(scores.contributedTo.get(i)) && !names.contains(name))
				names.add(name);
		}
		return names;
	}

	/**
	 * What a guard log line's reason adds for a rule that read scores: {@code #score:<name>=<total>} per score, so a
	 * refusal says how much was seen. Empty for any other rule.
	 */
	static String reasonSuffix(RequestContext context, GuardRule rule)
	{
		List<String> read = rule.getReadScores();
		if (read.isEmpty())
			return "";
		StringBuilder sb = new StringBuilder();
		for (String name : read)
			sb.append("#score:").append(name).append('=').append(total(context, name));
		return sb.toString();
	}
}
