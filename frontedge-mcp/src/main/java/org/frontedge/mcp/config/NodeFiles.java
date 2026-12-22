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
package org.frontedge.mcp.config;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The lists a rule reads from the node's {@code conf/} ({@code client-ip:@bots/google.txt}). They are not here, and the
 * parser would look for them on this machine - so each is replaced by one value of its kind before a line is parsed, and
 * put back in what the parser says. A name the node would refuse as a path is left for the parser to refuse.
 */
final class NodeFiles {

	private static final Pattern REFERENCE = Pattern.compile("(client-ip|ja4)(\\s*:\\s*)@([^;|]*)");

	/** The value a reference was replaced by, to the reference as written. */
	private final Map<String, String> replacements = new LinkedHashMap<>();
	private final Map<String, String> names = new LinkedHashMap<>();

	String replaced(String line) {
		return REFERENCE.matcher(line).replaceAll(match -> {
			String name = match.group(3).trim();
			if (!isPlainPath(name))
				return Matcher.quoteReplacement(match.group());
			String type = match.group(1);
			String value = names.computeIfAbsent(type + ":@" + name, reference -> value(type, names.size() + 1));
			replacements.put(type + ":" + value, type + ":@" + name);
			return Matcher.quoteReplacement(type + ":" + value + match.group(3).substring(match.group(3).stripTrailing().length()));
		});
	}

	/** Each of one length, so none is the start of another. */
	private static String value(String type, int number) {
		return "ja4".equals(type) ? String.format("t13d1516h2_%012x_02713d6af862", number)
				: String.format("198.18.%d.%d", 100 + number / 100, 100 + number % 100);
	}

	private static boolean isPlainPath(String name) {
		return !name.isEmpty() && !name.startsWith("/") && !name.contains("..") && !name.contains(":")
				&& !name.contains("\\");
	}

	String restored(String message) {
		for (Map.Entry<String, String> replacement : replacements.entrySet())
			message = message.replace(replacement.getKey(), replacement.getValue());
		return message;
	}

	Collection<String> named() {
		return names.keySet().stream().map(reference -> reference.substring(reference.indexOf('@') + 1)).distinct().toList();
	}
}
