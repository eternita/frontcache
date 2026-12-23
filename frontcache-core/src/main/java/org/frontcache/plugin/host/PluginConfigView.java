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
package org.frontcache.plugin.host;

import java.io.File;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.frontcache.io.ConfigRedaction;
import org.frontcache.plugin.PluginManifest;
import org.frontcache.plugin.SecretPath;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigException;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigIncludeContext;
import com.typesafe.config.ConfigIncluder;
import com.typesafe.config.ConfigIncluderClasspath;
import com.typesafe.config.ConfigIncluderFile;
import com.typesafe.config.ConfigIncluderURL;
import com.typesafe.config.ConfigObject;
import com.typesafe.config.ConfigParseOptions;
import com.typesafe.config.ConfigRenderOptions;
import com.typesafe.config.ConfigSyntax;
import com.typesafe.config.ConfigUtil;
import com.typesafe.config.ConfigValue;
import com.typesafe.config.ConfigValueType;
import com.typesafe.config.parser.ConfigDocument;
import com.typesafe.config.parser.ConfigDocumentFactory;

/**
 * A plugin's config file with its credentials masked (2.17.0) - the settings its manifest's {@code secrets} names,
 * found and replaced by the HOCON parser, never by a pattern over lines. No plugin code runs, so the file of a plugin
 * that refused it is shown as safely as a running one's.
 *
 * <p><b>Closed on doubt.</b> The masked text is parsed again and searched for every value that was masked; whatever
 * cannot be masked with certainty is a refusal naming the setting, never the value, and never a partly masked file.
 * When a file is refused here the masking is wrong or the file is - never this check.
 *
 * <p>Nothing on this path logs content.
 */
final class PluginConfigView {

	/** Shorter values are not searched for: they are found in ordinary words. */
	private static final int MIN_SEARCHED = 6;

	private static final String MASKED_VALUE = '"' + ConfigRedaction.MARKER + '"';

	private static final ConfigRenderOptions AS_WRITTEN = ConfigRenderOptions.concise();

	/** A substitution in a rendered value, and the setting or variable it names. */
	private static final Pattern SUBSTITUTION = Pattern.compile("\\$\\{\\??([^{}]*)\\}");

	private static final Pattern QUOTED = Pattern.compile("\"(?:[^\"\\\\]|\\\\.)*\"");

	/**
	 * @param text           the masked file; null when it was refused
	 * @param masked         the settings that were masked, as paths
	 * @param commentsMasked how many places in comments were masked, or comments dropped
	 * @param refusal        why it cannot be shown masked; null when it can
	 */
	record View(String text, List<String> masked, int commentsMasked, String refusal) {
	}

	/** Why a file cannot be shown masked. Its message goes to the caller: a setting's name, never its value. */
	private static final class Refused extends Exception {
		private static final long serialVersionUID = 1L;

		Refused(String reason) {
			super(reason, null, false, false);
		}
	}

	private PluginConfigView() {
	}

	/** @param dropComments every comment is cut to its {@code #}: nothing best-effort is left in the view */
	static View of(String content, PluginManifest manifest, boolean dropComments) {
		try {
			switch (manifest.secrets())
			{
			case DECLARED:
				return masked(content, manifest.secretPaths(), dropComments);
			case NONE:
				ConfigRedaction.Counter dropped = new ConfigRedaction.Counter();
				return new View(dropComments ? withComments(content, List.of(), Set.of(), true, dropped) : content, List.of(),
						dropped.count(), null);
			case UNKNOWN:
			default:
				throw new Refused("this plugin does not say which of its settings are secrets; its file is shown only to a"
						+ " key that may write it");
			}
		} catch (Refused e) {
			return new View(null, List.of(), 0, e.getMessage());
		}
	}

