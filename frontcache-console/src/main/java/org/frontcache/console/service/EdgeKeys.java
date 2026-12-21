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
package org.frontcache.console.service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.frontcache.client.FrontCacheClient;
import org.frontcache.console.auth.EdgeKeyNames;
import org.frontcache.console.auth.EdgeScope;
import org.frontcache.console.model.EdgeKey;
import org.frontcache.io.GetKeyInfoActionResponse;

/**
 * Each edge's answer to {@code get-key-info} for the key this console sends it (2.17.0), kept a minute: a screen asks
 * it for every edge it shows, and a key's scopes change when the node's keys file does - which is minutes, not
 * requests. An edge that did not answer is not kept, so it is asked again next time.
 */
final class EdgeKeys {

	static final long TTL_MILLIS = 60_000L;

	private static final int MAX_ENTRIES = 10_000;

	private record Cached(EdgeKey key, long at) {
	}

	private static final Map<String, Cached> CACHE = new ConcurrentHashMap<>();

	private EdgeKeys() {
	}

	/**
	 * The edge's key, asked now unless asked within the minute. Never null. Kept per edge AND per key sent (its
	 * fingerprint, never the key): a console reload that changes an edge's {@code apiKey} asks again at once.
	 */
	static EdgeKey of(FrontCacheClient client) {
		String url = EdgeScope.canonical(client.getFrontCacheURL());
		String cacheKey = url + ' ' + client.keyFingerprint();
		long now = System.currentTimeMillis();
		Cached cached = CACHE.get(cacheKey);
		if (null != cached && now - cached.at() < TTL_MILLIS)
			return cached.key();

		GetKeyInfoActionResponse answer = null;
		try {
			answer = client.getKeyInfo();
		} catch (RuntimeException e) {
			// unreachable, below
		}
		EdgeKey key = EdgeKey.of(url, label(url), answer);
		if (null != answer)
		{
			if (CACHE.size() > MAX_ENTRIES)
				CACHE.clear();   // a console has a fleet, not this many - a bound, not a policy
			CACHE.put(cacheKey, new Cached(key, now));
			EdgeKeyNames.record(url, key.getName());
		}
		return key;
	}

	/** host:port - never {@code FrontCacheClient.getName()}, which makes two nodes on one host one. */
	static String label(String url) {
		try {
			java.net.URI uri = java.net.URI.create(url);
			return (uri.getPort() < 0) ? uri.getHost() : uri.getHost() + ":" + uri.getPort();
		} catch (RuntimeException e) {
			return url;
		}
	}

	/** for tests */
	static void clear() {
		CACHE.clear();
	}
}
