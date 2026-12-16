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

import org.frontcache.core.RequestContext;

/**
 * {@code score:<name>>=<n>} (ideas O3) - true when the request's score {@code <name>}, the sum of the weights of the
 * {@code score} rules above that matched it, is at least {@code n}. No counter and no memory: it is how "weak signals
 * only in pairs" is written - two signals of 2 each reach {@code >=4}, one alone never does. Negated, it is "below".
 *
 * A probe and an include are scored by nobody ({@link GuardRuleEngine#evaluate}), so they read 0 here.
 */
public final class ScorePredicate implements GuardPredicate {

	/** The highest threshold - generous for a hand-written file, and far from an int's end. */
	public static final int MAX_THRESHOLD = 10_000;

	private static final String GE = ">=";

	private final String expression;
	private final String name;
	private final int threshold;

	private ScorePredicate(String expression, String name, int threshold) {
		this.expression = expression;
		this.name = name;
		this.threshold = threshold;
	}

	/**
	 * @param arg  what follows {@code score:} - {@code <name>>=<n>}
	 * @param expr the predicate as written, for messages and {@link #describe}
	 */
	static ScorePredicate parse(String arg, String expr)
	{
		int ge = arg.indexOf(GE);
		if (-1 == ge)
			throw new GuardConfigException("score predicate needs <name>" + GE + "<n>, e.g. score:suspicion" + GE
					+ "4, in '" + expr + "' - for 'below', negate it: !score:suspicion" + GE + "4");

		String name = arg.substring(0, ge).trim();
		if (!GuardScores.NAME.matcher(name).matches())
			throw new GuardConfigException("'" + name + "' is not a score name in '" + expr
					+ "' (lower-case letters, digits and '-', starting with a letter)");

		String number = arg.substring(ge + GE.length()).trim();
		int threshold;
		try {
			threshold = Integer.parseInt(number);
		} catch (NumberFormatException e) {
			throw new GuardConfigException("'" + number + "' is not a whole number in '" + expr + "'");
		}
		if (1 > threshold || MAX_THRESHOLD < threshold)
			throw new GuardConfigException("a score threshold is 1.." + MAX_THRESHOLD + ", got " + threshold + " in '"
					+ expr + "'");

		return new ScorePredicate(expr, name, threshold);
	}

	@Override
	public boolean test(RequestContext context) {
		return GuardScores.total(context, name) >= threshold;
	}

	@Override
	public String describe() {
		return expression;
	}

	@Override
	public String readsScore() {
		return name;
	}

	public int getThreshold() {
		return threshold;
	}
}
