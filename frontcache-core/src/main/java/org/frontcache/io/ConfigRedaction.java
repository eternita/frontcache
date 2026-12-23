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
package org.frontcache.io;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a config file looks like to somebody who may read it and not its secrets (2.17.0): the marker, what is masked
 * in the five core files - their grammar is the core's own, so no manifest names anything - and what is masked in a
 * comment of any file. A plugin's file is masked by {@code PluginConfigView}, by the paths its manifest names.
 *
 * <p>Text in, text out: no node, no file, no log line. {@code frontedge-mcp} runs it on the answer of a node that
 * predates the {@code redacted} parameter.
 *
 * <p><b>A rule's masks are exact; a comment's are best effort</b> - nobody declared what a comment holds.
 */
public final class ConfigRedaction {

	/**
	 * What stands in a masked value's place, everywhere. Valid inside a HOCON string and a regular expression, and
	 * never legitimate in a config - which is what lets {@link #markerErrors} refuse it wherever it is.
	 */
	public static final String MARKER = "<fc-redacted>";

	/** A header or a query parameter so named carries a credential - {@code Cookie} beside these. */
	private static final List<String> CREDENTIAL_NAMES = List.of("auth", "token", "secret", "key", "password", "signature");

	/** {@code header:<name>~}, up to where its regular expression begins. */
	private static final Pattern HEADER_REGEX = Pattern.compile("\\bheader\\s*:\\s*([^~;|\\s]+)\\s*~\\s*");

	/** What a {@code ;} is followed by when it ends a predicate and is not a character of the one before it. */
	private static final Pattern NEXT_PREDICATE = Pattern.compile("\\s*(!?\\s*[a-z][a-z0-9-]*\\s*[:~]|!?\\s*edge-token\\b|\\||$)");

	private static final Pattern REDIRECT_TARGET = Pattern.compile("\\bredirect:\\S*\\s+(\\S+)");

	private static final Pattern USER_INFO = Pattern.compile("([A-Za-z][A-Za-z0-9+.-]*://)([^\\s/?#@]+)@");

	private static final Pattern QUERY_PARAMETER = Pattern.compile("([?&])([^=&#\\s]+)=([^&#\\s]+)");

	/** {@code ${url:enc}} - a redirect's macro, no value. */
	private static final Pattern MACRO = Pattern.compile("\\$\\{[^{}]*\\}");

	private static final Pattern URL_IN_TEXT = Pattern.compile("([A-Za-z][A-Za-z0-9+.-]*://)([^\\s\"'`]+)");

	/** {@code =} as Base64 ends with it, never within: {@code timeoutInMilliseconds=10000} is a setting. */
	private static final Pattern LONG_TOKEN = Pattern.compile("[A-Za-z0-9+/_-]{24,}={0,2}");

	private ConfigRedaction() {
	}

	/**
	 * @param text           the masked view
	 * @param masked         what was masked outside comments - where, never what: a line and a header's name
	 * @param commentsMasked how many places in comments were masked
	 */
	public record View(String text, List<String> masked, int commentsMasked) {
	}

	/** One of the five core files, masked. A line that holds no credential is what it was, byte for byte. */
	public static View of(ConfigFile file, String content) {
		List<String> masked = new ArrayList<>();
		Counter comments = new Counter();
		String[] lines = content.split("\n", -1);
		for (int i = 0; i < lines.length; i++)
		{
			String line = lines[i];
			String where = "line " + (i + 1) + ": ";
			// a rule somebody commented out is still a rule, and its header's value still a secret
			boolean comment = isComment(file, line);
			if (ConfigFile.GUARD_RULES == file || ConfigFile.BOTS == file)
				line = headerValues(line, comment ? null : where, comment ? null : masked, comments);
			if (comment)
				line = comment(line, List.of(), comments);
			else if (ConfigFile.GUARD_RULES == file)
				line = redirects(line, where, masked);
			else if (ConfigFile.FALLBACKS == file)
				line = initUrl(line, where, masked);
			lines[i] = line;
		}
		return new View(String.join("\n", lines), masked, comments.count);
	}

