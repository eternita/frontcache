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

import org.frontcache.guard.GuardConfigException;

/**
 * The parsed form of a {@code rate:} predicate, computed once at load time.
 *
 * <pre>
 *   rate:&lt;limit&gt;/&lt;window&gt; [bucket=&lt;name&gt;] [scope=&lt;toplevel|all&gt;] [key=&lt;key&gt;] [count-if=&lt;outcome&gt;]
 *
 *   rate:100/10s                 100 requests per 10-second slot, per IP
 *   rate:10/s                    a bare unit means 1, so this is 10 per second
 *   rate:10/1m bucket=login      shares its counter with any other rule naming bucket 'login'
 *   rate:300/1m key=prefix       per network: an IPv4 /24, an IPv6 /64 (2.16.0, {@link RateKey})
 *   rate:1000/1h key=header:X-Api-Key   per API key - top-level requests only, a missing one counted by address
 *   ja4:@lists/ja4-tools.txt ; rate:60/1m key=ja4   per listed TLS stack - the rule parser refuses key=ja4 without
 *                                                   a positive ja4 predicate beside it
 *   rate:20/1m count-if=status:404      20 404s per client, then its next request is refused (2.16.0,
 *                                       {@link RateOutcome}) - counted after the answer, not on arrival
 *   rate:60/1m count-if=miss            60 pages the cache keeps but did not have
 *   rate:20s/1m cost=origin-time        20 seconds of origin time per client and minute (2.16.0) - the limit is a time
 *   rate:5s/1m count-if=miss cost=origin-time   what a client's misses cost the origin
 *   rate:40/10m cost=score:suspicion   a score of 40 per client and ten minutes (2.16.0, ideas O3) - each request adds
 *                                      its score, the weights of the score rules above that matched it
 * </pre>
 *
 * A {@code cost=score:<name>} rule counts on arrival, like a plain one, but adds the request's score instead of 1: the
 * score is known by then, since every rule adding to it is above the reader (the rule parser checks). A request that
 * scored nothing adds nothing, and is refused only while its client is over ({@link WindowLimiter#over}).
 *
 * A {@code count-if=} or {@code cost=origin-time} rule is <b>deferred</b> ({@link #isDeferred()}): its predicate only reads the counter
 * ({@link WindowLimiter#peek}) and matches once the client has had {@code limit} counted answers in the window; the
 * request is counted after it was served, by {@link OutcomeCounts#settle}. So the limit is the outcomes a client may
 * have, and the request after them is refused whatever it would have been.
 *
 * {@code bucket} defaults to the rule name, which is resolved by the rule parser - the predicate
 * factory does not know it. That default is deliberate: it makes a dry-run rule and a live rule
 * separate counters, so a stricter limit can be measured against real traffic while the current one
 * still enforces.
 */
public class RateLimitSpec {

	/** longest window accepted; beyond this a "rate limit" is really a quota and wants other tooling */
	static final long MAX_WINDOW_MILLIS = 3600000L;

	private final int limit;
	private final long windowMillis;
	private final String bucket;       // null until the rule parser binds the rule name
	private final boolean toplevelOnly;
	private final RateKey key;
	private final RateOutcome countIf;  // null - counted on arrival; else counted after the answer, by it (2.16.0)
	private final boolean originTime;  // cost=origin-time: adds the origin's milliseconds, not 1 (2.16.0); limit in ms
	private final String score;        // cost=score:<name>: adds the request's score, not 1 (2.16.0); null otherwise
	private final String source;       // the predicate exactly as written, for describe()

	private RateLimitSpec(int limit, long windowMillis, String bucket, boolean toplevelOnly, RateKey key,
			RateOutcome countIf, boolean originTime, String score, String source) {
		this.score = score;
		this.limit = limit;
		this.windowMillis = windowMillis;
		this.bucket = bucket;
		this.toplevelOnly = toplevelOnly;
		this.key = key;
		this.countIf = countIf;
		this.originTime = originTime;
		this.source = source;
	}

	/** {@code cost=request} - every counted request adds 1, the default. */
	public static final String COST_REQUEST = "request";

	/** {@code cost=origin-time} - a counted request adds the milliseconds the origin spent on it (2.16.0). */
	public static final String COST_ORIGIN_TIME = "origin-time";

