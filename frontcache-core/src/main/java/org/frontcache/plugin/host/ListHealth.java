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

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Whether a plugin's {@code writeList} calls are reaching their file - so that a plugin whose whole output is being
 * discarded does not look healthy (2.15.0). A started plugin with a list it has not been able to write is
 * <b>degraded</b>: {@code get-node-stats} shows the state {@code degraded} with the reason, the
 * {@code frontcache_plugin_state} gauge reads 0, and a {@code plugin.state} event says {@code degraded} - then
 * {@code started} once every such list has been written again, so an alert rule {@code state = [failed, refused,
 * degraded], resolve = true} pages and clears.
 *
 * <ul>
 * <li>A refusal of the file (another plugin's, an operator's) degrades at once - it does not go away by itself.</li>
 * <li>Any other failure (I/O: a full disk, permissions) degrades once the list has failed for {@link #DEGRADED_AFTER_MILLIS}
 *     without a good write - a plugin retrying a transient failure does not page. It is judged on the plugin's next
 *     failed write; the plugins that write lists retry.</li>
 * <li>An entry that is not an address ({@code IllegalArgumentException}) is the plugin's own mistake, thrown at it, and
 *     is not counted here.</li>
 * <li>While degraded, the ERROR is logged again every {@link #RELOG_MILLIS}: one line among a day's logs goes
 *     unnoticed, and a list can stay empty for days behind it.</li>
 * <li>A plugin's records are dropped when the plugins stop: a reload's start begins clean, and announces
 *     {@code started} itself.</li>
 * </ul>
 *
 * The slot's own state stays {@code STARTED} - every check that dispatches to a started plugin is unchanged; only what
 * is reported says {@code degraded}.
 */
final class ListHealth {

	private static final Logger logger = LoggerFactory.getLogger(ListHealth.class);

	static final String DEGRADED = "degraded";

	static final long DEGRADED_AFTER_MILLIS = TimeUnit.SECONDS.toMillis(60);

	static final long RELOG_MILLIS = TimeUnit.MINUTES.toMillis(10);

	/** One list of one plugin that is failing. */
	private static final class Failing {
		final long since;
		String reason;
		boolean degrading;
		long loggedAt;

		Failing(long since) {
			this.since = since;
		}
	}

	/** plugin id -> list name -> its failure; guarded by the class. */
	private static final Map<String, Map<String, Failing>> FAILING = new HashMap<>();

	/** The plugins announced as degraded; guarded by the class. */
	private static final Map<String, String> DEGRADED_PLUGINS = new HashMap<>();

	private static volatile LongSupplier clock = System::currentTimeMillis;

	private ListHealth() {
	}

	/** {@code conf/lists/<list>.txt} was written. */
	static void written(String plugin, String list) {
		String announce = null;
		synchronized (ListHealth.class) {
			Map<String, Failing> lists = FAILING.get(plugin);
			if (null == lists || null == lists.remove(list))
				return;
			if (lists.isEmpty())
				FAILING.remove(plugin);
			if (!DEGRADED_PLUGINS.containsKey(plugin) || null != degradingReason(plugin))
				return;
			DEGRADED_PLUGINS.remove(plugin);
			announce = "conf/lists/" + list + ".txt is written again";
		}
		logger.info("Plugin '{}' is no longer degraded: {}", plugin, announce);
		CoreEvents.pluginStateChanged(plugin, FrontcachePlugins.State.STARTED.label(), announce);
	}

	/**
	 * Writing {@code conf/lists/<list>.txt} failed.
	 *
	 * @param refused the file is not this plugin's - it will not become writable by retrying
	 */
	static void failed(String plugin, String list, boolean refused, String message) {
		long now = clock.getAsLong();
		String announce = null;
		String relog = null;
		synchronized (ListHealth.class) {
			Failing failing = FAILING.computeIfAbsent(plugin, p -> new HashMap<>()).computeIfAbsent(list,
					l -> new Failing(now));
			failing.reason = "conf/lists/" + list + ".txt cannot be written since "
					+ Instant.ofEpochMilli(failing.since).truncatedTo(ChronoUnit.SECONDS) + ": " + message;
			if (!failing.degrading && (refused || now - failing.since >= DEGRADED_AFTER_MILLIS))
				failing.degrading = true;
			if (!failing.degrading)
				return;
			if (!DEGRADED_PLUGINS.containsKey(plugin))
			{
				DEGRADED_PLUGINS.put(plugin, failing.reason);
				failing.loggedAt = now;
				announce = failing.reason;
			}
			else if (now - failing.loggedAt >= RELOG_MILLIS)
			{
				failing.loggedAt = now;
				relog = failing.reason;
			}
		}
		if (null != announce)
		{
			logger.error("Plugin '{}' is degraded - what it writes is not reaching the rules that read it (logged again"
					+ " every {} minutes while it lasts): {}", plugin, TimeUnit.MILLISECONDS.toMinutes(RELOG_MILLIS), announce);
			CoreEvents.pluginStateChanged(plugin, DEGRADED, announce);
		}
		else if (null != relog)
			logger.error("Plugin '{}' is still degraded: {}", plugin, relog);
	}

	/** Why the plugin is degraded - its first degrading list's reason; null when it is not. */
	static synchronized String degradedReason(String plugin) {
		return DEGRADED_PLUGINS.containsKey(plugin) ? degradingReason(plugin) : null;
	}

	private static String degradingReason(String plugin) {
		Map<String, Failing> lists = FAILING.get(plugin);
		if (null == lists)
			return null;
		for (Failing failing : lists.values())
			if (failing.degrading)
				return failing.reason;
		return null;
	}

	/** The plugins stopped: every record goes - a start announces its own state. */
	static synchronized void clear() {
		FAILING.clear();
		DEGRADED_PLUGINS.clear();
	}

	/** For tests. */
	static void clock(LongSupplier millis) {
		clock = (null == millis) ? System::currentTimeMillis : millis;
	}

	/** For tests: how many lists are failing, across plugins. */
	static synchronized int failingLists() {
		return FAILING.values().stream().mapToInt(Map::size).sum();
	}
}
