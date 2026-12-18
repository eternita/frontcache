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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * One entry of the {@link GuardJournal} (2.17.0) - a guard answer or a challenge result - as the journal keeps
 * it and as {@code guard-lookup} sends it: immutable, flat, built once on the answer's path from values that path has
 * already computed. Like {@link GuardRuleEntry}, it is the wire's type as well as the node's.
 *
 * <p>Less than the failed-requests line, on purpose: the <b>path without its query</b> (a query can carry a
 * password-reset token or an e-mail address, and a console shows this entry to a viewer - the log keeps the whole URL
 * for whoever has the shell), the path and the user agent bounded, and no header value but the user agent.
 *
 * @param time           the node's wall clock when the answer was sent (or the result was told), millis
 * @param kind           {@link #ANSWER} or {@link #CHALLENGE_RESULT}; a failed-requests line {@code guard-lookup}'s
 *                       {@code day=} found also {@link #DRY_RUN} or {@link #FAILED}
 * @param requestId      the request id - the one on the block page, the header and the log line
 * @param requestType    {@code toplevel} or {@code include}
 * @param address        the resolved client address (the one rules and the limiter key by), or null when unresolved
 * @param method         the HTTP method, or null
 * @param host           the request's host
 * @param path           the path, without the query, at most {@link GuardJournal#MAX_PATH} characters
 * @param rule           the rule that answered (its log name); for a challenge result, null
 * @param disposition    {@code rejected}, {@code redirected}, {@code challenged}; for a challenge result, null
 * @param status         the answer's status; 0 for a challenge result
 * @param heldMillis     how long the answer was held ({@code delay:<d> => ...}); 0 at once
 * @param provider       the challenge provider - of a challenge answer, or of the result
 * @param outcome        a challenge result's {@code pass} / {@code fail} / {@code error}; a {@link #FAILED} line's
 *                       reason; null for an answer
 * @param guard          every rule that matched the request - the request log's guard column
 * @param clientType     the client type
 * @param clientTypeRule the bots.conf rule that decided it
 * @param visitorType    the visitor type
 * @param userAgent      the user agent, at most {@link GuardJournal#MAX_USER_AGENT} characters
 * @param tlsFingerprint the JA4 the node resolved from a trusted proxy, or null
 * @param page           whether the answer was the rule's block page ({@code reject:<status> @pages/<file>});
 *                       always false for a log line - the log does not say
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record GuardJournalEntry(long time, String kind, String requestId, String requestType, String address,
		String method, String host, String path, String rule, String disposition, int status, long heldMillis,
		String provider, String outcome, String guard, String clientType, String clientTypeRule, String visitorType,
		String userAgent, String tlsFingerprint, boolean page) {

	/** A guard answer: reject, redirect or challenge, at once or held. */
	public static final String ANSWER = "answer";

	/** A challenge plugin's verdict on an answer to a challenge, as the node's evidence signer was told it. */
	public static final String CHALLENGE_RESULT = "challenge-result";

	/**
	 * A dry-run rule's match - never journaled; only a failed-requests line found by {@code guard-lookup}'s {@code day=}
	 * ({@link GuardLogSearch}) is one. {@code heldMillis} is the hold the rule would have applied.
	 */
	public static final String DRY_RUN = "dry-run";

	/**
	 * Any other failed-requests line found by {@code day=} - a fallback, a failed plugin-served answer: {@code outcome}
	 * is its reason ({@code timeout}, {@code plugin:<id>}), {@code disposition} the log's is-cached column, {@code rule}
	 * null.
	 */
	public static final String FAILED = "failed";
}