	/** {@code cost=score:<name>} - a request adds its score {@code <name>} (2.16.0, ideas O3). */
	public static final String COST_SCORE = "score:";

	/** What a {@code cost=score:} counter counts - the {@code RateLimitExceeded} event's {@code counts}. */
	public static final String COUNTS_SCORE = "score";

	/**
	 * The longest {@code cost=origin-time} limit: {@link WindowLimiter#MAX_LIMIT} milliseconds, 17m28s - the packed count
	 * is 20 bits, and the unit is the millisecond.
	 */
	static final String MAX_TIME_LIMIT = "17m28s";

	/**
	 * @param arg  everything after "rate:"
	 * @param expr the whole predicate as written, used in messages and by describe()
	 */
	public static RateLimitSpec parse(String arg, String expr)
	{
		String[] tokens = arg.trim().split("\\s+");
		if (0 == tokens.length || 0 == tokens[0].length())
			throw new GuardConfigException("rate predicate needs <limit>/<window> in '" + expr + "'");

		int slash = tokens[0].indexOf('/');
		if (-1 == slash)
			throw new GuardConfigException("rate predicate needs <limit>/<window>, e.g. rate:100/10s, in '" + expr + "'");

		String limitText = tokens[0].substring(0, slash).trim(); // a count, or (cost=origin-time) a time - read below
		long windowMillis = parseWindow(tokens[0].substring(slash + 1).trim(), expr, "rate");

		String bucket = null;
		boolean toplevelOnly = true;
		RateKey key = null;
		RateOutcome countIf = null;
		String cost = null;

		for (int i = 1; i < tokens.length; i++)
		{
			String token = tokens[i];
			if (0 == token.length())
				continue;

			int eq = token.indexOf('=');
			if (-1 == eq)
				throw new GuardConfigException("unknown rate attribute '" + token + "' in '" + expr + "' (expected name=value)");

			String name = token.substring(0, eq).trim();
			String value = token.substring(eq + 1).trim();

			switch (name)
			{
			case "bucket":
				if (0 == value.length())
					throw new GuardConfigException("bucket needs a name in '" + expr + "'");
				bucket = value;
				break;

			case "scope":
				if ("toplevel".equals(value))
					toplevelOnly = true;
				else if ("all".equals(value))
					toplevelOnly = false;
				else
					throw new GuardConfigException("unknown scope '" + value + "' in '" + expr + "' (expected toplevel or all)");
				break;

			case "key":
				if (null != key)
					throw new GuardConfigException("key is repeated in '" + expr + "' - a counter has one key");
				key = RateKey.parse(value, expr);
				break;

			case "count-if":
				if (null != countIf)
					throw new GuardConfigException("count-if is repeated in '" + expr + "' - a counter counts one outcome:"
							+ " give the other its own rule and bucket");
				countIf = RateOutcome.parse(value, expr);
				break;

			case "cost":
				if (null != cost)
					throw new GuardConfigException("cost is repeated in '" + expr + "' - a counter adds one kind of amount");
				if (!COST_REQUEST.equals(value) && !COST_ORIGIN_TIME.equals(value) && !value.startsWith(COST_SCORE))
					throw new GuardConfigException("unknown cost '" + value + "' in '" + expr + "' (expected " + COST_REQUEST
							+ ", " + COST_ORIGIN_TIME + " or " + COST_SCORE + "<name>)");
				if (value.startsWith(COST_SCORE)
						&& !org.frontcache.guard.GuardScores.NAME.matcher(value.substring(COST_SCORE.length())).matches())
					throw new GuardConfigException("'" + value.substring(COST_SCORE.length()) + "' is not a score name in '"
							+ expr + "' (lower-case letters, digits and '-', starting with a letter)");
				cost = value;
				break;

			default:
				throw new GuardConfigException("unknown rate attribute '" + name + "' in '" + expr + "'");
			}
		}

		if (null != key && key.isClientChosen() && !toplevelOnly)
			throw new GuardConfigException("key=" + key + " counts what the client sends, so it counts client requests only -"
					+ " scope=all is refused in '" + expr + "' (an include re-enters with a copy of its page's request)");

		if (null != countIf && !toplevelOnly)
			throw new GuardConfigException("count-if=" + countIf + " counts what a client's request was answered, so it"
					+ " counts client requests only - scope=all is refused in '" + expr + "'");

		boolean originTime = COST_ORIGIN_TIME.equals(cost);
		if (originTime && !toplevelOnly)
			throw new GuardConfigException("cost=" + COST_ORIGIN_TIME + " counts what a client's request cost the origin,"
					+ " includes and all, so it counts client requests only - scope=all is refused in '" + expr + "'");

		String score = (null != cost && cost.startsWith(COST_SCORE)) ? cost.substring(COST_SCORE.length()) : null;
		if (null != score && !toplevelOnly)
			throw new GuardConfigException("cost=" + cost + " adds a score, and only a client's own requests are scored -"
					+ " scope=all is refused in '" + expr + "'");
		if (null != score && null != countIf)
			throw new GuardConfigException("cost=" + cost + " adds the score a request has when it arrives - it is not"
					+ " counted by the answer, so count-if=" + countIf + " is refused beside it in '" + expr + "'");

		int limit = originTime ? parseTimeLimit(limitText, expr) : parseLimit(limitText, expr);

		return new RateLimitSpec(limit, windowMillis, bucket, toplevelOnly, (null != key) ? key : RateKey.ADDRESS, countIf,
				originTime, score, expr);
	}

