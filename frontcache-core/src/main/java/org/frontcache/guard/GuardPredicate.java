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
 * One condition of a guard rule (e.g. "uri~^/admin/", "!cookie:hruc").
 *
 * Implementations run on the request thread for every request, before cache and origin, so they
 * must be cheap and must never throw - except {@link PredicateUndecided}, the answer of a predicate that has none
 * ({@link #mayHaveNoAnswer()}); any other predicate that cannot decide returns false.
 */
public interface GuardPredicate {

	/**
	 * @param context request context - may carry a null servlet request (async include, or a
	 *                synthetic probe context used for startup loop detection)
	 * @return true when this condition holds for the request
	 */
	boolean test(RequestContext context);

	/**
	 * @return the predicate as written in guard-rules.conf (used by logs and the admin API)
	 */
	String describe();

	/**
	 * Whether a plugin answers this predicate ({@code ext:}, negated or not) - code the node does not own, which may
	 * have no answer ({@link PredicateUndecided}). An {@code allow} rule naming one must say {@code on-error=allow}.
	 */
	default boolean isPluginPredicate() {
		return null != pluginPredicate();
	}

	/** The plugin's predicate this one is, or negates; null for a core predicate. */
	default ExtPredicate pluginPredicate() {
		return null;
	}

	/**
	 * Whether this predicate may have no answer for a request ({@link PredicateUndecided}) - a plugin's {@code ext:},
	 * or a {@code ja4} predicate on a request without a trusted fingerprint. An {@code allow} rule naming one must say
	 * {@code on-error=allow}: the exemption stops applying to such a request.
	 */
	default boolean mayHaveNoAnswer() {
		return isPluginPredicate();
	}

	/**
	 * Whether this is a positive {@code ja4} predicate - which an {@code allow} rule may never name: a browser's
	 * fingerprint is anyone's to claim (curl-impersonate, uTLS, a real headless browser), so an exemption on one is
	 * anyone's too. A negated one is false here.
	 */
	default boolean isFingerprintExemption() {
		return false;
	}

	/**
	 * Whether this is a {@code client-ip:} predicate whose blocks hold {@code address} - negated or not, so a
	 * {@code !client-ip:} names it too (2.17.0, the {@code guard-lookup} management action). Only this predicate
	 * is asked: the rule may need others to match, so a caller says <i>named by</i>, never <i>matches</i>. Never reads a
	 * request; false for every other predicate.
	 *
	 * @param address a canonical address
	 */
	default boolean namesAddress(String address) {
		return false;
	}

	/**
	 * The score this predicate reads ({@code score:<name>>=<n>}, negated or not - ideas O3), or null. The parser checks
	 * that every score read is added to by a rule above the reader, and the request log names its contributors when the
	 * reader matched.
	 */
	default String readsScore() {
		return null;
	}

}
