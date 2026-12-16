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
package org.frontcache.guard.ratelimit;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;

import org.frontcache.core.RequestContext;
import org.frontcache.core.TlsFingerprint;
import org.frontcache.guard.GuardConfigException;

/**
 * What a {@code rate:} counter or a {@code pace:} schedule counts a request by - its {@code key=} (2.16.0):
 *
 * <pre>
 *   key=ip                   the address the node resolved (the default, and every rule before 2.16.0)
 *   key=prefix               the network that address is in: IPv4 /24, IPv6 /64
 *   key=prefix:&lt;v4&gt;,&lt;v6&gt;    other widths - v4 16-32, v6 32-128
 *   key=ip-ua                the address and the User-Agent                 (2.16.0, K2)
 *   key=header:&lt;Name&gt;        a request header's value (name case-insensitive)
 *   key=cookie:&lt;name&gt;        a cookie's value (name case-sensitive; the first sent under it)
 * </pre>
 *
 * A key is a string {@link WindowLimiter#hash} reads with the bucket's name; the limiter does not change. Silent when
 * broken:
 * <ul>
 * <li>{@code ip}'s string is the bare address, exactly as before - so a node upgraded and reloaded keeps every
 *     client's count (the reason the registries outlive a reload).</li>
 * <li>Every other kind's string starts with its own tag ({@code p|}, {@code u|}, {@code h|}, {@code c|}), so two kinds
 *     can never hash the same string - the parser refuses two keys on one bucket anyway.</li>
 * <li><b>A missing header or cookie is counted by the address</b> ({@link #keyOf}), never skipped: otherwise leaving
 *     the header off would be the way out of the rule.</li>
 * <li><b>A header's or a cookie's value is a credential</b> - an API key, a session id. It goes into the hashed string
 *     and nowhere else: not {@link #toString()}, a message, an event, a log line or a metric. The name is not secret.</li>
 * <li>A key the client chooses ({@link #isClientChosen()}) counts top-level requests only - the parser refuses it with
 *     {@code scope=all}.</li>
 * <li>A request whose address cannot be established and that carries no value is not counted (null): fail open.</li>
 * </ul>
 */
public final class RateKey {

	public static final String IP = "ip";
	public static final String PREFIX = "prefix";
	public static final String IP_UA = "ip-ua";
	public static final String HEADER = "header";
	public static final String COOKIE = "cookie";

	/** An RFC 9110 token - what a header or a cookie name is - at most 64 characters. */
	private static final Pattern NAME = Pattern.compile("[A-Za-z0-9!#$%&'*+.^_`~-]{1,64}");

	public static final int DEFAULT_V4_BITS = 24;
	public static final int DEFAULT_V6_BITS = 64;

	static final int MIN_V4_BITS = 16;
	static final int MIN_V6_BITS = 32;

	/** {@code key=ip} - the default. */
	public static final RateKey ADDRESS = new RateKey(IP, 32, 128, null);

	private final String kind;
	private final int v4Bits;
	private final int v6Bits;
	private final String name;      // a header's or a cookie's, as written; null for the others
	private final String hashName;  // the name as it is hashed and compared: a header's lower-cased

	private RateKey(String kind, int v4Bits, int v6Bits, String name) {
		this.kind = kind;
		this.v4Bits = v4Bits;
		this.v6Bits = v6Bits;
		this.name = name;
		this.hashName = (HEADER.equals(kind) && null != name) ? name.toLowerCase(Locale.ROOT) : name;
	}

	/** {@code key=prefix} at the given widths - for tests and for code that builds a spec by hand. */
	public static RateKey prefix(int v4Bits, int v6Bits) {
		checkWidths(v4Bits, v6Bits, "prefix:" + v4Bits + "," + v6Bits);
		return new RateKey(PREFIX, v4Bits, v6Bits, null);
	}

	/**
	 * @param value everything after {@code key=}
	 * @param expr  the predicate or action as written, for messages
	 */
	public static RateKey parse(String value, String expr)
	{
		if (IP.equals(value))
			return ADDRESS;
		if (PREFIX.equals(value))
			return new RateKey(PREFIX, DEFAULT_V4_BITS, DEFAULT_V6_BITS, null);
		if (IP_UA.equals(value))
			return new RateKey(IP_UA, 32, 128, null);

		if (value.startsWith(HEADER + ":"))
		{
			String header = name(value.substring(HEADER.length() + 1), "header", expr);
			if (TlsFingerprint.isFingerprintHeader(header))
				throw new GuardConfigException("'" + expr + "' counts by " + header + ", the header this node reads the TLS"
						+ " fingerprint from (" + TlsFingerprint.HEADER_PROPERTY + ") - a header any client can send");
			return new RateKey(HEADER, 32, 128, header);
		}
		if (value.startsWith(COOKIE + ":"))
			return new RateKey(COOKIE, 32, 128, name(value.substring(COOKIE.length() + 1), "cookie", expr));

		if (value.startsWith(PREFIX + ":"))
		{
			String widths = value.substring(PREFIX.length() + 1);
			int comma = widths.indexOf(',');
			if (-1 == comma)
				throw new GuardConfigException("key=prefix takes both widths, IPv4 then IPv6 - key=prefix:24,64 - not '" + value
						+ "', in '" + expr + "'");
			int v4 = width(widths.substring(0, comma), value, expr);
			int v6 = width(widths.substring(comma + 1), value, expr);
			checkWidths(v4, v6, expr);
			return new RateKey(PREFIX, v4, v6, null);
		}

		throw new GuardConfigException("unknown key '" + value + "' in '" + expr + "' (ip, prefix, prefix:<v4>,<v6>, ip-ua,"
				+ " header:<name> or cookie:<name>)");
	}

