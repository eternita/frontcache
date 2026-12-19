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
import java.util.Locale;
import java.util.Set;

/**
 * The origin response headers an operator has asked this node to drop - {@value #PROPERTY}.
 *
 * <h2>Why</h2>
 *
 * An origin behind a CDN or a proxy answers with that CDN's own headers, and they describe the node's fetch from the
 * origin, not the visitor's request: a CDN's request id names one fetch and is replayed from the cache on every hit;
 * its {@code Nel} / {@code Report-To} make each visitor's browser report network errors to the CDN for a host the CDN
 * does not serve; its {@code Alt-Svc} advertises HTTP/3 on a node that may not speak it. No fixed list
 * can tell those from a site's own headers - the same names from an origin that <i>is</i> the site (filter mode) are
 * right - so the operator writes the list:
 *
 * <pre>
 * front-cache.origin.strip-response-headers = x-cdn-*, nel, report-to, alt-svc
 * </pre>
 *
 * An entry is a header name, case-insensitive; one ending in {@code *} is a prefix. Empty or absent: nothing is
 * stripped.
 *
 * <h2>Where it applies</h2>
 *
 * Only through {@link FCUtils#isIncludedHeaderToResponse(String)}, which already decides the fixed hop-by-hop list in
 * every place an origin header can reach a client: the origin's response as the node first reads it (what a miss
 * sends and what the cache stores, pages and includes alike) and every entry the engine writes out. So an entry cached
 * before the list was set stops replaying the headers at the next request, with no cache flush. A filter-mode miss is
 * the exception: the app writes its headers to the client's response itself ({@code HttpResponseWrapperImpl} buffers
 * the body only), so there the list keeps a header out of the cache and the replay - the use case, a CDN between the
 * node and its origin, is a node whose origin is across the network.
 *
 * <h2>What can never be stripped</h2>
 *
 * The engine reads its directives ({@code x-frontcache-component-*}) from the filtered headers, and interprets the body
 * by {@code Content-Type} / {@code Content-Encoding}; a redirect is its {@code Location}. A list that would match any of
 * them, or every header ({@code *}), is refused - {@link #parse} throws, and the engine does not start, as for the
 * retired multi-domain keys. {@code Set-Cookie} is refused too: it is never cached already, and dropping a site's
 * cookies from a live response is a per-cookie decision, not a per-header one.
 *
 * Read once, by the engine's start ({@code frontcache.properties} is read once per process). A node with no engine -
 * a unit test, a validator - strips nothing.
 */
public final class OriginHeaderStrip {

	public static final String PROPERTY = "front-cache.origin.strip-response-headers";

	/** Matches nothing. */
	public static final OriginHeaderStrip NONE = new OriginHeaderStrip(Collections.emptySet(), Collections.emptyList(), "");

	/** Exact names this node always needs from the origin, lower case. */
	private static final List<String> PROTECTED_NAMES = List.of("content-type", "content-encoding", "location", "set-cookie");

	/** Name prefixes this node always needs from the origin: its own directives. */
	private static final List<String> PROTECTED_PREFIXES = List.of("x-frontcache-");

	private static volatile OriginHeaderStrip current = NONE;

	private final Set<String> names;
	private final List<String> prefixes;
	private final String spec;

	private OriginHeaderStrip(Set<String> names, List<String> prefixes, String spec) {
		this.names = names;
		this.prefixes = prefixes;
		this.spec = spec;
	}

	/**
	 * @param value the property's value; null or blank is {@link #NONE}
	 * @return the matcher
	 * @throws IllegalArgumentException naming every entry refused, and why
	 */
	public static OriginHeaderStrip parse(String value) {
		if (null == value || value.isBlank())
			return NONE;

		Set<String> names = new LinkedHashSet<>();
		List<String> prefixes = new ArrayList<>();
		List<String> written = new ArrayList<>();
		List<String> errors = new ArrayList<>();

		for (String raw : value.split(","))
		{
			String entry = raw.trim().toLowerCase(Locale.ROOT);
			if (entry.isEmpty())
				continue;

			String reason = refusal(entry);
			if (null != reason)
			{
				errors.add("'" + raw.trim() + "' " + reason);
				continue;
			}

			if (entry.endsWith("*"))
			{
				String prefix = entry.substring(0, entry.length() - 1);
				if (!prefixes.contains(prefix))
					prefixes.add(prefix);
			}
			else
				names.add(entry);

			written.add(entry);
		}

		if (!errors.isEmpty())
			throw new IllegalArgumentException(PROPERTY + ": " + String.join("; ", errors));

		if (names.isEmpty() && prefixes.isEmpty())
			return NONE;

		return new OriginHeaderStrip(Collections.unmodifiableSet(names), List.copyOf(prefixes), String.join(", ", written));
	}

	/** @return why {@code entry} (trimmed, lower case) cannot be in the list, or null when it can */
	private static String refusal(String entry) {
		if ("*".equals(entry))
			return "would strip every header";

		boolean prefix = entry.endsWith("*");
		String name = prefix ? entry.substring(0, entry.length() - 1) : entry;

		if (!isToken(name))
			return "is not a header name" + (name.indexOf('*') >= 0 ? " ('*' only at the end)" : "");

		for (String keep : PROTECTED_NAMES)
			if (prefix ? keep.startsWith(name) : keep.equals(name))
				return "would strip " + keep + ", which this node needs from the origin";

		for (String keep : PROTECTED_PREFIXES)
			// x-frontcache-component-* (inside) and x-* (covering) both take directives away
			if (name.startsWith(keep) || (prefix && keep.startsWith(name)))
				return "would strip " + keep + "* headers, the node's own directives";

		return null;
	}

	/** RFC 9110 section 5.6.2 {@code token}. */
	private static boolean isToken(String s) {
		if (s.isEmpty())
			return false;

		for (int i = 0; i < s.length(); i++)
		{
			char c = s.charAt(i);
			boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
					|| "!#$%&'*+-.^_`|~".indexOf(c) >= 0;
			if (!ok || '*' == c)
				return false;
		}
		return true;
	}

	/** @return true when this node drops {@code headerName} from an origin response */
	public boolean matches(String headerName) {
		if (this == NONE || null == headerName)
			return false;

		String name = headerName.toLowerCase(Locale.ROOT);
		if (names.contains(name))
			return true;

		for (String prefix : prefixes)
			if (name.startsWith(prefix))
				return true;

		return false;
	}

	public boolean isEmpty() {
		return this == NONE;
	}

	/** @return the list as it is applied, lower case, comma separated; empty for {@link #NONE} */
	@Override
	public String toString() {
		return spec;
	}

	/** @return the list the engine installed; {@link #NONE} before an engine started */
	public static OriginHeaderStrip current() {
		return current;
	}

	/** Called by the engine's start (and by tests); null is {@link #NONE}. */
	public static void install(OriginHeaderStrip strip) {
		current = (null == strip) ? NONE : strip;
	}
}