	/** A rule's condition as {@code get-guard-rules} and {@code get-bots} show it, its credentials masked. */
	public static String condition(String condition) {
		return null == condition ? null : headerValues(condition, null, null, new Counter());
	}

	/** An address as a URL, not an expression: its user and password, and the query parameters that are credentials. */
	public static String url(String url) {
		if (null == url)
			return null;
		Matcher user = USER_INFO.matcher(url);
		String masked = user.replaceAll(m -> Matcher.quoteReplacement(m.group(1) + userInfo(m.group(2)) + "@"));
		return QUERY_PARAMETER.matcher(masked).replaceAll(m -> Matcher.quoteReplacement(
				!isCredentialName(m.group(2)) || MARKER.equals(m.group(3)) || MACRO.matcher(m.group(3)).matches()
						? m.group() : m.group(1) + m.group(2) + "=" + MARKER));
	}

	/** Whether the text is, or was made from, a masked view. */
	public static boolean holdsMarker(String text) {
		return null != text && text.contains(MARKER);
	}

	/**
	 * Why a content holding a marker is not the file: one message per line, empty when it holds none. A masked view
	 * written back would replace every credential with the marker.
	 */
	public static List<String> markerErrors(String content) {
		if (!holdsMarker(content))
			return List.of();
		List<String> errors = new ArrayList<>();
		String[] lines = content.split("\n", -1);
		for (int i = 0; i < lines.length; i++)
			if (lines[i].contains(MARKER))
				errors.add("line " + (i + 1) + " holds a redaction marker - this is a masked view of the file, not the file");
		return errors;
	}

	/** Whether a header or a query parameter of this name carries a credential. */
	static boolean isCredentialName(String name) {
		String lower = name.toLowerCase(Locale.ROOT);
		return "cookie".equals(lower) || CREDENTIAL_NAMES.stream().anyMatch(lower::contains);
	}

	// ---- comments --------------------------------------------------------------------------------------------

	/** A count two methods add to. */
	public static final class Counter {
		private int count;

		void add() {
			count(1);
		}

		public void count(int more) {
			count += more;
		}

		public int count() {
			return count;
		}
	}

	/**
	 * One comment, best effort: the rest of the line after a credential's own key, everything after a URL's host, and
	 * a long token with letters and digits.
	 *
	 * @param keys the settings' own names a manifest declares; empty for a core file
	 */
	public static String comment(String text, Collection<String> keys, Counter counter) {
		String masked = text;
		for (String key : keys)
		{
			Matcher setting = Pattern.compile("(?<![A-Za-z0-9_-])\"?" + Pattern.quote(key) + "\"?\\s*(?:\\+?=|:)\\s*(\\S.*?)\\s*$",
					Pattern.CASE_INSENSITIVE).matcher(masked);
			if (setting.find() && !isMasked(setting.group(1)) && !isLoneSubstitution(setting.group(1)))
			{
				masked = masked.substring(0, setting.start(1)) + MARKER + masked.substring(setting.end(1));
				counter.add();
			}
		}
		masked = URL_IN_TEXT.matcher(masked).replaceAll(m -> Matcher.quoteReplacement(m.group(1) + hostOnly(m.group(2), counter)));
		return LONG_TOKEN.matcher(masked).replaceAll(m -> {
			String token = m.group();
			boolean secret = token.chars().anyMatch(Character::isDigit) && token.chars().anyMatch(Character::isLetter);
			if (secret)
				counter.add();
			return Matcher.quoteReplacement(secret ? MARKER : token);
		});
	}

	/** {@code ${?NAME}} and nothing else: the file's own text, and a variable's name, not its value. */
	public static boolean isLoneSubstitution(String text) {
		return MACRO.matcher(text).matches();
	}

	private static boolean isMasked(String value) {
		return MARKER.equals(value) || ('"' + MARKER + '"').equals(value);
	}

