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

import org.frontcache.core.RequestContext;
import org.frontcache.guard.GuardConfigException;

/**
 * What a {@code rate:} counter or a {@code pace:} schedule counts a request by - its {@code key=} (2.16.0):
 *
 * <pre>
 *   key=ip                   the address the node resolved (the default, and every rule before 2.16.0)
 *   key=prefix               the network that address is in: IPv4 /24, IPv6 /64
 *   key=prefix:&lt;v4&gt;,&lt;v6&gt;    other widths - v4 16-32, v6 32-128
 * </pre>
 *
 * A key is a string {@link WindowLimiter#hash} reads with the bucket's name; the limiter does not change. Silent when
 * broken:
 * <ul>
 * <li>{@code ip}'s string is the bare address, exactly as before - so a node upgraded and reloaded keeps every
 *     client's count (the reason the registries outlive a reload).</li>
 * <li>Every other kind's string starts with its own tag ({@code p|}), so two kinds can never hash the same string -
 *     the parser refuses two keys on one bucket anyway.</li>
 * <li>A request whose address cannot be established is not counted (null), as before: fail open.</li>
 * </ul>
 */
public final class RateKey {

	public static final String IP = "ip";
	public static final String PREFIX = "prefix";

	public static final int DEFAULT_V4_BITS = 24;
	public static final int DEFAULT_V6_BITS = 64;

	static final int MIN_V4_BITS = 16;
	static final int MIN_V6_BITS = 32;

	/** {@code key=ip} - the default. */
	public static final RateKey ADDRESS = new RateKey(IP, 32, 128);

	private final String kind;
	private final int v4Bits;
	private final int v6Bits;

	private RateKey(String kind, int v4Bits, int v6Bits) {
		this.kind = kind;
		this.v4Bits = v4Bits;
		this.v6Bits = v6Bits;
	}

	/** {@code key=prefix} at the given widths - for tests and for code that builds a spec by hand. */
	public static RateKey prefix(int v4Bits, int v6Bits) {
		checkWidths(v4Bits, v6Bits, "prefix:" + v4Bits + "," + v6Bits);
		return new RateKey(PREFIX, v4Bits, v6Bits);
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
			return new RateKey(PREFIX, DEFAULT_V4_BITS, DEFAULT_V6_BITS);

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
			return new RateKey(PREFIX, v4, v6);
		}

		throw new GuardConfigException("unknown key '" + value + "' in '" + expr + "' (ip, prefix or prefix:<v4>,<v6>)");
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

	/** @return {@link #IP} or {@link #PREFIX} - what {@code RateLimitExceeded.keyKind} carries */
	public String kind() {
		return kind;
	}

	public boolean isAddress() {
		return IP.equals(kind);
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
		if (isAddress())
			return context.getRateLimitKey();
		String network = context.getResolvedClientNetwork(v4Bits, v6Bits);
		return (null != network) ? "p|" + network : null;
	}

	/** @return the network counted, as CIDR, for {@code prefix}; null for {@code ip} */
	public String networkOf(RequestContext context) {
		return isAddress() ? null : context.getResolvedClientNetwork(v4Bits, v6Bits);
	}

	/** @return {@code ip}, {@code prefix}, or {@code prefix:22,56} when the widths are not the defaults - as parsed back */
	@Override
	public String toString()
	{
		if (isAddress())
			return IP;
		if (DEFAULT_V4_BITS == v4Bits && DEFAULT_V6_BITS == v6Bits)
			return PREFIX;
		return PREFIX + ":" + v4Bits + "," + v6Bits;
	}

	@Override
	public boolean equals(Object other)
	{
		if (this == other)
			return true;
		if (!(other instanceof RateKey))
			return false;
		RateKey that = (RateKey) other;
		return kind.equals(that.kind) && v4Bits == that.v4Bits && v6Bits == that.v6Bits;
	}

	@Override
	public int hashCode() {
		return kind.hashCode() * 31 * 31 + v4Bits * 31 + v6Bits;
	}

}
