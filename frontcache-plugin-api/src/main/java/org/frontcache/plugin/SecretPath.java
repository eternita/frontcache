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
package org.frontcache.plugin;

import java.util.List;
import java.util.regex.Pattern;

/**
 * One entry of a manifest's {@code secrets} (2.17.0): the path of a setting whose value is a credential, from the
 * config file's root - {@code alerts.sinks.*.url}. {@code *} stands for exactly one segment; there is no {@code **}
 * and no expression. A path that names an object or a list means the whole of it.
 */
public record SecretPath(List<String> segments) {

	/** The segment that stands for any one key. */
	public static final String ANY = "*";

	/** What a manifest may write: plain keys and {@code *}, separated by dots. */
	public static final Pattern SYNTAX = Pattern.compile("(\\*|[A-Za-z0-9_-]{1,64})(\\.(\\*|[A-Za-z0-9_-]{1,64})){0,15}");

	public SecretPath {
		segments = List.copyOf(segments);
	}

	/** @throws IllegalArgumentException when the text is not a path as {@link #SYNTAX} has it */
	public static SecretPath parse(String path) {
		if (null == path || !SYNTAX.matcher(path).matches())
			throw new IllegalArgumentException("'" + path + "' is not a path of plain keys and '*'");
		return new SecretPath(List.of(path.split("\\.")));
	}

	/** Whether this names the setting at {@code path} - a concrete path, one element per key. */
	public boolean matches(List<String> path) {
		if (segments.size() != path.size())
			return false;
		for (int i = 0; i < segments.size(); i++)
			if (!ANY.equals(segments.get(i)) && !segments.get(i).equals(path.get(i)))
				return false;
		return true;
	}

	/** The setting's own key, or null when the path ends in {@code *}. */
	public String key() {
		String last = segments.get(segments.size() - 1);
		return ANY.equals(last) ? null : last;
	}

	@Override
	public String toString() {
		return String.join(".", segments);
	}
}
