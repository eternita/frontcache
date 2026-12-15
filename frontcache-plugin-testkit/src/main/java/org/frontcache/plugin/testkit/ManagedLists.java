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
package org.frontcache.plugin.testkit;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * {@code PluginContext.writeList} with the rules its javadoc states - the testkit's copy, so a plugin's test meets
 * every refusal the node would give it: the name, the entries (written whole or refused whole; an address list or, as
 * of 2.16.0, a fingerprint list of JA4 patterns, never both), the marker (a file with no non-blank line is claimed, as
 * on the node as of 2.15.0), the limits, the atomic replace. The node's {@code Ja4Pattern} is mirrored by
 * {@link #isJa4Pattern}: change one, change both.
 */
public final class ManagedLists {

	/** A list's name, {@code .txt} added. */
	public static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9._-]{0,63}");

	/** The most lines one list may have. */
	public static final int MAX_LINES = 100_000;

	/** What a list a plugin manages starts with, followed by the plugin's id. */
	public static final String MARKER = "# managed by plugin ";

	private static final Pattern IPV4 = Pattern.compile("\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}");
	private static final Pattern IPV6 = Pattern.compile("[0-9A-Fa-f:.]+");
	private static final Pattern PREFIX = Pattern.compile("\\d{1,3}");
	private static final int REPORTED = 10;

	/** The most JA4 patterns with a wildcard one fingerprint list may have (exact ones are not counted). */
	public static final int MAX_WILDCARDS = 1_000;

	private static final int[] JA4_LENGTHS = { 10, 12, 12 };

	private ManagedLists() {
	}

	/** {@code conf/lists/<name>.txt} under {@code home}. */
	public static File file(File home, String name) {
		return new File(new File(new File(home, "conf"), "lists"), name + ".txt");
	}

	/**
	 * @return how many entries - address blocks or JA4 patterns - the list now holds
	 * @throws IllegalArgumentException naming the entries that are neither, a list of both kinds, or a name that is not
	 *                                  one
	 * @throws IOException when the file cannot be written, belongs to someone else, or there is no home
	 */
	public static synchronized int write(File home, String pluginId, String name, List<String> lines)
			throws IOException {

		if (null == name || !NAME.matcher(name).matches())
			throw new IllegalArgumentException("list name '" + name + "' must match " + NAME.pattern()
					+ " (.txt is added)");
		if (null == lines)
			throw new IllegalArgumentException("lines is null");
		if (lines.size() > MAX_LINES)
			throw new IllegalArgumentException("list '" + name + "' has " + lines.size() + " lines - at most "
					+ MAX_LINES);

		int blocks = 0;
		int patterns = 0;
		int wildcards = 0;
		List<String> bad = new ArrayList<>();
		int badCount = 0;
		for (int i = 0; i < lines.size(); i++)
		{
			String line = lines.get(i);
			String problem = null;
			if (null == line)
				problem = "line " + (i + 1) + ": null";
			else if (line.indexOf('\n') >= 0 || line.indexOf('\r') >= 0)
				problem = "line " + (i + 1) + ": a line break inside an entry";
			else
			{
				String entry = line.strip();
				if (entry.isEmpty() || entry.startsWith("#"))
					continue;
				if (isBlock(entry))
					blocks++;
				else if (isJa4Pattern(entry))
				{
					patterns++;
					if (entry.indexOf('*') >= 0 || entry.indexOf('_') < 0)
						wildcards++;
				}
				else
					problem = "'" + entry + "'";
			}
			if (null != problem)
			{
				badCount++;
				if (bad.size() < REPORTED)
					bad.add(problem);
			}
		}
		if (0 < badCount)
			throw new IllegalArgumentException("list '" + name + "' is refused whole: " + badCount
					+ ((1 == badCount) ? " entry is" : " entries are") + " not an address, a CIDR block or a JA4 pattern: "
					+ String.join(", ", bad) + ((badCount > bad.size()) ? ", ..." : ""));
		if (0 < blocks && 0 < patterns)
			throw new IllegalArgumentException("list '" + name + "' is refused whole: a list is of one kind - it holds "
					+ blocks + " address block(s) and " + patterns + " JA4 pattern(s)");
		if (wildcards > MAX_WILDCARDS)
			throw new IllegalArgumentException("list '" + name + "' is refused whole: " + wildcards
					+ " wildcard JA4 patterns - at most " + MAX_WILDCARDS);

		if (null == home)
			throw new IOException("the node has no FRONTCACHE_HOME - list '" + name + "' cannot be written");

		Path file = file(home, name).toPath();
		Path dir = file.getParent();
		Files.createDirectories(dir);

		String marker = MARKER + pluginId;
		if (Files.exists(file))
		{
			// the first non-blank line; a file with none (empty, white space only) is claimed, as a missing one is
			String first = null;
			try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
				for (String line = reader.readLine(); null != line && null == first; line = reader.readLine())
					if (!line.isBlank())
						first = line.strip();
			}
			if (null != first && !marker.equals(first))
			{
				if (first.startsWith(MARKER))
					throw new IOException("conf/lists/" + name + ".txt is managed by plugin '"
							+ first.substring(MARKER.length()).strip() + "' - never overwritten by another");
				throw new IOException("conf/lists/" + name + ".txt was not written by a plugin (its first non-blank line is"
						+ " not '" + MARKER + "<id>') - an operator's list is never overwritten");
			}
		}

		StringBuilder text = new StringBuilder(marker).append('\n');
		for (String line : lines)
			text.append(line).append('\n');

		Path temp = Files.createTempFile(dir, "." + name + ".", ".tmp");
		try {
			Files.writeString(temp, text, StandardCharsets.UTF_8);
			try {
				Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
			}
		} finally {
			Files.deleteIfExists(temp);
		}
		return blocks + patterns;
	}

	/**
	 * Whether the text is one JA4 pattern - {@code <a>[_<b>_<c>]}, each part exact, {@code *} or a prefix ending in
	 * {@code *}; {@code a} shaped {@code [tqd][0-9a-z]{2}[di]\d{4}[0-9a-z]{2}}, {@code b} and {@code c} 12 hex; at least
	 * one part not {@code *}. Case-insensitive. The node's {@code Ja4Pattern.parse}, mirrored.
	 */
	public static boolean isJa4Pattern(String text) {
		if (null == text)
			return false;
		String pattern = text.strip().toLowerCase(java.util.Locale.ROOT);
		if (pattern.isEmpty() || pattern.length() > 64)
			return false;
		String[] parts = pattern.split("_", -1);
		if (1 != parts.length && 3 != parts.length)
			return false;
		boolean named = false;
		for (int i = 0; i < parts.length; i++)
		{
			String part = parts[i];
			if (part.isEmpty())
				return false;
			if ("*".equals(part))
				continue;
			int star = part.indexOf('*');
			if (star >= 0 && star != part.length() - 1)
				return false;
			String body = (star >= 0) ? part.substring(0, star) : part;
			if ((star >= 0) ? body.length() >= JA4_LENGTHS[i] : body.length() != JA4_LENGTHS[i])
				return false;
			for (int k = 0; k < body.length(); k++)
				if (!ja4CharFits(i, k, body.charAt(k)))
					return false;
			named = true;
		}
		return named;
	}

	private static boolean ja4CharFits(int part, int k, char c) {
		boolean digit = c >= '0' && c <= '9';
		if (0 != part)
			return digit || (c >= 'a' && c <= 'f');
		if (0 == k)
			return 't' == c || 'q' == c || 'd' == c;
		if (3 == k)
			return 'd' == c || 'i' == c;
		if (k >= 4 && k <= 7)
			return digit;
		return digit || (c >= 'a' && c <= 'z');
	}

	/**
	 * Whether the text is one address or one block - an IPv4 dotted quad or an IPv6 literal, optionally
	 * {@code /<prefix>} within the family's bits. Never a host name, a port, brackets or a zone: parsed as a literal,
	 * never looked up.
	 */
	public static boolean isBlock(String text) {
		if (null == text || text.isEmpty())
			return false;
		String address = text;
		int bits = -1;
		int slash = text.indexOf('/');
		if (slash >= 0)
		{
			String prefix = text.substring(slash + 1);
			if (!PREFIX.matcher(prefix).matches())
				return false;
			bits = Integer.parseInt(prefix);
			address = text.substring(0, slash);
		}
		boolean v6 = address.indexOf(':') >= 0;
		if (v6 ? !IPV6.matcher(address).matches() : !IPV4.matcher(address).matches())
			return false;
		InetAddress parsed;
		try {
			parsed = InetAddress.ofLiteral(address);
		} catch (IllegalArgumentException e) {
			return false;
		}
		// the core's Cidr: the family's bits are the parsed address's (an IPv4-mapped IPv6 literal is IPv4)
		return bits <= parsed.getAddress().length * 8;
	}
}
