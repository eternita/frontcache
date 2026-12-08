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
package org.frontcache.resilience;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The command keys, in one place.
 *
 * A command key is not an internal name. It owns a circuit breaker, a bulkhead and a time limiter;
 * it is the {@code <key>} in {@code resilience.command.<key>.*}; it is the {@code name} field of a
 * dashboard frame; and it is the {@code command} label on every {@code frontcache_*} metric series.
 * They were string literals scattered across the {@code FC_*} classes until 2.9.0 renamed four of
 * them and found them by grep. 2.15.0 renamed the two front-door keys again, {@code Input-Request}
 * to {@code Cache-Input} and {@code Include-Request} to {@code Cache-Include}.
 *
 * <h2>What each one covers</h2>
 *
 * <ul>
 * <li>{@code Cache-Input} - a request from a client. The dashboard's headline traffic figure.</li>
 * <li>{@code Cache-Include} - an include arriving back through this node's own front door.</li>
 * <li>{@code Warm-Request} - the cache warmer's own request, sent to this node's front door. Reads
 *     zero except during a warm run, which is the point: warm traffic stays off the headline number
 *     and off {@code Cache-Input}'s bulkhead.</li>
 * <li>{@code Cache-Hit} - a cache lookup. Every lookup, hit or miss, hence the surrounding command.</li>
 * <li>{@code Cache-Miss} - the origin call a cache miss makes.</li>
 * <li>{@code Cache-Bypass} - the origin call a request that never consults the cache makes.</li>
 * </ul>
 *
 * <h2>{@code Cache-Miss} is two pre-2.9.0 keys combined</h2>
 *
 * {@code Cache-Origin-http} (a socket to the origin) and {@code Cache-Origin-filter} (the filter
 * chain of the app Frontcache is installed in) named the TRANSPORT, which is a property of how the
 * node is deployed rather than of what the command does - both are "the origin call behind a cache
 * miss", and an operator tuning one always wanted the same number in the other. They now share one
 * key, and therefore one breaker, one bulkhead and one row on the dashboard.
 *
 * <b>That is a behaviour change on a filter-mode node, and only there.</b> A standalone node only
 * ever used the http one. A filter-mode node uses the filter chain for the page's own origin call
 * and HTTP for include fetches ({@code fetchOverHttp} is always HTTP, never the chain), so it had
 * two independent breakers over the same origin and now has one. Sharing is the more correct answer
 * - it is one origin, and a breaker that sees all of its failures opens on evidence the split
 * version threw away - but the concurrency permits are now shared too.
 *
 * <h2>The old names still configure the new ones</h2>
 *
 * {@link #LEGACY_COMMAND_KEYS} maps each key to the name it replaced, which it inherits settings from
 * when a {@code resilience.properties} says nothing about the new name - one rename per entry, so a
 * key renamed twice is two entries and resolves through both. Renaming a command key without
 * this would silently reset that command to the built-in defaults - {@code timeout=1000},
 * {@code maxConcurrentRequests=10} - on every node whose file predates the rename. For an origin
 * call tuned to 10 or 20 seconds, that is not a metrics change, it is an outage. See
 * {@code FcResilienceConfig}, which walks the chain.
 */
public class FcCommandKeys {

	/** A request from a client - what an operator reads as "how much traffic is this node taking". */
	public static final String CACHE_INPUT = "Cache-Input";

	/** A Frontcache include arriving back through this node's own front door. */
	public static final String CACHE_INCLUDE = "Cache-Include";

	/**
	 * The cache warmer's loopback request - see {@code org.frontcache.warmer.WarmRequest}.
	 *
	 * Not a rename, so it has no {@link #LEGACY_COMMAND_KEYS} entry. It inherits
	 * {@code Cache-Input}'s settings instead ({@code FcResilienceConfig}), which is what a warm
	 * request would have run under before the key existed - without that an un-edited
	 * resilience.properties would give it the built-in {@code timeout=1000}, and every page slower than
	 * a second would fail to warm.
	 */
	public static final String WARM_REQUEST = "Warm-Request";

	/** A cache lookup - every lookup, whether it hits or misses. */
	public static final String CACHE_HIT = "Cache-Hit";

	/** The origin call behind a cache miss, whichever transport reaches the origin. */
	public static final String CACHE_MISS = "Cache-Miss";

	/** The origin call for a request that bypasses the cache entirely. */
	public static final String CACHE_BYPASS = "Cache-Bypass";

	/**
	 * The thread pool every THREAD-isolated origin call runs on - {@link #CACHE_MISS} and
	 * {@link #CACHE_BYPASS} both.
	 *
	 * Named after what the pool is for rather than after either of the commands that use it: "calls to
	 * the origin" is the property those two share, and it is what an operator is sizing when they set
	 * {@code coreSize}. Called {@code OriginHitsPool} through 2.8, after the command key that became
	 * {@code Cache-Bypass} - which was the RARER of the two paths, so the old name pointed at the one
	 * that does not fill the pool.
	 */
	public static final String ORIGIN_POOL = "OriginPool";

	/**
	 * Key -> the name it replaced, whose settings it falls back on.
	 *
	 * A LinkedHashMap because the order is the order these are reported in, and a stable order makes
	 * the startup line and any test over it deterministic.
	 *
	 * <b>One rename per entry, never a key's oldest name.</b> The front-door keys were renamed twice -
	 * {@code Input-Requests} became {@code Input-Request} in 2.9.0 and {@code Cache-Input} in 2.15.0 - so
	 * each is two entries, and {@code FcResilienceConfig} walks them as a chain. Pointing
	 * {@code Cache-Input} straight at {@code Input-Requests} would skip {@code Input-Request}, which is
	 * what every file written between 2.9.0 and 2.15.0 says - the shipped one included.
	 *
	 * {@code Cache-Miss} inherits from {@code Cache-Origin-http} rather than {@code Cache-Origin-filter}
	 * because the http one is the key every deployment mode used - a filter-mode node fetches its
	 * includes over HTTP. A node that deliberately tuned the two differently is the one case this
	 * cannot carry over, and it has to set {@code resilience.command.Cache-Miss.*} explicitly.
	 *
	 * {@code Cache-Hit} is a spelling change only: it was {@code Cache-Hits} before 2.9.0, and it was the
	 * last key left in the plural once the other renames put the rest in the singular. Nothing about the
	 * command moved - it is still every cache lookup - but the key is a config contract all the same, so
	 * an un-edited file keeps configuring it through the old name. The 2.15.0 renames of the front-door
	 * keys are spelling only too, and for the same reason are entries here all the same.
	 */
	public static final Map<String, String> LEGACY_COMMAND_KEYS;
	static {
		Map<String, String> m = new LinkedHashMap<String, String>();
		m.put(CACHE_INPUT, "Input-Request");
		m.put(CACHE_INCLUDE, "Include-Request");
		m.put("Input-Request", "Input-Requests");
		m.put("Include-Request", "Include-Requests");
		m.put(CACHE_HIT, "Cache-Hits");
		m.put(CACHE_MISS, "Cache-Origin-http");
		m.put(CACHE_BYPASS, "Origin-Hits");
		LEGACY_COMMAND_KEYS = Collections.unmodifiableMap(m);
	}

	/**
	 * New thread-pool key -> the pre-2.9.0 key whose settings it falls back on.
	 *
	 * The same reasoning as {@link #LEGACY_COMMAND_KEYS}, and if anything a sharper failure. A pool
	 * key that resolves to nothing does not stop at a merely different number: {@code coreSize} falls
	 * to {@code threadpool.default.coreSize}, and on a file that never set one, to the built-in 10.
	 * A node whose operator had tuned {@code OriginHitsPool.coreSize=200} would come up capping every
	 * origin call at ten threads, having changed nothing.
	 */
	public static final Map<String, String> LEGACY_THREAD_POOL_KEYS;
	static {
		Map<String, String> m = new LinkedHashMap<String, String>();
		m.put(ORIGIN_POOL, "OriginHitsPool");
		LEGACY_THREAD_POOL_KEYS = Collections.unmodifiableMap(m);
	}

	private FcCommandKeys() { }

}
