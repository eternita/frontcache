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
package org.frontcache.plugin.event;

import java.util.List;

/**
 * A guard rule matched a request and acted on it ({@code rejected} / {@code redirected} / {@code challenged} - a
 * {@code challenge} rule's redirect to its provider's page, also a {@link ChallengeIssued}), or matched as a dry run
 * ({@code dry-run}, status 0 - a challenge rule whose provider is absent included). An {@code allow} rule's match is
 * not an event: it is the request being served.
 *
 * @param requestId   the request's id, or null
 * @param rule        the rule's name
 * @param disposition {@code rejected}, {@code redirected}, {@code challenged} or {@code dry-run}
 * @param status      the status the node answered with; 0 for a dry run
 * @param uri         host + path + query as the request carried them, truncated to {@value FcEvent#MAX_URI_LENGTH}
 * @param clientType  the bots.conf verdict's root - {@code bot} or {@code guest}; may be null
 * @param clientKey   the address the rate limiter counts this client by; personal data, see {@link FcEvent}
 * @param visitorType the bots.conf verdict as written - a declared type ({@code customer}), else {@code clientType};
 *                    may be null (2.13.0)
 * @param delayMillis how long the node held the answer before sending it ({@code delay:<d> => ...}, 2.15.0); 0 for an
 *                    answer sent at once and for a dry run. The event is published once the answer is written, so a
 *                    held one arrives this much after the request did
 * @param tlsFingerprint the visitor's TLS fingerprint (a JA4) as the node resolved it from a trusted proxy, or null -
 *                    none configured, sent or trusted (2.16.0). A software stack shared by every user of it, never a
 *                    person: a key to alert on, never one to ban
 * @param scoredBy    for a rule reading a score ({@code score:<name>>=<n>}, {@code cost=score:<name>} - 2.16.0): the
 *                    score rules that added to it on this request, in order - why it matched; empty for any other rule.
 *                    For a {@code cost=score:} rule it explains this request, not the window's total
 */
public record GuardMatched(long time, String node, String site, String requestId, String rule, String disposition,
		int status, String uri, String clientType, String clientKey, String visitorType, long delayMillis,
		String tlsFingerprint, List<String> scoredBy) implements FcEvent {

	public static final String TYPE = "guard.matched";

	public GuardMatched {
		scoredBy = (null == scoredBy) ? List.of() : List.copyOf(scoredBy);
	}

	/** The constructor before {@code scoredBy}: a rule that reads no score. */
	public GuardMatched(long time, String node, String site, String requestId, String rule, String disposition,
			int status, String uri, String clientType, String clientKey, String visitorType, long delayMillis,
			String tlsFingerprint) {
		this(time, node, site, requestId, rule, disposition, status, uri, clientType, clientKey, visitorType, delayMillis,
				tlsFingerprint, List.of());
	}

	/** The constructor before {@code tlsFingerprint}: a request with no fingerprint. */
	public GuardMatched(long time, String node, String site, String requestId, String rule, String disposition,
			int status, String uri, String clientType, String clientKey, String visitorType, long delayMillis) {
		this(time, node, site, requestId, rule, disposition, status, uri, clientType, clientKey, visitorType, delayMillis,
				null);
	}

	/** The constructor before {@code delayMillis}: an answer sent at once. */
	public GuardMatched(long time, String node, String site, String requestId, String rule, String disposition,
			int status, String uri, String clientType, String clientKey, String visitorType) {
		this(time, node, site, requestId, rule, disposition, status, uri, clientType, clientKey, visitorType, 0);
	}

	/** The constructor before {@code visitorType}: a request of a root type, {@code visitorType} = {@code clientType}. */
	public GuardMatched(long time, String node, String site, String requestId, String rule, String disposition,
			int status, String uri, String clientType, String clientKey) {
		this(time, node, site, requestId, rule, disposition, status, uri, clientType, clientKey, clientType);
	}

	@Override
	public String type() {
		return TYPE;
	}
}