	private static View masked(String content, List<SecretPath> secrets, boolean dropComments) throws Refused {
		try {
			ConfigObject root = parse(content);
			Map<List<String>, ConfigValue> found = new LinkedHashMap<>();
			for (SecretPath secret : secrets)
				find(root, new ArrayList<>(), secret, found);

			ConfigDocument document = ConfigDocumentFactory.parseString(content, options(null));
			if (!content.equals(document.render()))
				throw cannot("its layout would not be kept");

			List<List<String>> masked = new ArrayList<>();
			Set<String> values = new LinkedHashSet<>();
			for (Map.Entry<List<String>, ConfigValue> secret : found.entrySet())
			{
				List<String> path = secret.getKey();
				ConfigValue value = secret.getValue();
				refuseWhatPointsIntoTheFile(root, path, value);
				if (isLoneSubstitution(value))
					continue;
				String joined = ConfigUtil.joinPath(path);
				if (!document.hasPath(joined))
					throw cannot(joined + " is put together from several blocks");
				document = document.withValueText(joined, MASKED_VALUE);
				masked.add(path);
				literals(value, values);
			}

			String text = document.render();
			check(text, found, masked);
			// a value given twice: the parser keeps the last and the document drops the others, unmentioned by either
			List<String> dropped = quotedStrings(content);
			quotedStrings(text).forEach(dropped::remove);
			for (String literal : dropped)
				addSearched(unquoted(literal), values);

			ConfigRedaction.Counter comments = new ConfigRedaction.Counter();
			Set<String> keys = new LinkedHashSet<>();
			for (SecretPath secret : secrets)
				if (null != secret.key())
					keys.add(secret.key());
			text = withComments(text, keys, values, dropComments, comments);
			for (String value : values)
				if (text.contains(value))
					throw cannot("a masked value is in it a second time, outside the settings that are declared secret");

			List<String> paths = new ArrayList<>();
			for (List<String> path : masked)
				paths.add(ConfigUtil.joinPath(path));
			return new View(text, paths, comments.count(), null);
		} catch (ConfigException e) {
			// never its message: it quotes what it could not read
			int line = (null == e.origin()) ? -1 : e.origin().lineNumber();
			throw cannot("it does not parse as HOCON" + (line < 1 ? "" : ", line " + line));
		}
	}

	private static Refused cannot(String why) {
		return new Refused("this file cannot be shown masked: " + why);
	}

	// ---- reading ---------------------------------------------------------------------------------------------

	private static ConfigParseOptions options(ConfigIncluder includer) {
		ConfigParseOptions options = ConfigParseOptions.defaults().setSyntax(ConfigSyntax.CONF);
		return (null == includer) ? options : options.setIncluder(includer);
	}

	/** Parsed and not resolved: what a substitution stands for is not this file's text. */
	private static ConfigObject parse(String text) throws Refused {
		NoIncludes includes = new NoIncludes();
		Config config = ConfigFactory.parseString(text, options(includes));
		if (includes.asked)
			throw cannot("it includes another file");
		return config.root();
	}

	/** Reads nothing: a view of one file must not open another, and what an include would add is not known. */
	private static final class NoIncludes
			implements ConfigIncluder, ConfigIncluderFile, ConfigIncluderURL, ConfigIncluderClasspath {
		private boolean asked;

		private ConfigObject none() {
			asked = true;
			return ConfigFactory.empty().root();
		}

		@Override
		public ConfigIncluder withFallback(ConfigIncluder fallback) {
			return this;
		}

		@Override
		public ConfigObject include(ConfigIncludeContext context, String what) {
			return none();
		}

		@Override
		public ConfigObject includeFile(ConfigIncludeContext context, File what) {
			return none();
		}

		@Override
		public ConfigObject includeURL(ConfigIncludeContext context, URL what) {
			return none();
		}

		@Override
		public ConfigObject includeResources(ConfigIncludeContext context, String what) {
			return none();
		}
	}

