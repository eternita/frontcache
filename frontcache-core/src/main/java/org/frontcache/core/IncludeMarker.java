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
package org.frontcache.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Locale;
import java.util.concurrent.atomic.LongAdder;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.apache.hc.core5.http.HttpRequest;
import org.frontcache.FCConfig;
import org.slf4j.Logger;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Whether a request that says it comes from a Frontcache - {@code x-frontcache-request-id}, and with it
 * {@code x-frontcache-include-level} - is believed (2.17.0). The two headers make a request an {@code <fc:include>}, which
 * the guard treats as a fragment of a page another rule already decided: no {@code challenge}, no default-scope
 * {@code rate:}, no {@code pace:} or {@code delay:}, no {@code score}, {@code mark} or {@code trap}. Until 2.17.0 any
 * client could send them; on a production edge one header skipped the presence gate, every challenge and every rate
 * limit.
 *
 * <p>The marker is believed only with proof that a Frontcache sent it:
 * <ol>
 * <li>the chain's edge token ({@link EdgeToken#isValid}) - a chain and a load-balanced filter fleet;</li>
 * <li>this process's own token ({@value FCHeaders#X_FRONTCACHE_SELF}): 256 random bits made at start, held in memory,
 * stamped by {@link #stamp} on every origin call - to the origin host only, as {@link EdgeToken#stamp} is - so a
 * filter-mode node's include fetch, which re-enters the same node, needs no configuration;</li>
 * <li>an edge-mode include fetch's proof ({@value FCHeaders#X_FRONTCACHE_INCLUDE_PROOF}): an HMAC of its request id and
 * an expiry with the edge token ({@link #proof}). Edge mode fetches through the CDN, where the raw token must never go;
 * a proof shows the sender held it, for that request id, for a minute.</li>
 * </ol>
 * Anything else is a top-level request with a fresh id ({@code FrontCacheEngine.init}): the client's id is not adopted,
 * so it is never echoed on a response, a block page or a log line as if a node had made it, and the attempt is counted
 * ({@link #forged}, {@code frontcache_forged_include_total}).
 *
 * <p>{@value #MODE_PROPERTY} is the transition setting: {@code verified} (the default, the rules above),
 * {@code trusted-peer} (also a socket peer in {@code front-cache.client-ip.trusted-proxies} - for a chain without an edge
 * token while one is rolled out; open behind any proxy that forwards client headers) and {@code any} (before 2.17.0).
 */
public final class IncludeMarker {

	public static final String MODE_PROPERTY = "front-cache.include-marker";

	/** How long an edge-mode proof is good for, in seconds. */
	static final long PROOF_TTL_SECONDS = 60;

	/** Clock skew between two nodes a proof's expiry may carry beyond {@link #PROOF_TTL_SECONDS}. */
	static final long PROOF_SKEW_SECONDS = 30;

	public enum Mode {
		VERIFIED("verified"), TRUSTED_PEER("trusted-peer"), ANY("any");

		private final String label;

		Mode(String label) {
			this.label = label;
		}

		public String label() {
			return label;
		}

		/** @return the mode named, or null for anything else */
		static Mode of(String value) {
			if (null == value || 0 == value.trim().length())
				return VERIFIED;
			String v = value.trim().toLowerCase(Locale.ROOT);
			for (Mode mode : values())
				if (mode.label.equals(v))
					return mode;
			return null;
		}
	}

	private static final String SELF = newSelfToken();

	private static final LongAdder FORGED = new LongAdder();

	private IncludeMarker() {
	}

	private static String newSelfToken() {
		byte[] bytes = new byte[32];
		new SecureRandom().nextBytes(bytes);
		return HexFormat.of().formatHex(bytes);
	}

	/** @return the configured mode; an unknown value is {@code verified}, the safe one, said at startup */
	public static Mode mode() {
		Mode mode = Mode.of(FCConfig.getProperty(MODE_PROPERTY, ""));
		return (null != mode) ? mode : Mode.VERIFIED;
	}

	/**
	 * Puts this process's token on an outgoing request addressed to {@code front-cache.origin-host} - the one place a
	 * request of ours can come back to this process (filter mode). Replaces any value already there.
	 */
	public static void stamp(HttpRequest request, String targetHost)
	{
		if (null == request || null == targetHost || !targetHost.equalsIgnoreCase(EdgeToken.originHost()))
			return;
		request.setHeader(FCHeaders.X_FRONTCACHE_SELF, SELF);
	}

	/**
	 * @param edgeTokenValid what {@code init()} already concluded of the edge token
	 * @return true when this request's {@code x-frontcache-request-id} / {@code x-frontcache-include-level} may be
	 *         believed - see the class comment
	 */
	public static boolean isBelieved(HttpServletRequest request, boolean edgeTokenValid)
	{
		Mode mode = mode();
		if (Mode.ANY == mode || edgeTokenValid)
			return true;
		if (null == request)
			return false;
		try {
			if (equal(SELF, request.getHeader(FCHeaders.X_FRONTCACHE_SELF)))
				return true;
			if (isValidProof(request.getHeader(FCHeaders.X_FRONTCACHE_INCLUDE_PROOF),
					request.getHeader(FCHeaders.X_FRONTCACHE_REQUEST_ID), System.currentTimeMillis() / 1000))
				return true;
			return Mode.TRUSTED_PEER == mode && ClientIpResolver.getInstance().isTrustedPeer(request);
		} catch (Exception e) {
			return false; // a recycled request - not believed
		}
	}

	/**
	 * An edge-mode include fetch's proof: {@code <expiry>.<hex HMAC-SHA256(edge token, "include|<request id>|<expiry>")>}.
	 *
	 * @return the proof, or null on a node with no edge token - its includes are then believed nowhere but here
	 */
	public static String proof(String requestId, long nowSeconds)
	{
		String token = EdgeToken.configured();
		if (0 == token.length() || null == requestId)
			return null;
		long expiry = nowSeconds + PROOF_TTL_SECONDS;
		return expiry + "." + mac(token, requestId, expiry);
	}

	static boolean isValidProof(String presented, String requestId, long nowSeconds)
	{
		if (null == presented || null == requestId)
			return false;
		int dot = presented.indexOf('.');
		if (dot < 1)
			return false;
		long expiry;
		try {
			expiry = Long.parseLong(presented.substring(0, dot));
		} catch (NumberFormatException e) {
			return false;
		}
		if (expiry < nowSeconds || expiry > nowSeconds + PROOF_TTL_SECONDS + PROOF_SKEW_SECONDS)
			return false;
		String mac = presented.substring(dot + 1);

		String current = EdgeToken.configured();
		if (0 == current.length())
			return false;
		// both compared, always, as EdgeToken does - the rotation's overlap
		boolean matchesCurrent = equal(mac(current, requestId, expiry), mac);
		String previous = EdgeToken.previous();
		boolean matchesPrevious = (0 < previous.length()) && equal(mac(previous, requestId, expiry), mac);
		return matchesCurrent || matchesPrevious;
	}

	private static String mac(String key, String requestId, long expiry)
	{
		try {
			Mac hmac = Mac.getInstance("HmacSHA256");
			hmac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
			return HexFormat.of().formatHex(hmac.doFinal(("include|" + requestId + "|" + expiry).getBytes(StandardCharsets.UTF_8)));
		} catch (Exception e) {
			throw new IllegalStateException("HmacSHA256 is not available", e); // every JDK has it
		}
	}

	private static boolean equal(String expected, String presented)
	{
		if (null == presented)
			return false;
		return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), presented.trim().getBytes(StandardCharsets.UTF_8));
	}

	/** A request whose marker was not believed - counted, {@code frontcache_forged_include_total}. */
	public static void forged() {
		FORGED.increment();
	}

	/** @return requests whose marker was not believed, since start */
	public static long forgedCount() {
		return FORGED.sum();
	}

	/** Says once, at startup, what this node believes - and warns where that is open. */
	public static void logConfiguration(Logger logger, boolean edgeModeIncludes)
	{
		String configured = FCConfig.getProperty(MODE_PROPERTY, "");
		if (null == Mode.of(configured))
			logger.warn(MODE_PROPERTY + "=" + configured + " is not one of verified, trusted-peer, any - using verified");

		switch (mode())
		{
		case ANY:
			logger.warn(MODE_PROPERTY + "=any: every client may make its request an include by sending"
					+ " x-frontcache-request-id, and an include skips challenge, rate:, pace:, delay:, score, mark and trap"
					+ " rules - for a migration only");
			break;
		case TRUSTED_PEER:
			logger.warn(MODE_PROPERTY + "=trusted-peer: a request from a trusted proxy is believed to be an include"
					+ " - a proxy that forwards client headers (nginx, a CDN) lets every client make one; set "
					+ EdgeToken.EDGE_TOKEN_PROPERTY + " on every node of the chain and remove the setting");
			break;
		default:
			logger.info("Include marker: believed with the edge token, this node's own token or an include proof"
					+ " (" + MODE_PROPERTY + "=verified)");
		}

		if (edgeModeIncludes && !EdgeToken.isConfigured())
			logger.warn("include-fetch-target=edge without " + EdgeToken.EDGE_TOKEN_PROPERTY + ": an include fetched"
					+ " through the CDN cannot prove it is a node's, so it is served as a client request - set the token,"
					+ " or fetch includes from the origin (include-fetch-target=origin, the default)");
	}
}
