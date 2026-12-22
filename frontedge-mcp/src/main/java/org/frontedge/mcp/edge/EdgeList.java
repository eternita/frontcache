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

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.frontcache.client.FrontCacheClient;

/**
 * The edges this server may reach, read once at start and read whole or refused whole: a server that starts with fewer
 * edges than its operator wrote answers for a fleet it does not see.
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
			String label = label(url, where);
			if (!labels.add(label))
				throw new IllegalArgumentException(where + " names " + label + " a second time");
			edges.add(new Edge(label, new FrontCacheClient(url, key.isEmpty() ? null : key)));
		}
		return List.copyOf(edges);
	}

	/** {@code host:port}: two nodes on one host stay two edges, and a node keeps one name however its URL is written. */
	private static String label(String url, String where) {
		URI uri;
		try {
			uri = new URI(url);
		} catch (URISyntaxException e) {
			throw new IllegalArgumentException(where + " is not a URL");   // the cause would quote it
		}
		boolean https = "https".equalsIgnoreCase(uri.getScheme());
		if (!https && !"http".equalsIgnoreCase(uri.getScheme()) || null == uri.getHost())
			throw new IllegalArgumentException(where + " is not an http or https URL with a host");
		if (null != uri.getRawUserInfo())
			throw new IllegalArgumentException(where + " carries credentials - the key goes in " + API_KEY);
		if (null != uri.getRawQuery() || null != uri.getRawFragment())
			throw new IllegalArgumentException(where + " has a query or a fragment - give the node's base URL");

		int port = -1 != uri.getPort() ? uri.getPort() : https ? 443 : 80;
		return uri.getHost().toLowerCase(Locale.ROOT) + ":" + port;
	}
}
