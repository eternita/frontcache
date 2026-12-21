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
package org.frontcache.console.auth;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The name of the management key this console sends each edge (2.17.0), as the edge told it ({@code get-key-info}) -
 * what an audit event records beside each {@code edgeOutcome}. A name, never the key: {@code apiKey} and its siblings
 * stay in {@code NEVER_RECORDED}.
 *
 * Filled by the console's key-info cache; an edge it has not asked yet has no name here, and its outcome is recorded
 * without one rather than after a round trip.
 */
public final class EdgeKeyNames {

	private static final int MAX_EDGES = 10_000;

	private static final Map<String, String> NAMES = new ConcurrentHashMap<>();

	private EdgeKeyNames() {
	}

	/** Remembers the name of the key sent to the edge; null forgets it. */
	public static void record(String edgeURL, String keyName) {
		if (null == edgeURL)
			return;
		String edge = EdgeScope.canonical(edgeURL);
		if (null == keyName)
			NAMES.remove(edge);
		else if (NAMES.size() < MAX_EDGES || NAMES.containsKey(edge))
			NAMES.put(edge, keyName);
	}

	/** The name of the key this console sends the edge, or null when it does not know it. */
	public static String of(String edgeURL) {
		return (null == edgeURL) ? null : NAMES.get(EdgeScope.canonical(edgeURL));
	}

	/** for tests */
	static void clear() {
		NAMES.clear();
	}
}