	/**
	 * A {@code cost=origin-time} limit - origin time per window: {@code 500ms}, {@code 20s}, {@code 2m}, at most
	 * {@value #MAX_TIME_LIMIT}. A bare number is refused: {@code rate:20/1m cost=origin-time} would read as 20 ms, which
	 * nobody means.
	 *
	 * @return the limit in milliseconds
	 */
	private static int parseTimeLimit(String text, String expr)
	{
		long multiplier;
		String amount;
		if (text.endsWith("ms")) {
			multiplier = 1L;
			amount = text.substring(0, text.length() - 2);
		} else if (text.endsWith("s")) {
			multiplier = 1000L;
			amount = text.substring(0, text.length() - 1);
		} else if (text.endsWith("m")) {
			multiplier = 60000L;
			amount = text.substring(0, text.length() - 1);
		} else {
			throw new GuardConfigException("with cost=" + COST_ORIGIN_TIME + " the limit is a time - write '" + text
					+ "' with its unit, e.g. rate:20s/1m, in '" + expr + "' (ms, s or m)");
		}

		long millis;
		try {
			millis = Long.parseLong(amount.trim()) * multiplier;
		} catch (NumberFormatException e) {
			throw new GuardConfigException("'" + text + "' is not a time in '" + expr + "' (e.g. 500ms, 20s, 2m)");
		}

		if (1 > millis)
			throw new GuardConfigException("rate limit must be at least 1ms in '" + expr + "'");
		if (WindowLimiter.MAX_LIMIT < millis)
			throw new GuardConfigException("a cost=" + COST_ORIGIN_TIME + " limit must be at most " + MAX_TIME_LIMIT + " ("
					+ WindowLimiter.MAX_LIMIT + "ms) in '" + expr + "' - the counter counts milliseconds in 20 bits");

		return (int) millis;
	}

	private static int parseLimit(String text, String expr)
	{
		int limit;
		try {
			limit = Integer.parseInt(text);
		} catch (NumberFormatException e) {
			if (text.matches("\\d+(ms|s|m)"))
				throw new GuardConfigException("'" + text + "' is a time - a time limit needs cost=" + COST_ORIGIN_TIME
						+ " in '" + expr + "'");
			throw new GuardConfigException("'" + text + "' is not a request count in '" + expr + "'");
		}

		if (1 > limit)
			throw new GuardConfigException("rate limit must be at least 1 in '" + expr + "'");

		// above this the packed counter saturates, so over-limit could never be detected
		if (WindowLimiter.MAX_LIMIT < limit)
			throw new GuardConfigException("rate limit must be at most " + WindowLimiter.MAX_LIMIT + " in '" + expr + "'");

		return limit;
	}

