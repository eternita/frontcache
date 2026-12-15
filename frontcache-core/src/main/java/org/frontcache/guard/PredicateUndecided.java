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

/**
 * Thrown by a predicate that has no answer for this request. It is not {@code false}: negation passes it on untouched,
 * and the rule it is in ({@link GuardRule#matches}, {@code BotRule.matches}) does not match. So a negated predicate
 * with no answer is never "true".
 *
 * <p>Two kinds, one shared stackless instance each - thrown on the request thread, possibly for every request:
 * <ul>
 * <li>{@link #INSTANCE}, an <b>error</b>: a plugin's {@code ext:} predicate that threw, is switched off for going over
 *     its budget, or that no started plugin offers. The Guard card counts a rule error.</li>
 * <li>{@link #NO_VALUE}: the request carries nothing for the predicate to read - a {@code ja4} predicate on a request
 *     with no trusted fingerprint (plain HTTP, an include, a terminator that does not fingerprint). Not an error:
 *     on such a node it is most requests.</li>
 * </ul>
 */
public final class PredicateUndecided extends RuntimeException {

	private static final long serialVersionUID = 1L;

	/** A plugin's predicate had no answer - an error. */
	public static final PredicateUndecided INSTANCE = new PredicateUndecided("undecided", true);

	/** The request has no value for the predicate - not an error. */
	public static final PredicateUndecided NO_VALUE = new PredicateUndecided("no value", false);

	private final boolean error;

	private PredicateUndecided(String message, boolean error) {
		super(message, null, false, false);
		this.error = error;
	}

	/** Whether it is counted as a rule error - true for a plugin's predicate, false for a request with no value. */
	public boolean isError() {
		return error;
	}
}