	private static String name(String text, String kind, String expr)
	{
		if (!NAME.matcher(text).matches())
			throw new GuardConfigException("key=" + kind + ": needs a " + kind + " name - letters, digits and !#$%&'*+.^_`~-,"
					+ " at most 64 - in '" + expr + "'");
		return text;
	}

	private static int width(String text, String value, String expr)
	{
		try {
			return Integer.parseInt(text.trim());
		} catch (NumberFormatException e) {
			throw new GuardConfigException("'" + text + "' is not a prefix length in key=" + value + ", in '" + expr + "'");
		}
	}

	private static void checkWidths(int v4, int v6, String expr)
	{
		if (MIN_V4_BITS > v4 || 32 < v4)
			throw new GuardConfigException("an IPv4 prefix is " + MIN_V4_BITS + " to 32 bits, not " + v4 + ", in '" + expr + "'");
		if (MIN_V6_BITS > v6 || 128 < v6)
			throw new GuardConfigException("an IPv6 prefix is " + MIN_V6_BITS + " to 128 bits, not " + v6 + ", in '" + expr + "'");
	}

	/** @return {@link #IP}, {@link #PREFIX}, {@link #IP_UA}, {@link #HEADER} or {@link #COOKIE} - what {@code RateLimitExceeded.keyKind} carries */
	public String kind() {
		return kind;
	}

	public boolean isAddress() {
		return IP.equals(kind);
	}

	/**
	 * @return true for a key built from what the client sends - {@code ip-ua}, {@code header:}, {@code cookie:}: counted
	 *         on top-level requests only (what an include's copy of the context carries of them is not a counter's to
	 *         depend on), and rotated by a client at will - such a key means something only for a value the origin
	 *         validates
	 */
	public boolean isClientChosen() {
		return IP_UA.equals(kind) || HEADER.equals(kind) || COOKIE.equals(kind);
	}

	/** @return the header's or the cookie's name as written; null for the other kinds */
	public String getName() {
		return name;
	}

	public int getV4Bits() {
		return v4Bits;
	}

	public int getV6Bits() {
		return v6Bits;
	}

	/**
	 * @return the string to hash with the bucket's name - the bare address for {@code ip}, {@code p|<network>} for
	 *         {@code prefix}; null when the address cannot be established (the request is not counted)
	 */
	public String keyOf(RequestContext context)
	{
		switch (kind)
		{
		case IP:
			return context.getRateLimitKey();
		case PREFIX:
		{
			String network = context.getResolvedClientNetwork(v4Bits, v6Bits);
			return (null != network) ? "p|" + network : null;
		}
		case IP_UA:
		{
			String address = context.getRateLimitKey();
			if (null == address)
				return null;
			String userAgent = context.getUserAgent();
			return "u|" + address + "|" + ((null != userAgent) ? userAgent : "");
		}
		case HEADER:
		{
			String value = header(context, name);
			// absent or empty: the address, so leaving the header off is never the way out of the rule
			return (null == value || value.isEmpty()) ? context.getRateLimitKey() : "h|" + hashName + "|" + value;
		}
		case COOKIE:
		{
			List<String> values = context.getCookieValues(name);
			String value = values.isEmpty() ? null : values.get(0);
			return (null == value || value.isEmpty()) ? context.getRateLimitKey() : "c|" + hashName + "|" + value;
		}
		default:
			return null;
		}
	}

	private static String header(RequestContext context, String name)
	{
		HttpServletRequest request = context.getRequest();
		if (null == request)
			return null;
		try {
			return request.getHeader(name);
		} catch (Exception e) {
			return null; // recycled request - undecidable, as absent
		}
	}

	/** @return the network counted, as CIDR, for {@code prefix}; null for every other kind */
	public String networkOf(RequestContext context) {
		return PREFIX.equals(kind) ? context.getResolvedClientNetwork(v4Bits, v6Bits) : null;
	}

	/**
	 * @return the key as written and parsed back - {@code ip}, {@code prefix}, {@code prefix:22,56}, {@code ip-ua},
	 *         {@code header:X-Api-Key}, {@code cookie:sid}. Never a value
	 */
	@Override
	public String toString()
	{
		switch (kind)
		{
		case PREFIX:
			return (DEFAULT_V4_BITS == v4Bits && DEFAULT_V6_BITS == v6Bits) ? PREFIX : PREFIX + ":" + v4Bits + "," + v6Bits;
		case HEADER:
		case COOKIE:
			return kind + ":" + name;
		default:
			return kind;
		}
	}

	/**
	 * @return the key's identity - {@link #toString()} with a header's name lower-cased, so {@code header:X-Api-Key} and
	 *         {@code header:x-api-key} are one key: what a bucket's registry entry and the parser's one-key-per-bucket
	 *         check compare
	 */
	public String id() {
		return HEADER.equals(kind) ? HEADER + ":" + hashName : toString();
	}

	@Override
	public boolean equals(Object other)
	{
		if (this == other)
			return true;
		if (!(other instanceof RateKey))
			return false;
		return id().equals(((RateKey) other).id());
	}

	@Override
	public int hashCode() {
		return id().hashCode();
	}

}