	/**
	 * {@code 10s}, {@code 1m}, {@code 2h} - and a bare unit means 1, so {@code s} is {@code 1s}. At most 1h. Shared by
	 * {@code rate:} and {@code pace:} (2.15.0), so the two read a window the same way.
	 *
	 * @param kind {@code rate} or {@code pace} - what the messages name
	 */
	public static long parseWindow(String text, String expr, String kind)
	{
		if (0 == text.length())
			throw new GuardConfigException(kind + " needs a window, e.g. " + kind + ":100/10s, in '" + expr + "'");

		char unit = text.charAt(text.length() - 1);
		String amount = text.substring(0, text.length() - 1).trim();

		long multiplier;
		switch (unit)
		{
		case 's':
			multiplier = 1000L;
			break;
		case 'm':
			multiplier = 60000L;
			break;
		case 'h':
			multiplier = 3600000L;
			break;
		default:
			throw new GuardConfigException(kind + " window unit must be s, m or h in '" + expr + "'");
		}

		long count = 1;
		if (0 < amount.length())
		{
			try {
				count = Long.parseLong(amount);
			} catch (NumberFormatException e) {
				throw new GuardConfigException("'" + amount + "' is not a window length in '" + expr + "'");
			}
		}

		if (1 > count)
			throw new GuardConfigException(kind + " window must be at least 1" + unit + " in '" + expr + "'");

		long windowMillis = count * multiplier;
		if (MAX_WINDOW_MILLIS < windowMillis)
			throw new GuardConfigException(kind + " window must be at most 1h in '" + expr + "'");

		return windowMillis;
	}

	/**
	 * @return a copy with the bucket resolved, called by the rule parser once the rule name is known
	 */
	public RateLimitSpec withDefaultBucket(String ruleName) {
		return (null != bucket) ? this
				: new RateLimitSpec(limit, windowMillis, ruleName, toplevelOnly, key, countIf, originTime, score, source);
	}

	public int getLimit() {
		return limit;
	}

	public long getWindowMillis() {
		return windowMillis;
	}

	public String getBucket() {
		return bucket;
	}

	public boolean isToplevelOnly() {
		return toplevelOnly;
	}

	/** @return what the counter counts a request by - {@link RateKey#ADDRESS} unless the predicate names a key */
	public RateKey getKey() {
		return key;
	}

	/**
	 * @return what the counter counts when it is deferred ({@code count-if=}, 2.16.0) - null for a counter of arrivals,
	 *         every rule before 2.16.0
	 */
	public RateOutcome getCountIf() {
		return countIf;
	}

	/**
	 * @return true when the request is counted after it was served - by its answer ({@code count-if=}) or by what it cost
	 *         the origin ({@code cost=origin-time}) - not on arrival
	 */
	public boolean isDeferred() {
		return null != countIf || originTime;
	}

	/** @return the score a {@code cost=score:<name>} counter adds - its name; null for any other counter */
	public String getScore() {
		return score;
	}

	/** @return true for {@code cost=origin-time}: a counted request adds the origin's milliseconds, and the limit is ms */
	public boolean isOriginTime() {
		return originTime;
	}

	/**
	 * @return what the bucket counts, as the registry and the parser compare it: {@value #COUNTS_REQUESTS} for arrivals,
	 *         the outcome's {@link RateOutcome#id()}, {@value #COST_ORIGIN_TIME}, or {@code origin-time+<outcome>} - part
	 *         of a bucket's identity, like its key
	 */
	public String countsId() {
		if (null != score)
			return COST_SCORE + score;
		if (originTime)
			return (null == countIf) ? COST_ORIGIN_TIME : COST_ORIGIN_TIME + "+" + countIf.id();
		return (null == countIf) ? COUNTS_REQUESTS : countIf.id();
	}

	/** @return what the {@code RateLimitExceeded} event says the bucket counts: requests, status, miss or origin-time */
	public String countsKind() {
		if (null != score)
			return COUNTS_SCORE;
		if (originTime)
			return COST_ORIGIN_TIME;
		return (null == countIf) ? COUNTS_REQUESTS : countIf.kind();
	}

	/** What a counter of arrivals counts - {@link #countsId()} of every rule without {@code count-if=}. */
	public static final String COUNTS_REQUESTS = "requests";

	public String getSource() {
		return source;
	}

}
