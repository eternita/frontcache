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

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.frontcache.client.FrontCacheClient;

/**
 * The edges this server may reach, from the environment: the two variables the operator skill uses, so whoever runs the
 * skill already has them. Read whole or refused whole: a server that starts with fewer edges than its operator wrote
 * answers for a fleet it does not see. {@link SettingsFile} is the other way to name them.
 */
public final class EdgeList {

	/** The edges' base URLs, separated by white space. */
	public static final String EDGES = "FRONTCACHE_EDGES";

	/** The management key sent to every one of them; absent for nodes that have none. */
	public static final String API_KEY = "FRONTCACHE_API_KEY";

	private EdgeList() {
	}

	/**
	 * @throws IllegalArgumentException when the list is absent or an entry is not usable. The message never quotes an
	 *                                  entry: a URL may carry credentials
	 */
	public static List<Edge> fromEnvironment(Map<String, String> environment) {
		String urls = environment.getOrDefault(EDGES, "").trim();
		if (urls.isEmpty())
			throw new IllegalArgumentException(EDGES + " is not set - the edges' base URLs, separated by spaces,"
					+ " e.g. \"http://10.0.1.5:9080 http://10.0.2.5:9080\"");

		String key = environment.getOrDefault(API_KEY, "").trim();
		List<Edge> edges = new ArrayList<>();
		Set<String> labels = new HashSet<>();
		for (String url : urls.split("\\s+")) {
			String where = EDGES + ", entry " + (edges.size() + 1);
			String label = EdgeUrl.of(url, where).hostAndPort();
			if (!labels.add(label))
				throw new IllegalArgumentException(where + " names " + label + " a second time");
			edges.add(new Edge(label, new FrontCacheClient(url, key.isEmpty() ? null : key)));
		}
		return List.copyOf(edges);
	}
}
