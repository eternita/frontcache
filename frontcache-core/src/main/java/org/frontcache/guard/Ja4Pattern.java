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
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

import org.frontcache.core.TlsFingerprint;

/**
 * One pattern of a {@code ja4:} predicate or a fingerprint list: {@code <a>[_<b>_<c>]}, each part exact, {@code *} or
 * a prefix ending in {@code *}. One part is shorthand for {@code <a>_*_*}.
 *
 * <pre>
 * t13d1516h2_8daaf6152771_02713d6af862     exactly one stack
 * t12*                                      offers nothing newer than TLS 1.2
 * *_8daaf6152771_*                          one cipher list, any extensions
 * </pre>
 *
 * Refused, never half-read: an exact part of the wrong shape (a 32-hex JA3, a raw {@code JA4_r} with its commas), two
 * or more than three parts, an empty part, a {@code *} inside a part, and a pattern that is only wildcards - it would
 * mean "has a fingerprint", and no fingerprint is no answer, not false. Upper case is lower-cased.
 */
public final class Ja4Pattern {

	/** The length of each part of a JA4: {@code a} 10, {@code b} and {@code c} 12. */
	private static final int[] LENGTHS = { 10, 12, 12 };

	/** Where each part starts in a 36-character JA4. */
	private static final int[] OFFSETS = { 0, 11, 24 };

	private final String written;
	/** Per part: null - any; else the exact part or (with {@link #prefix}) its prefix. */
	private final String[] parts;
	private final boolean[] prefix;

	private Ja4Pattern(String written, String[] parts, boolean[] prefix) {
		this.written = written;
		this.parts = parts;
		this.prefix = prefix;
	}

	/**
	 * @param text one pattern as written
	 * @return the pattern
	 * @throws IllegalArgumentException naming what is wrong with it
	 */
	public static Ja4Pattern parse(String text) {
		String pattern = (null == text) ? "" : text.trim().toLowerCase(Locale.ROOT);
		if (pattern.isEmpty())
			throw new IllegalArgumentException("an empty JA4 pattern");
		if (pattern.length() > 64)
			throw new IllegalArgumentException("'" + cut(pattern) + "' is not a JA4 pattern - a JA4 is 36 characters");

		String[] written = pattern.split("_", -1);
		if (1 != written.length && 3 != written.length)
			throw new IllegalArgumentException("'" + pattern + "' is not a JA4 pattern - expected <a>_<b>_<c> or the one"
					+ " part <a>, each part exact, * or a prefix ending in *"
					+ (written.length > 3 ? " (a JA4_r or JA4_o raw string is not a JA4)" : ""));

		String[] parts = new String[3];
		boolean[] prefix = new boolean[3];
		boolean exact = false;
		for (int i = 0; i < 3; i++) {
			String part = (i < written.length) ? written[i] : "*";
			if (part.isEmpty())
				throw new IllegalArgumentException("'" + pattern + "' has an empty part - write * for any");
			if ("*".equals(part))
				continue;
			int star = part.indexOf('*');
			if (-1 < star && star != part.length() - 1)
				throw new IllegalArgumentException("'" + pattern + "' has a * inside a part - only a prefix ending in * is"
						+ " a wildcard");
			boolean isPrefix = -1 < star;
			String body = isPrefix ? part.substring(0, star) : part;
			if (!fits(i, body, isPrefix))
				throw new IllegalArgumentException("'" + pattern + "' is not a JA4 pattern - part " + "abc".charAt(i) + " '"
						+ part + "' " + describe(i) + (looksLikeJa3(pattern) ? " (a 32-hex JA3 is not a JA4)" : ""));
			parts[i] = body;
			prefix[i] = isPrefix;
			exact = true;
		}
		if (!exact)
			throw new IllegalArgumentException("'" + pattern + "' matches every fingerprint - it would mean \"has a"
					+ " fingerprint\", and a request without one is no answer, not false; name a part");

		return new Ja4Pattern(pattern, parts, prefix);
	}

	/** Whether a part (or a part's prefix) has the shape of part {@code i}. */
	private static boolean fits(int i, String body, boolean isPrefix) {
		if (isPrefix ? body.length() >= LENGTHS[i] : body.length() != LENGTHS[i])
			return false;
		for (int k = 0; k < body.length(); k++)
			if (!fitsAt(i, k, body.charAt(k)))
				return false;
		return true;
	}

