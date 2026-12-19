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

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The origin cookies an operator has asked this node to drop - {@value #PROPERTY}.
 *
 * <h2>Why</h2>
 *
 * A CDN in front of the origin sets cookies of its own - for bot management, rate limiting, its own visitor id - and
 * they are about the node's fetch from the origin, not the visitor. A
 * {@code Set-Cookie} is never cached ({@code CacheProcessorBase}), so such a cookie reached only the visitors who
 * happened to get a miss; scoped to the parent domain, it was then set for the public host and sent back to the node,
 * and on to the origin, with every request.
 *
 * <pre>
 * front-cache.origin.strip-response-cookies = cdn_bot, cdn_*
 * </pre>
 *
 * An entry is a cookie name, <b>case-sensitive</b> (cookie names are); one ending in {@code *} is a prefix. Empty or
 * absent: nothing is dropped. A {@code Set-Cookie} line whose cookie name - the text before its first {@code =},
 * trimmed - is listed is dropped; every other line, the site's session cookie included, passes as before. A line with
 * no {@code =} is kept: never drop a site's cookie on a parse doubt.
 *
 * <h2>Where it applies</h2>
 *
 * Where an origin's headers are read ({@code FCUtils.revertHeaders} and the filter-mode read): what a miss, the bypass
 * and an include fetch send on. There is nothing to apply on replay - a {@code Set-Cookie} is never stored. A
 * filter-mode node's app writes its headers to the client's response itself, so there the list cannot take a cookie
 * back; it is for a node whose origin is across the network.
 *
 * Read once, by the engine's start. A node with no engine drops nothing.
 */
public final class OriginCookieStrip {

	public static final String PROPERTY = "front-cache.origin.strip-response-cookies";

	/** Matches nothing. */
	public static final OriginCookieStrip NONE = new OriginCookieStrip(Collections.emptySet(), Collections.emptyList(), "");

	private static volatile OriginCookieStrip current = NONE;

	private final Set<String> names;
	private final List<String> prefixes;
	private final String spec;

	private OriginCookieStrip(Set<String> names, List<String> prefixes, String spec) {
		this.names = names;
		this.prefixes = prefixes;
		this.spec = spec;
	}

	/**
	 * @param value the property's value; null or blank is {@link #NONE}
	 * @return the matcher
	 * @throws IllegalArgumentException naming every entry refused, and why
	 */
	public static OriginCookieStrip parse(String value) {
		if (null == value || value.isBlank())
			return NONE;

		Set<String> names = new LinkedHashSet<>();
		List<String> prefixes = new ArrayList<>();
		List<String> written = new ArrayList<>();
		List<String> errors = new ArrayList<>();

		for (String raw : value.split(","))
		{
			String entry = raw.trim();
			if (entry.isEmpty())
				continue;

			boolean prefix = entry.endsWith("*");
			String name = prefix ? entry.substring(0, entry.length() - 1) : entry;

			if ("*".equals(entry))
			{
				errors.add("'*' would drop every cookie the origin sets");
				continue;
			}
			if (!isToken(name))
			{
				errors.add("'" + entry + "' is not a cookie name" + (name.indexOf('*') >= 0 ? " ('*' only at the end)" : ""));
				continue;
			}

			if (prefix)
			{
				if (!prefixes.contains(name))
					prefixes.add(name);
			}
			else
				names.add(name);

			written.add(entry);
		}

		if (!errors.isEmpty())
			throw new IllegalArgumentException(PROPERTY + ": " + String.join("; ", errors));

		if (names.isEmpty() && prefixes.isEmpty())
			return NONE;

		return new OriginCookieStrip(Collections.unmodifiableSet(names), List.copyOf(prefixes), String.join(", ", written));
	}

	/** RFC 6265 section 4.1.1 {@code cookie-name}: an RFC 2616 token, i.e. RFC 9110 {@code tchar}s, '*' excepted. */
	private static boolean isToken(String s) {
		if (s.isEmpty())
			return false;

		for (int i = 0; i < s.length(); i++)
		{
			char c = s.charAt(i);
			boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
					|| "!#$%&'+-.^_`|~".indexOf(c) >= 0;
			if (!ok)
				return false;
		}
		return true;
	}

	/** @return true when this node drops a cookie named {@code cookieName} (exactly, case-sensitive) */
	public boolean matchesName(String cookieName) {
		if (this == NONE || null == cookieName)
			return false;

		if (names.contains(cookieName))
			return true;

		for (String prefix : prefixes)
			if (cookieName.startsWith(prefix))
				return true;

		return false;
	}

	/**
	 * @param setCookieValue one {@code Set-Cookie} header's value
	 * @return true when the line sets a listed cookie; false for a line with no {@code =} (kept)
	 */
	public boolean matchesSetCookie(String setCookieValue) {
		if (this == NONE || null == setCookieValue)
			return false;

		int eq = setCookieValue.indexOf('=');
		if (eq < 0)
			return false;

		return matchesName(setCookieValue.substring(0, eq).trim());
	}

	public boolean isEmpty() {
		return this == NONE;
	}

	/** @return the list as it is applied, comma separated; empty for {@link #NONE} */
	@Override
	public String toString() {
		return spec;
	}

	/** @return the list the engine installed; {@link #NONE} before an engine started */
	public static OriginCookieStrip current() {
		return current;
	}

	/** Called by the engine's start (and by tests); null is {@link #NONE}. */
	public static void install(OriginCookieStrip strip) {
		current = (null == strip) ? NONE : strip;
	}
}
