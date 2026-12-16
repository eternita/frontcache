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

import java.util.BitSet;
import java.util.Locale;

import org.frontcache.guard.GuardConfigException;

/**
 * What a deferred {@code rate:} counter counts - its {@code count-if=} (2.16.0, ideas O2):
 *
 * <pre>
 *   count-if=status:&lt;s&gt;[,&lt;s&gt;...]   the answer's status: a code 200-499, or a class 2xx 3xx 4xx
 *   count-if=miss                   the cache was asked for a page it keeps, and did not have it
 * </pre>
 *
 * A rule with one is counted after the request was served, by what the answer was ({@link OutcomeCounts}); its
 * predicate only reads the counter on arrival. Silent when broken:
 * <ul>
 * <li><b>A 5xx is refused</b>: counting the origin's failures against its clients makes an outage a refusal of
 *     everyone, fleet-wide. (A fallback, the usual shape of an origin failure, settles nothing anyway.)</li>
 * <li>{@link #id()} is part of a bucket's identity (the registry and the parser's one-form-per-bucket check): counts
 *     of 404s mean nothing to a rule counting 401s.</li>
 * </ul>
 */
public final class RateOutcome {

	/** {@code count-if=status:...} */
	public static final String STATUS = "status";

	/** {@code count-if=miss} */
	public static final String MISS = "miss";

	static final int MIN_STATUS = 200;
	static final int MAX_STATUS = 499;

	private final String kind;
	private final BitSet statuses; // index = status - MIN_STATUS; null for miss
	private final String id;

	private RateOutcome(String kind, BitSet statuses, String id) {
		this.kind = kind;
		this.statuses = statuses;
		this.id = id;
	}

	/**
	 * @param value everything after {@code count-if=}
	 * @param expr  the whole predicate as written, for messages
	 */
	public static RateOutcome parse(String value, String expr)
	{
		String text = value.trim();
		if (MISS.equals(text))
			return new RateOutcome(MISS, null, MISS);

		if (!text.startsWith(STATUS + ":"))
			throw new GuardConfigException("unknown count-if '" + text + "' in '" + expr
					+ "' (expected status:<code>[,<code>...] or miss)");

		String list = text.substring(STATUS.length() + 1);
		if (0 == list.length())
			throw new GuardConfigException("count-if=status: needs a status, e.g. status:404 or status:4xx, in '" + expr + "'");

		BitSet statuses = new BitSet(MAX_STATUS - MIN_STATUS + 1);
		for (String item : list.split(",", -1))
		{
			String s = item.trim().toLowerCase(Locale.ROOT);
			if (0 == s.length())
				throw new GuardConfigException("empty status in count-if '" + text + "' in '" + expr + "'");

			if (3 == s.length() && s.endsWith("xx") && Character.isDigit(s.charAt(0)))
			{
				int hundreds = s.charAt(0) - '0';
				checkRange(hundreds * 100, s, expr);
				statuses.set(hundreds * 100 - MIN_STATUS, hundreds * 100 + 100 - MIN_STATUS);
				continue;
			}

			int code;
			try {
				code = Integer.parseInt(s);
			} catch (NumberFormatException e) {
				throw new GuardConfigException("'" + item.trim() + "' is not a status in count-if '" + text + "' in '" + expr
						+ "' (a code such as 404, or a class such as 4xx)");
			}
			checkRange(code, s, expr);
			statuses.set(code - MIN_STATUS);
		}

		return new RateOutcome(STATUS, statuses, STATUS + ":" + canonical(statuses));
	}

	private static void checkRange(int code, String written, String expr)
	{
		if (500 <= code && code <= 599)
			throw new GuardConfigException("count-if=status:" + written + " is refused in '" + expr + "' - a 5xx is the"
					+ " origin failing, and counting it against clients would refuse everyone during an outage");
		if (code < MIN_STATUS || code > MAX_STATUS)
			throw new GuardConfigException("count-if status " + written + " is out of range in '" + expr
					+ "' (" + MIN_STATUS + "-" + MAX_STATUS + ", or 2xx 3xx 4xx)");
	}

	/** Ascending codes, comma-separated - one spelling per set, so {@code 4xx} and its 100 codes are one identity. */
	private static String canonical(BitSet statuses)
	{
		StringBuilder sb = new StringBuilder();
		for (int i = statuses.nextSetBit(0); i >= 0; i = statuses.nextSetBit(i + 1))
		{
			int start = i;
			while (statuses.get(i + 1))
				i++;
			if (0 < sb.length())
				sb.append(',');
			sb.append(start + MIN_STATUS);
			if (i > start)
				sb.append('-').append(i + MIN_STATUS);
		}
		return sb.toString();
	}

	/**
	 * @param status the answer's status, or -1 when it could not be read (the request failed before it was committed)
	 * @param miss   whether the answer was a miss ({@code RequestContext.isToplevelMiss})
	 * @return true when this answer is counted
	 */
	public boolean matches(int status, boolean miss)
	{
		if (MISS.equals(kind))
			return miss;
		return status >= MIN_STATUS && status <= MAX_STATUS && statuses.get(status - MIN_STATUS);
	}

	/** @return {@value #STATUS} or {@value #MISS} - what the event's {@code counts} says */
	public String kind() {
		return kind;
	}

	/** @return the outcome's identity: {@code miss}, {@code status:401,403}, {@code status:400-499} */
	public String id() {
		return id;
	}

	@Override
	public String toString() {
		return id;
	}

}