	/** What follows {@code scheme://}, up to the host. */
	private static String hostOnly(String rest, Counter counter) {
		int end = 0;
		while (end < rest.length() && -1 == "/?#".indexOf(rest.charAt(end)))
			end++;
		String authority = rest.substring(0, end);
		String after = rest.substring(end);
		int at = authority.lastIndexOf('@');
		if (0 < at && !isMasked(authority.substring(0, at)))
		{
			authority = MARKER + authority.substring(at);
			counter.add();
		}
		if (after.length() < 2 || isMasked(after.substring(1)))
			return authority + after;
		counter.add();
		return authority + after.charAt(0) + MARKER;
	}

	private static boolean isComment(ConfigFile file, String line) {
		String trimmed = line.trim();
		return trimmed.startsWith("#") || (ConfigFile.RESILIENCE == file && trimmed.startsWith("!"));
	}

	// ---- the core's own grammar ------------------------------------------------------------------------------

	/**
	 * The value of every {@code header:<name>~<regex>} whose header carries a credential.
	 *
	 * <p>Where the expression ends is decided as {@code GuardRuleParser} splits a rule - at a {@code ;}, or a
	 * {@code |} outside a group and a class - except that a line the parser refuses is masked further, never less: a
	 * {@code ;} or a {@code |} that is more likely the expression's own does not end it, and a group never closed runs to
	 * the end of the line.
	 */
	private static String headerValues(String line, String where, List<String> masked, Counter comments) {
		Matcher header = HEADER_REGEX.matcher(line);
		StringBuilder out = new StringBuilder();
		int done = 0;
		while (header.find(done))
		{
			String name = header.group(1);
			int start = header.end();
			int end = isCredentialName(name) ? endOfRegex(line, start) : start;
			String value = line.substring(start, end).stripTrailing();
			boolean mask = !value.isEmpty() && !MARKER.equals(value);
			out.append(line, done, start).append(mask ? MARKER : value);
			done = start + value.length();
			if (!mask)
				continue;
			if (null != masked)
				masked.add(where + "header:" + name);
			else
				comments.add();
		}
		return out.append(line, done, line.length()).toString();
	}

	private static int endOfRegex(String line, int start) {
		int groups = 0;
		boolean inClass = false;
		for (int i = start; i < line.length(); i++)
		{
			char c = line.charAt(i);
			if (';' == c && NEXT_PREDICATE.matcher(line).region(i + 1, line.length()).lookingAt())
				return i;
			if ('\\' == c)
				i++;
			else if (inClass)
				inClass = ']' != c;
			else if ('[' == c)
				inClass = true;
			else if ('(' == c)
				groups++;
			else if (')' == c && 0 < groups)
				groups--;
			else if ('|' == c && 0 == groups && (isSpace(line, i - 1) || isSpace(line, i + 1)))
				return i;
		}
		return line.length();
	}

	private static boolean isSpace(String line, int at) {
		return at < 0 || line.length() <= at || Character.isWhitespace(line.charAt(at));
	}

	private static String redirects(String line, String where, List<String> masked) {
		return REDIRECT_TARGET.matcher(line).replaceAll(m -> {
			String target = url(m.group(1));
			if (!target.equals(m.group(1)))
				masked.add(where + "redirect");
			return Matcher.quoteReplacement(m.group().substring(0, m.start(1) - m.start()) + target);
		});
	}

	/** {@code <url pattern> <file> [init url]}: the pattern is an expression and stays; a word after it that is a URL is one. */
	private static String initUrl(String line, String where, List<String> masked) {
		String[] words = line.split(" ", -1);
		boolean first = true;
		for (int i = 0; i < words.length; i++)
		{
			if (words[i].isBlank())
				continue;
			String word = first ? words[i] : url(words[i]);
			if (!word.equals(words[i]))
				masked.add(where + "init URL");
			words[i] = word;
			first = false;
		}
		return String.join(" ", words);
	}

	private static String userInfo(String userInfo) {
		int colon = userInfo.indexOf(':');
		return -1 == colon ? MARKER : userInfo.substring(0, colon + 1) + MARKER;
	}
}
