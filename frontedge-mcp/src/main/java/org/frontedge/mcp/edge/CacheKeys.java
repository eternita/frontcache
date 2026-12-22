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
package org.frontedge.mcp.edge;

import java.util.regex.Pattern;

/**
 * A cache key as it may be shown. It is the page's URL, query included, and a query can carry a password-reset token or
 * an e-mail address: the names stay, the values go.
 */
final class CacheKeys {

	/** A path's own parameters: {@code ;jsessionid=...}. */
	private static final Pattern PATH_PARAMETER = Pattern.compile("(;[^=;/?]*=)[^;/?]+");

	private CacheKeys() {
	}

	static String masked(String key) {
		// a request's path holds no '?' of its own, so the first one starts the query
		int query = key.indexOf('?');
		String path = PATH_PARAMETER.matcher(-1 == query ? key : key.substring(0, query)).replaceAll("$1…");
		if (-1 == query)
			return path;

		StringBuilder masked = new StringBuilder(path);
		char separator = '?';
		for (String parameter : key.substring(query + 1).split("&", -1)) {
			int equals = parameter.indexOf('=');
			masked.append(separator);
			// a parameter with no '=' may be the token itself
			if (-1 != equals)
				masked.append(parameter, 0, equals + 1);
			if (equals + 1 < parameter.length())
				masked.append('…');
			separator = '&';
		}
		return masked.toString();
	}
}