	/**
	 * The settings of this file that {@code secret} names. A value where a block is expected - {@code sinks = "https://…"},
	 * a list of sinks - is a mistake the plugin refuses and may hold the credential itself: it counts as one, whole.
	 */
	private static void find(ConfigValue at, List<String> path, SecretPath secret, Map<List<String>, ConfigValue> found)
			throws Refused {
		if (path.size() == secret.segments().size() || (isResolved(at) && ConfigValueType.OBJECT != at.valueType()))
		{
			if (isResolved(at) && ConfigValueType.NULL == at.valueType())
				return;
			for (int i = path.size() - 1; 0 < i; i--)
				if (found.containsKey(path.subList(0, i)))
					return;
			found.keySet().removeIf(other -> path.size() < other.size() && path.equals(other.subList(0, path.size())));
			found.put(List.copyOf(path), at);
			return;
		}
		if (!(at instanceof ConfigObject block) || !isResolved(at))
			throw cannot(ConfigUtil.joinPath(path) + " is put together from substitutions");

		String segment = secret.segments().get(path.size());
		List<String> keys;
		try {
			keys = SecretPath.ANY.equals(segment) ? List.copyOf(block.keySet())
					: block.containsKey(segment) ? List.of(segment) : List.of();
		} catch (ConfigException.NotResolved e) {
			throw cannot(ConfigUtil.joinPath(path) + " is put together from substitutions");
		}
		for (String key : keys)
		{
			List<String> next = new ArrayList<>(path);
			next.add(key);
			find(block.get(key), next, secret, found);
		}
	}

	private static boolean isResolved(ConfigValue value) {
		try {
			value.valueType();
			return true;
		} catch (ConfigException.NotResolved e) {
			return false;
		}
	}

	private static boolean isLoneSubstitution(ConfigValue value) {
		return !isResolved(value) && ConfigRedaction.isLoneSubstitution(value.render(AS_WRITTEN));
	}

	/** {@code secret = ${base.secret}}: the credential is then a setting nobody declared, elsewhere in the file. */
	private static void refuseWhatPointsIntoTheFile(ConfigObject root, List<String> path, ConfigValue value) throws Refused {
		if (value instanceof ConfigObject block && isResolved(value))
		{
			for (String key : block.keySet())
				refuseWhatPointsIntoTheFile(root, path, block.get(key));
			return;
		}
		Matcher substitution = SUBSTITUTION.matcher(isResolved(value) && ConfigValueType.LIST != value.valueType() ? ""
				: value.render(AS_WRITTEN));
		while (substitution.find())
			if (isInTheFile(root, ConfigUtil.splitPath(substitution.group(1))))
				throw cannot(ConfigUtil.joinPath(path) + " takes its value from another setting of the file, "
						+ substitution.group(1));
	}

	private static boolean isInTheFile(ConfigObject root, List<String> path) {
		ConfigValue at = root;
		try {
			for (String key : path)
			{
				if (!(at instanceof ConfigObject block))
					return !isResolved(at);
				if (!block.containsKey(key))
					return false;
				at = block.get(key);
			}
			return true;
		} catch (ConfigException.NotResolved e) {
			return true;
		}
	}

	// ---- checking --------------------------------------------------------------------------------------------

	/** The view, read again: each masked setting is the marker, and each one left is still nothing but a substitution. */
	private static void check(String text, Map<List<String>, ConfigValue> found, List<List<String>> masked)
			throws Refused {
		ConfigObject view;
		try {
			view = parse(text);
		} catch (ConfigException e) {
			// a block without '=' before it, replaced by a value: the file is sound and the view is not
			throw cannot(String.join(", ", masked.stream().map(ConfigUtil::joinPath).toList())
					+ " is written in a way that cannot be masked");
		}
		for (List<String> path : found.keySet())
		{
			ConfigValue value = view;
			for (String key : path)
				value = (value instanceof ConfigObject block) ? block.get(key) : null;
			boolean held = null != value && (masked.contains(path)
					? isResolved(value) && ConfigRedaction.MARKER.equals(value.unwrapped()) : isLoneSubstitution(value));
			if (!held)
				throw cannot(ConfigUtil.joinPath(path) + " is written in a way that cannot be masked");
		}
	}

