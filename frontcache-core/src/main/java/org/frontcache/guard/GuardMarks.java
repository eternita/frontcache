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
import java.util.List;

import org.frontcache.core.RequestContext;

/**
 * The {@code mark} rules that matched one request, in order: the engine tells observing plugins of each
 * ({@code guard.matched}, disposition {@value GuardAction#DISPOSITION_MARKED}) and the request log's guard column names
 * them ({@code seen:marked}). A mark answers nothing and writes no failed-requests line.
 *
 * <b>It lives for one evaluation</b>, as {@link GuardScores}: {@link GuardRuleEngine#evaluate} clears it first,
 * {@code RequestContext.copy} and {@code forInclude} drop it, and it is created on the first mark that matches - a
 * request matching none allocates nothing.
 */
public final class GuardMarks {

	private final List<GuardRule> rules = new ArrayList<GuardRule>(2);

	private GuardMarks() { }

	static void add(RequestContext context, GuardRule rule)
	{
		Object marks = context.get(RequestContext.GUARD_MARKS);
		if (!(marks instanceof GuardMarks))
		{
			marks = new GuardMarks();
			context.put(RequestContext.GUARD_MARKS, marks);
		}
		((GuardMarks) marks).rules.add(rule);
	}

	/** Forgets the request's marks - the start of every evaluation. */
	static void clear(RequestContext context)
	{
		context.remove(RequestContext.GUARD_MARKS);
	}

	/** @return the mark rules that matched the request, in evaluation order; empty when none did */
	public static List<GuardRule> of(RequestContext context)
	{
		Object marks = (null != context) ? context.get(RequestContext.GUARD_MARKS) : null;
		return (marks instanceof GuardMarks) ? Collections.unmodifiableList(((GuardMarks) marks).rules)
				: Collections.<GuardRule>emptyList();
	}

	/**
	 * The request log's guard column with the marks first: {@code seen:marked,listed:rejected}. A request no mark
	 * matched gets the column as it was.
	 *
	 * @param summary the column so far, possibly null
	 */
	public static String withMarks(RequestContext context, String summary)
	{
		List<GuardRule> marks = of(context);
		if (marks.isEmpty())
			return summary;

		StringBuilder sb = new StringBuilder();
		for (GuardRule mark : marks)
		{
			if (0 < sb.length())
				sb.append(',');
			sb.append(mark.getLogName()).append(':').append(GuardAction.DISPOSITION_MARKED);
		}
		if (null != summary && 0 < summary.length())
			sb.append(',').append(summary);
		return sb.toString();
	}
}
