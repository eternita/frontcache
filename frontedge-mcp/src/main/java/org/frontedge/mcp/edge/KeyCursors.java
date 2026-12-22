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

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Where the next page of an edge's keys starts, by a name that says nothing. A node resumes after the last key itself,
 * and that key is shown masked - handing the real one out as the cursor would undo the masking.
 */
final class KeyCursors {

	private static final int MAX = 256;

	private record Cursor(String edge, String key) {
	}

	private final Map<String, Cursor> cursors = new LinkedHashMap<>() {
		private static final long serialVersionUID = 1L;

		@Override
		protected boolean removeEldestEntry(Map.Entry<String, Cursor> eldest) {
			return MAX < size();
		}
	};
	private int count;

	synchronized String remember(String edge, String key) {
		String name = "page-" + ++count;
		cursors.put(name, new Cursor(edge, key));
		return name;
	}

	/** The key, or null when the name is none of this edge's. */
	synchronized String key(String edge, String name) {
		Cursor cursor = cursors.get(name);
		return null != cursor && cursor.edge().equals(edge) ? cursor.key() : null;
	}
}