	/** Every text a masked value consists of - what must not be anywhere in the view. */
	private static void literals(ConfigValue value, Set<String> values) {
		if (!isResolved(value))
		{
			Matcher part = QUOTED.matcher(value.render(AS_WRITTEN));
			while (part.find())
				addSearched(unquoted(part.group()), values);
		}
		else if (value instanceof ConfigObject block)
			block.values().forEach(each -> literals(each, values));
		else if (value instanceof List<?> list)
			list.forEach(each -> literals((ConfigValue) each, values));
		else
			addSearched(String.valueOf(value.unwrapped()), values);
	}

	/** As it is, and as a quoted string would spell it. */
	private static void addSearched(String literal, Set<String> values) {
		if (null == literal || literal.length() < MIN_SEARCHED || ConfigRedaction.MARKER.equals(literal))
			return;
		values.add(literal);
		String quoted = ConfigUtil.quoteString(literal);
		values.add(quoted.substring(1, quoted.length() - 1));
	}

	private static String unquoted(String quoted) {
		if (quoted.startsWith("\"\"\""))
			return quoted.substring(3, Math.max(3, quoted.length() - 3));
		try {
			return ConfigFactory.parseString("v = " + quoted, options(null)).getString("v");
		} catch (ConfigException e) {
			return quoted.substring(1, Math.max(1, quoted.length() - 1));
		}
	}

	// ---- the text: comments and quoted strings ---------------------------------------------------------------

	private static String withComments(String text, Iterable<String> keys, Set<String> values, boolean drop,
			ConfigRedaction.Counter counter) {
		List<String> names = new ArrayList<>();
		keys.forEach(names::add);
		StringBuilder out = new StringBuilder();
		int done = 0;
		for (int[] comment : spans(text, true))
		{
			String body = text.substring(comment[0], comment[1]);
			out.append(text, done, comment[0]);
			done = comment[1];
			if (drop)
			{
				out.append('#');
				counter.count(1);
				continue;
			}
			for (String value : values)
				if (body.contains(value))
				{
					body = body.replace(value, ConfigRedaction.MARKER);
					counter.count(1);
				}
			out.append(ConfigRedaction.comment(body, names, counter));
		}
		return out.append(text, done, text.length()).toString();
	}

	/** Each as often as it is there: one that is gone from one place may still stand in another. */
	private static List<String> quotedStrings(String text) {
		List<String> strings = new ArrayList<>();
		for (int[] string : spans(text, false))
			strings.add(text.substring(string[0], string[1]));
		return strings;
	}

	/** Where the comments are, or the quoted strings: {@code #} and {@code //} begin a comment outside a quoted string only. */
	private static List<int[]> spans(String text, boolean comments) {
		List<int[]> spans = new ArrayList<>();
		int i = 0;
		while (i < text.length())
		{
			int start = i;
			boolean comment = text.startsWith("#", i) || text.startsWith("//", i);
			if (comment)
				while (i < text.length() && -1 == "\r\n".indexOf(text.charAt(i)))
					i++;
			else if (text.startsWith("\"\"\"", i))
			{
				int end = text.indexOf("\"\"\"", i + 3);
				i = (-1 == end) ? text.length() : end + 3;
				while (i < text.length() && '"' == text.charAt(i))   // the last three of a run end it
					i++;
			}
			else if ('"' == text.charAt(i))
			{
				i++;
				while (i < text.length() && '"' != text.charAt(i) && '\n' != text.charAt(i))
					i += ('\\' == text.charAt(i)) ? 2 : 1;
				i = Math.min(i + 1, text.length());
			}
			else
			{
				i++;
				continue;
			}
			if (comment == comments)
				spans.add(new int[] { start, i });
		}
		return spans;
	}
}
