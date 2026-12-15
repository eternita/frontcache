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

import java.util.Enumeration;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;

import org.frontcache.FCConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The visitor's TLS fingerprint (JA4, FoxIO's TLS-client method) - as the hop that terminated the visitor's TLS
 * computed it and forwarded it in a header. The node never computes one: it reads the header named by
 * {@value #HEADER_PROPERTY}, and believes it only from a peer in {@code front-cache.client-ip.trusted-proxies}, exactly
 * as {@link ClientIpResolver} believes {@code X-Forwarded-For}.
 *
 * <p>Resolved once per request in {@code FrontCacheEngine.init()} into one of five {@link State states}; only
 * {@link State#PRESENT} carries a value, and only that value is ever read by anything - the {@code ja4:} / {@code ja4~}
 * predicates, the request log, a plugin's view. The raw header is hidden from every other reader: {@code header:} on
 * its name is refused at load, and a plugin's views answer null for it. Any path that reads the raw header would let
 * a client that reaches the node choose its own fingerprint.
 *
 * <p>Three things are silent when broken:
 * <ul>
 * <li><b>No default header.</b> A node that guessed one would believe it from a trusted proxy that never sets it and
 *     never strips it - i.e. from the client, through that proxy.</li>
 * <li><b>A value is a JA4 or it is nothing</b> ({@link #normalise}): a JA3, a raw {@code JA4_r}, an original-order
 *     {@code JA4_o}, a truncated or an over-long header is {@link State#MALFORMED} and dropped - never a prefix
 *     compared on it. No regex runs on an attacker's unbounded header.</li>
 * <li><b>Only a top-level request has one.</b> A warm request is the node's own loopback, an include's headers are
 *     the page's node's - both {@link State#ABSENT}, which no {@code ja4} predicate matches, negated or not.</li>
 * </ul>
 */
public final class TlsFingerprint {

	/** The header the TLS terminator puts the visitor's JA4 in. Unset (the default): the node reads none. */
	public static final String HEADER_PROPERTY = "front-cache.tls-fingerprint.header";

	private static final Logger logger = LoggerFactory.getLogger(TlsFingerprint.class);

	/** {@code a_b_c}: version, SNI, counts and ALPN; then two truncated SHA-256s. Lower case, 36 characters. */
	static final Pattern JA4 = Pattern.compile("[tqd][0-9a-z]{2}[di][0-9]{4}[0-9a-z]{2}_[0-9a-f]{12}_[0-9a-f]{12}");

	/** The length of a JA4. */
	public static final int LENGTH = 36;

	/** A header value longer than this is not trimmed or compared - malformed at once. */
	static final int MAX_RAW_LENGTH = 64;

	/** A header name: an HTTP token. */
	private static final Pattern HEADER_NAME = Pattern.compile("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,128}");

	/** What became of a request's fingerprint. Only {@link #PRESENT} carries a value. */
	public enum State {
		/** No header is configured: the node reads no fingerprint. */
		UNCONFIGURED("unconfigured"),
		/** The header is not there - plain HTTP, a terminator that does not fingerprint, an include, a warm request. */
		ABSENT("absent"),
		/** The header came from a peer that is not a trusted proxy: dropped, never read. */
		UNTRUSTED("untrusted"),
		/** The header came from a trusted proxy and is not a JA4: dropped, never read. */
		MALFORMED("malformed"),
		/** A JA4, from a trusted proxy. */
		PRESENT("present");

		private final String label;

		State(String label) {
			this.label = label;
		}

		/** The {@code state} label of {@code frontcache_tls_fingerprint_requests_total}. */
		public String label() {
			return label;
		}
	}

	/** One request's answer. */
	public record Resolved(State state, String value) {

		static final Resolved UNCONFIGURED = new Resolved(State.UNCONFIGURED, null);
		static final Resolved ABSENT = new Resolved(State.ABSENT, null);
		static final Resolved UNTRUSTED = new Resolved(State.UNTRUSTED, null);
		static final Resolved MALFORMED = new Resolved(State.MALFORMED, null);
	}

	// process-wide, like the other per-request counters: they outlive a reload of the engine
	private static final LongAdder[] COUNTS = new LongAdder[State.values().length];
	static {
		for (int i = 0; i < COUNTS.length; i++)
			COUNTS[i] = new LongAdder();
	}

	private static final long MALFORMED_LOG_INTERVAL_MILLIS = 60_000;
	private static final AtomicLong lastMalformedLog = new AtomicLong(0);

	private static volatile TlsFingerprint instance;

	/** The configured header, or null - none. */
	private final String headerName;

	/** @param headerName the header to read; null or blank - none */
	public TlsFingerprint(String headerName) {
		this.headerName = (null == headerName || headerName.isBlank()) ? null : headerName.trim();
	}

	/** @return the node's, built from the configuration on first use */
	public static TlsFingerprint getInstance() {
		TlsFingerprint current = instance;
		if (null == current) {
			synchronized (TlsFingerprint.class) {
				current = instance;
				if (null == current)
					current = instance = fromConfig(false);
			}
		}
		return current;
	}

	/**
	 * Re-reads the configuration - from {@code GuardRuleEngine.load}, right after {@code ClientIpResolver.reload()},
	 * so the trust it depends on is the one the rules are loaded with.
	 */
	public static void reload() {
		instance = fromConfig(true);
	}

	/** For tests: installs one without going through FCConfig; null - the configuration's, at the next use. */
	public static void install(TlsFingerprint fingerprint) {
		instance = fingerprint;
	}

	private static TlsFingerprint fromConfig(boolean warn) {
		String name = FCConfig.getProperty(HEADER_PROPERTY, "");
		name = (null == name) ? "" : name.trim();
		if (name.isEmpty())
			return new TlsFingerprint(null);

		if (!HEADER_NAME.matcher(name).matches() || name.toLowerCase(Locale.ROOT).startsWith("x-frontcache-")) {
			logger.error("{} = '{}' is not a header a TLS terminator can set - no fingerprint will be read", HEADER_PROPERTY,
					printable(name));
			return new TlsFingerprint(null);
		}

		if (warn && !ClientIpResolver.getInstance().hasTrustedProxies())
			logger.warn("{} = {}, but no peer is trusted ({} is empty) - no fingerprint will be read, and every ja4 rule"
					+ " has no answer", HEADER_PROPERTY, name, ClientIpResolver.TRUSTED_PROXIES_PROPERTY);
		else if (warn)
			logger.info("TLS fingerprint: read from {} sent by a trusted proxy", name);
		return new TlsFingerprint(name);
	}

	/** Whether a header is configured. */
	public boolean isConfigured() {
		return null != headerName;
	}

	/** The configured header, or null. */
	public String headerName() {
		return headerName;
	}

	/** Whether a header name is the configured one, compared case-insensitively. False when none is configured. */
	public boolean isHeader(String name) {
		return null != headerName && null != name && headerName.equalsIgnoreCase(name.trim());
	}

	/** Whether this node's configured fingerprint header is this name - the node's current configuration. */
	public static boolean isFingerprintHeader(String name) {
		return getInstance().isHeader(name);
	}

	/**
	 * Resolves the fingerprint of a request and counts it.
	 *
	 * @param request   the servlet request, still live
	 * @param resolver  who decides whether the peer is trusted
	 * @param toplevel  a request of a visitor - neither an include nor a warm request; anything else is
	 *                  {@link State#ABSENT} and is not counted
	 */
	public Resolved resolve(HttpServletRequest request, ClientIpResolver resolver, boolean toplevel) {
		Resolved resolved = resolveUncounted(request, resolver, toplevel);
		if (toplevel && State.UNCONFIGURED != resolved.state())
			COUNTS[resolved.state().ordinal()].increment();
		return resolved;
	}

	Resolved resolveUncounted(HttpServletRequest request, ClientIpResolver resolver, boolean toplevel) {
		if (null == headerName)
			return Resolved.UNCONFIGURED;
		if (!toplevel || null == request)
			return Resolved.ABSENT;

		String value;
		boolean several;
		try {
			Enumeration<String> values = request.getHeaders(headerName);
			if (null == values || !values.hasMoreElements())
				return Resolved.ABSENT;
			value = values.nextElement();
			several = values.hasMoreElements();
		} catch (RuntimeException e) {
			return Resolved.ABSENT; // a recycled request
		}
		if (null == value || (value.isBlank() && !several))
			return Resolved.ABSENT;

		if (null == resolver || !resolver.isTrustedPeer(request))
			return Resolved.UNTRUSTED;

		String normalised = several ? null : normalise(value);
		if (null == normalised) {
			logMalformed(several ? value + ", ..." : value);
			return Resolved.MALFORMED;
		}
		return new Resolved(State.PRESENT, normalised);
	}

	/**
	 * A header value as a JA4: trimmed, lower-cased, then exactly {@code [tqd][0-9a-z]{2}[di]\d{4}[0-9a-z]{2}_<12
	 * hex>_<12 hex>}. The version and ALPN positions take any two characters of the class, so a future TLS version or
	 * an ALPN rendered in hex is not malformed.
	 *
	 * @return the normalised value, or null when it is not a JA4 (a value over 64 characters is not even trimmed)
	 */
	public static String normalise(String value) {
		if (null == value || value.length() > MAX_RAW_LENGTH)
			return null;
		String candidate = value.trim().toLowerCase(Locale.ROOT);
		if (LENGTH != candidate.length() || !JA4.matcher(candidate).matches())
			return null;
		return candidate;
	}

	private void logMalformed(String value) {
		long now = System.currentTimeMillis();
		long last = lastMalformedLog.get();
		if (now - last < MALFORMED_LOG_INTERVAL_MILLIS || !lastMalformedLog.compareAndSet(last, now))
			return;
		logger.warn("{} from a trusted proxy is not a JA4 - dropped (one line a minute at most): '{}'", headerName,
				printable(value));
	}

	/** At most 64 printable ASCII characters of a value - a header could carry anything. */
	static String printable(String value) {
		if (null == value)
			return "";
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < value.length() && sb.length() < MAX_RAW_LENGTH; i++) {
			char c = value.charAt(i);
			sb.append((c >= 0x20 && c < 0x7f) ? c : '?');
		}
		if (value.length() > sb.length())
			sb.append("...");
		return sb.toString();
	}

	/** Top-level requests counted in a state since the process started; 0 for {@link State#UNCONFIGURED}. */
	public static long count(State state) {
		return COUNTS[state.ordinal()].sum();
	}

	/** For tests: forgets the counts. */
	public static void resetCounts() {
		for (LongAdder count : COUNTS)
			count.reset();
		lastMalformedLog.set(0);
	}
}