	/** {@code a}: {@code [tqd][0-9a-z]{2}[di]\d{4}[0-9a-z]{2}}; {@code b}, {@code c}: hex. */
	private static boolean fitsAt(int part, int k, char c) {
		boolean digit = c >= '0' && c <= '9';
		boolean alnum = digit || (c >= 'a' && c <= 'z');
		if (0 != part)
			return digit || (c >= 'a' && c <= 'f');
		switch (k) {
		case 0:
			return 't' == c || 'q' == c || 'd' == c;
		case 3:
			return 'd' == c || 'i' == c;
		case 4: case 5: case 6: case 7:
			return digit;
		default:
			return alnum;
		}
	}

	private static String describe(int part) {
		return (0 == part) ? "is not [tqd]<version>[di]<ciphers><extensions><alpn> (10 characters) or a prefix of it"
				: "is not 12 hex characters or a prefix of them";
	}

	private static boolean looksLikeJa3(String pattern) {
		return 32 == pattern.length() && pattern.chars().allMatch(c -> (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'));
	}

	private static String cut(String text) {
		return text.substring(0, Math.min(40, text.length())) + "...";
	}

	/** Whether every part is exact - the pattern is one fingerprint, looked up rather than compared. */
	public boolean isExact() {
		for (int i = 0; i < 3; i++)
			if (null == parts[i] || prefix[i])
				return false;
		return true;
	}

	/** @param ja4 a normalised JA4 ({@link TlsFingerprint#normalise}) */
	public boolean matches(String ja4) {
		if (null == ja4 || TlsFingerprint.LENGTH != ja4.length())
			return false;
		for (int i = 0; i < 3; i++) {
			if (null == parts[i])
				continue;
			if (prefix[i] ? !ja4.startsWith(parts[i], OFFSETS[i]) : !ja4.regionMatches(OFFSETS[i], parts[i], 0, LENGTHS[i]))
				return false;
		}
		return true;
	}

	/** The pattern as a JA4 - only for an exact one. */
	String asJa4() {
		return parts[0] + "_" + parts[1] + "_" + parts[2];
	}

	/** As written, lower-cased. */
	@Override
	public String toString() {
		return written;
	}

	/**
	 * A set of patterns: exact ones in a hash set (one lookup), wildcard ones checked in order - at most
	 * {@value #MAX_WILDCARDS} of them.
	 */
	public static final class PatternSet {

		/** A fingerprint list is not a list of 100,000 prefixes: past this many wildcard patterns it is refused. */
		public static final int MAX_WILDCARDS = 1_000;

		public static final PatternSet EMPTY = new PatternSet(java.util.Set.of(), List.of());

		private final java.util.Set<String> exact;
		private final List<Ja4Pattern> wildcards;

		private PatternSet(java.util.Set<String> exact, List<Ja4Pattern> wildcards) {
			this.exact = exact;
			this.wildcards = wildcards;
		}

		/** @throws IllegalArgumentException with more than {@value #MAX_WILDCARDS} wildcard patterns */
		public static PatternSet of(Collection<Ja4Pattern> patterns) {
			if (null == patterns || patterns.isEmpty())
				return EMPTY;
			HashSet<String> exact = new HashSet<>();
			List<Ja4Pattern> wildcards = new ArrayList<>();
			for (Ja4Pattern pattern : patterns) {
				if (pattern.isExact())
					exact.add(pattern.asJa4());
				else
					wildcards.add(pattern);
			}
			if (wildcards.size() > MAX_WILDCARDS)
				throw new IllegalArgumentException(wildcards.size() + " wildcard JA4 patterns - at most " + MAX_WILDCARDS
						+ " (exact fingerprints are not counted)");
			return new PatternSet(java.util.Set.copyOf(exact), List.copyOf(wildcards));
		}

		/** @param ja4 a normalised JA4, or null - false */
		public boolean matches(String ja4) {
			if (null == ja4)
				return false;
			if (exact.contains(ja4))
				return true;
			for (Ja4Pattern pattern : wildcards)
				if (pattern.matches(ja4))
					return true;
			return false;
		}

		public int size() {
			return exact.size() + wildcards.size();
		}

		public boolean isEmpty() {
			return 0 == size();
		}

		/** For tests. */
		java.util.Set<String> exactForTests() {
			return exact;
		}
	}

	/** Whether a line of a list is a JA4 pattern (no exception). */
	public static boolean isPattern(String line) {
		try {
			parse(line);
			return true;
		} catch (IllegalArgumentException e) {
			return false;
		}
	}
}
