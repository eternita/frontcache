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
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Whether a started plugin is doing its job - so that one whose whole output is being discarded, or that says itself it
 * has nothing current to work from, does not look healthy. Two things make a started plugin <b>degraded</b>: a list it
 * has not been able to write ({@code writeList}, 2.15.0), and what it reports of itself
 * ({@code PluginContext.reportHealth}, 2.16.0). {@code get-node-stats} then shows the state {@code degraded} with the
 * reason, the {@code frontcache_plugin_state} gauge reads 0, and a {@code plugin.state} event says {@code degraded} -
 * then {@code started} once every such list has been written again <i>and</i> the plugin has taken its report back, so
 * an alert rule {@code state = [failed, refused, degraded], resolve = true} pages and clears. One event each way,
 * whatever the number of failed writes, reports and causes in between.
 *
 * <ul>
 * <li>A refusal of the file (another plugin's, an operator's) degrades at once - it does not go away by itself.</li>
 * <li>Any other failure (I/O: a full disk, permissions) degrades once the list has failed for {@link #DEGRADED_AFTER_MILLIS}
 *     without a good write - a plugin retrying a transient failure does not page. It is judged on the plugin's next
 *     failed write; the plugins that write lists retry.</li>
 * <li>An entry that is not an address ({@code IllegalArgumentException}) is the plugin's own mistake, thrown at it, and
 *     is not counted here.</li>
 * <li>A report degrades at once and lasts until the plugin reports null: the plugin is the judge of its own trouble,
 *     and of how long it waited before saying so. Its reason is the plugin's text, so it is cut to one line of at most
 *     {@link #MAX_REASON} characters before it reaches a log, {@code get-node-stats} or an event.</li>
 * <li>While degraded, the ERROR is logged again every {@link #RELOG_MILLIS}, on the plugin's next failed write or
 *     report: one line among a day's logs goes unnoticed, and a list can stay empty for days behind it.</li>
 * <li>A plugin's records are dropped when the plugins stop, and before each start of it: a start begins clean, and
 *     announces its own state. A report is taken only between the plugins' start and their stop - one made from
 *     {@code stop}, or by a thread that outlived it, would otherwise be a stale {@code degraded} in the next start.</li>
 * </ul>
 *
 * The slot's own state stays {@code STARTED} - every check that dispatches to a started plugin is unchanged; only what
 * is reported says {@code degraded}.
 */
final class PluginHealth {

	private static final Logger logger = LoggerFactory.getLogger(PluginHealth.class);

	static final String DEGRADED = "degraded";

	static final long DEGRADED_AFTER_MILLIS = TimeUnit.SECONDS.toMillis(60);

	static final long RELOG_MILLIS = TimeUnit.MINUTES.toMillis(10);

	/** What is kept of a reported reason. */
	static final int MAX_REASON = 500;

	/** The reason of a report that gave a blank one - still a report: only null takes one back. */
	static final String NO_REASON = "no reason given";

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

	/** What a plugin says is wrong with it. */
	private static final class Reported {
		String reason;
		boolean logged;
		long loggedAt;
	}

	/** plugin id -> list name -> its failure; guarded by the class. */
	private static final Map<String, Map<String, Failing>> FAILING = new HashMap<>();

	/** plugin id -> its own report; guarded by the class. */
	private static final Map<String, Reported> REPORTED = new HashMap<>();

	/** The plugins announced as degraded; guarded by the class. */
	private static final Set<String> DEGRADED_PLUGINS = new HashSet<>();

	/** Whether the plugins are started and not stopped: reports are taken only then. Guarded by the class. */
	private static boolean accepting = false;

	private static volatile LongSupplier clock = System::currentTimeMillis;

	private PluginHealth() {
	}

	/** {@code conf/lists/<list>.txt} was written. */
	static void written(String plugin, String list) {
		String announce = null;
		synchronized (PluginHealth.class) {
			Map<String, Failing> lists = FAILING.get(plugin);
			if (null == lists || null == lists.remove(list))
				return;
			if (lists.isEmpty())
				FAILING.remove(plugin);
			if (!DEGRADED_PLUGINS.contains(plugin) || null != reason(plugin))
				return;
			DEGRADED_PLUGINS.remove(plugin);
			announce = "conf/lists/" + list + ".txt is written again";
		}
		recovered(plugin, announce);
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
		synchronized (PluginHealth.class) {
			Failing failing = FAILING.computeIfAbsent(plugin, p -> new HashMap<>()).computeIfAbsent(list,
					l -> new Failing(now));
			failing.reason = "conf/lists/" + list + ".txt cannot be written since "
					+ Instant.ofEpochMilli(failing.since).truncatedTo(ChronoUnit.SECONDS) + ": " + message;
			if (!failing.degrading && (refused || now - failing.since >= DEGRADED_AFTER_MILLIS))
				failing.degrading = true;
			if (!failing.degrading)
				return;
			if (DEGRADED_PLUGINS.add(plugin))
			{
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

	/**
	 * {@code PluginContext.reportHealth}: the plugin says what stops it doing its job, or - null - that nothing does
	 * any more. Ignored while the plugins are not started.
	 */
	static void reported(String plugin, String reason) {
		if (null == reason)
		{
			String announce;
			synchronized (PluginHealth.class) {
				if (!accepting || null == REPORTED.remove(plugin))
					return;
				if (!DEGRADED_PLUGINS.contains(plugin) || null != reason(plugin))
					return;
				DEGRADED_PLUGINS.remove(plugin);
				announce = "it reports that it is doing its job again";
			}
			recovered(plugin, announce);
			return;
		}

		String text = oneLine(reason);
		long now = clock.getAsLong();
		String announce = null;
		String relog = null;
		synchronized (PluginHealth.class) {
			if (!accepting)
				return;
			Reported report = REPORTED.computeIfAbsent(plugin, p -> new Reported());
			report.reason = text;
			if (DEGRADED_PLUGINS.add(plugin))
				announce = text;
			else if (!report.logged || now - report.loggedAt >= RELOG_MILLIS)
				relog = text;
			if (null != announce || null != relog)
			{
				report.logged = true;
				report.loggedAt = now;
			}
		}
		if (null != announce)
		{
			logger.error("Plugin '{}' is degraded - it reports that it is not doing its job: {}", plugin, announce);
			CoreEvents.pluginStateChanged(plugin, DEGRADED, announce);
		}
		else if (null != relog)
			logger.error("Plugin '{}' is still degraded: {}", plugin, relog);
	}

	private static void recovered(String plugin, String why) {
		logger.info("Plugin '{}' is no longer degraded: {}", plugin, why);
		CoreEvents.pluginStateChanged(plugin, FrontcachePlugins.State.STARTED.label(), why);
	}

	/**
	 * A plugin's reason as the node repeats it: one line, at most {@link #MAX_REASON} characters. The text is a
	 * plugin's - possibly built from what it fetched - and goes into the log, {@code get-node-stats} and alerts.
	 */
	static String oneLine(String reason) {
		char[] chars = reason.toCharArray();
		for (int i = 0; i < chars.length; i++) {
			int type = Character.getType(chars[i]);
			if (Character.isISOControl(chars[i]) || Character.LINE_SEPARATOR == type || Character.PARAGRAPH_SEPARATOR == type)
				chars[i] = ' ';
		}
		String text = new String(chars).strip();
		if (text.isEmpty())
			return NO_REASON;
		if (text.length() <= MAX_REASON)
			return text;
		int end = MAX_REASON;
		if (Character.isHighSurrogate(text.charAt(end - 1)))
			end--; // never half a character
		return text.substring(0, end) + "...";
	}

	/**
	 * Why the plugin is degraded - its first degrading list's reason, then what it reports itself; null when it is
	 * not.
	 */
	static synchronized String degradedReason(String plugin) {
		return DEGRADED_PLUGINS.contains(plugin) ? reason(plugin) : null;
	}

	private static String reason(String plugin) {
		String list = degradingReason(plugin);
		Reported report = REPORTED.get(plugin);
		if (null == report)
			return list;
		return (null == list) ? report.reason : list + "; " + report.reason;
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

	/** The plugins are starting: reports are taken from here to the next {@link #clear()}. */
	static synchronized void open() {
		accepting = true;
	}

	/** One plugin is about to start: whatever an earlier start of it left goes - it announces its own state. */
	static synchronized void forget(String plugin) {
		FAILING.remove(plugin);
		REPORTED.remove(plugin);
		DEGRADED_PLUGINS.remove(plugin);
	}

	/** The plugins stopped: every record goes, and no report is taken - a start announces its own state. */
	static synchronized void clear() {
		accepting = false;
		FAILING.clear();
		REPORTED.clear();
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

	/** For tests: how many plugins have a report of their own standing. */
	static synchronized int reports() {
		return REPORTED.size();
	}
}
