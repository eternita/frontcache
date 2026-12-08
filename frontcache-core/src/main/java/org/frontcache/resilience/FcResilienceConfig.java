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

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.frontcache.FCConfig;
import org.frontcache.resilience.FcCommandConfig.Isolation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads conf/resilience.properties into plain {@link Properties} and resolves per-command settings from
 * it, replacing the Archaius {@code ConfigurationManager.install()} path.
 *
 * That replacement is most of the point. Archaius accepted an install once per JVM, globally, which is
 * why {@code FCConfig} used to carry an {@code isConfigurationInstalled()} branch and why
 * {@code FrontcacheConfigBootstrapListener} existed at all: whoever touched Archaius first won, so if
 * the dashboard stream was hit before any page request, every per-command override in the file was
 * silently dropped. Here the file is just a Properties object read at first use. Both workarounds are
 * deleted and that entire class of startup-ordering bug is no longer possible.
 *
 * Key resolution: {@code resilience.command.<key>.<prop>}, then {@code hystrix.command.<key>.<prop>},
 * then the same two at {@code default} scope, then the built-in default. The {@code hystrix.*} prefix is
 * the pre-2.7 spelling and stays accepted indefinitely - it costs one lookup and it is the difference
 * between an upgrade that silently reverts every tuning key to its default and one that does not.
 *
 * <b>The legacy FILE NAME is not.</b> {@code conf/hystrix.properties} was read as a fallback for one
 * release, warning as it went, and 2.9.0 removed it: a node that still has only that file now runs on
 * built-in defaults and says so. The KEY PREFIX and the FILE NAME were always separate contracts on
 * separate schedules, which is why one outlived the other - renaming the file was always enough, and
 * was what the warning asked for.
 */
public class FcResilienceConfig {

	private static final String PROPERTIES_FILE = "resilience.properties";

	/**
	 * Read only to tell an operator their file is being ignored. The pre-2.7 name stopped being a
	 * fallback in 2.9.0; without this the symptom is a node silently running on built-in defaults -
	 * a 1-second origin timeout and 10 permits - which looks like nothing at all until load arrives.
	 */
	private static final String RETIRED_PROPERTIES_FILE = "hystrix.properties";

	private static final String COMMAND_PREFIX = "resilience.command.";
	private static final String THREADPOOL_PREFIX = "resilience.threadpool.";
	private static final String STREAM_MAX_CONNECTIONS_KEY = "resilience.config.stream.maxConcurrentConnections";
	private static final String LEGACY_COMMAND_PREFIX = "hystrix.command.";
	private static final String LEGACY_THREADPOOL_PREFIX = "hystrix.threadpool.";
	private static final String LEGACY_STREAM_MAX_CONNECTIONS_KEY = "hystrix.config.stream.maxConcurrentConnections";
	private static final String DEFAULT_SCOPE = "default";

	/**
	 * Command key -> the key it inherits from when the file says nothing about it. Followed as a
	 * CHAIN, not a single hop - see {@link #commandRaw}.
	 *
	 * Two kinds of entry, and they compose:
	 *
	 * <ul>
	 * <li><b>A split.</b> The include key ({@code Include-Request} then, {@code Cache-Include} now)
	 *     was split out of the client one in 2.9.0, so the dashboard's headline figure counts client
	 *     traffic rather than the node's own includes coming back through the front door. Inheriting
	 *     makes the split a metrics change by default: a node whose file predates it runs includes on
	 *     exactly the tuning they already had.</li>
	 * <li><b>A rename.</b> 2.9.0 renamed four keys and 2.15.0 two of them again
	 *     ({@link FcCommandKeys#LEGACY_COMMAND_KEYS}, one rename per entry). Each key falls back on the
	 *     name it replaced, so an un-edited resilience.properties keeps configuring the command it has
	 *     always configured.</li>
	 * </ul>
	 *
	 * The chain matters because they stack. {@code Cache-Include} resolves
	 * {@code Cache-Include -> Include-Request -> Cache-Input -> Input-Request -> Input-Requests}: the
	 * split hangs off {@code Include-Request}, the name the key had when it was split, so an explicit
	 * {@code Include-Request} stanza still beats the client key's tuning, and the client key is then
	 * reached under every name it has had. A 2.9.0-2.14.x file says {@code Input-Request}, a pre-2.9.0
	 * one {@code Input-Requests}; a single hop would stop at {@code Include-Request}, find nothing, and
	 * drop the command onto the built-in defaults - the exact failure this map exists to prevent.
	 *
	 * Setting {@code resilience.command.<new-key>.*} explicitly overrides all of it, per property.
	 */
	private static final Map<String, String> COMMAND_KEY_INHERITANCE;
	static {
		Map<String, String> m = new HashMap<String, String>();
		// the split: an include's tuning comes from client traffic's unless stated otherwise. Keyed by the
		// include key's 2.9.0 name (Include-Request), so Cache-Include reaches it through its own rename
		// first, and pointing at the CURRENT client key, so the chain then walks that key's renames.
		// Shadows the Include-Request -> Include-Requests rename, as the split always has.
		m.put(FcCommandKeys.LEGACY_COMMAND_KEYS.get(FcCommandKeys.CACHE_INCLUDE), FC_Total.COMMAND_KEY_CACHE_INPUT);
		// the same for the cache warmer's requests: they ran as the client key before the key existed,
		// so that is the tuning an un-edited file gives them
		m.put(FC_Total.COMMAND_KEY_WARM_REQUEST, FC_Total.COMMAND_KEY_CACHE_INPUT);
		// the renames: each key falls back on the name it replaced, which may fall back on its own
		for (Map.Entry<String, String> renamed : FcCommandKeys.LEGACY_COMMAND_KEYS.entrySet())
			if (!m.containsKey(renamed.getKey()))
				m.put(renamed.getKey(), renamed.getValue());
		COMMAND_KEY_INHERITANCE = Collections.unmodifiableMap(m);
	}

	// Hystrix built-in defaults, for keys the file does not set.
	static final int DEFAULT_TIMEOUT_MS = 1000;
	static final boolean DEFAULT_INTERRUPT_ON_TIMEOUT = true;
	static final int DEFAULT_SEMAPHORE_MAX_CONCURRENT = 10;
	static final int DEFAULT_FALLBACK_SEMAPHORE_MAX_CONCURRENT = 10;
	static final int DEFAULT_ERROR_THRESHOLD_PERCENTAGE = 50;
	static final int DEFAULT_REQUEST_VOLUME_THRESHOLD = 20;
	static final int DEFAULT_SLEEP_WINDOW_MS = 5000;
	public static final int DEFAULT_ROLLING_STATS_MS = 10000;
	static final int DEFAULT_CORE_SIZE = 10;
	static final int DEFAULT_MAX_QUEUE_SIZE = -1;
	static final int DEFAULT_KEEP_ALIVE_MINUTES = 1;
	static final int DEFAULT_STREAM_MAX_CONCURRENT_CONNECTIONS = 5;

	private static final Logger logger = LoggerFactory.getLogger(FcResilienceConfig.class);

	private static volatile FcResilienceConfig instance;

	private final Properties props;
	private final ConcurrentMap<String, FcCommandConfig> commandConfigs = new ConcurrentHashMap<String, FcCommandConfig>();
	private final AtomicBoolean fallbackSemaphoreWarned = new AtomicBoolean(false);

	/** Which file the settings actually came from, so warnings name the file the operator has to edit. */
	private final String loadedFrom;

	FcResilienceConfig(Properties props) {
		this(props, PROPERTIES_FILE);
	}

	FcResilienceConfig(Properties props, String loadedFrom) {
		this.props = (null == props) ? new Properties() : props;
		this.loadedFrom = loadedFrom;
	}

	/** Which file these settings came from, so a caller can name the file the operator has to edit. */
	public String loadedFrom()
	{
		return loadedFrom;
	}

	public static FcResilienceConfig getInstance()
	{
		FcResilienceConfig local = instance;
		if (null == local)
		{
			synchronized (FcResilienceConfig.class) {
				local = instance;
				if (null == local)
				{
					local = load();
					instance = local;
				}
			}
		}
		return local;
	}

	/** Test seam - drops the cached instance so the next getInstance() re-reads. */
	static void reset()
	{
		instance = null;
	}

	/**
	 * Re-reads conf/resilience.properties and installs the result.
	 *
	 * Only half of applying that file, and the smaller half - the Resilience4j objects built from it
	 * are cached per command key and the thread pools are cached per pool key, so both have to be told
	 * as well. {@link FcResilienceReload} is the whole operation; call that, not this.
	 *
	 * @return the newly loaded config
	 */
	static FcResilienceConfig reload()
	{
		synchronized (FcResilienceConfig.class) {
			FcResilienceConfig loaded = load();
			instance = loaded;
			return loaded;
		}
	}

	/** Test seam - runs the machinery against an explicit properties set instead of the config file. */
	static void install(Properties properties)
	{
		instance = new FcResilienceConfig(properties);
	}

	/**
	 * Reads conf/resilience.properties. The pre-2.7 conf/hystrix.properties is NOT read.
	 *
	 * It was read as a fallback for one release, warning each time, and 2.9.0 removed it as that
	 * warning promised. What is kept is the ERROR: a leftover hystrix.properties is still looked for,
	 * purely so an operator who never renamed it is told why their tuning stopped applying. Losing
	 * every circuit-breaker, timeout and bulkhead setting at once is not a failure anyone should have
	 * to infer from behaviour under load.
	 *
	 * Missing config is defaults, not an exception: this singleton is first touched on the first
	 * request, so throwing would turn an un-renamed file into a node answering 500s.
	 */
	private static FcResilienceConfig load()
	{
		Properties loaded = read(PROPERTIES_FILE);
		if (null != loaded)
		{
			if (null != read(RETIRED_PROPERTIES_FILE))
				logger.warn("conf/" + RETIRED_PROPERTIES_FILE + " is present and is NOT read - the legacy file"
						+ " name was removed in 2.9.0. conf/" + PROPERTIES_FILE + " is the file in use;"
						+ " delete the other one so it cannot be mistaken for live config.");

			return new FcResilienceConfig(loaded, PROPERTIES_FILE);
		}

		if (null != read(RETIRED_PROPERTIES_FILE))
			logger.error("conf/" + PROPERTIES_FILE + " not found, but conf/" + RETIRED_PROPERTIES_FILE
					+ " is - and the legacy file name is NO LONGER READ as of 2.9.0. Every circuit-breaker,"
					+ " timeout, bulkhead and thread-pool setting is now at its built-in default"
					+ " (timeout=1000ms, maxConcurrentRequests=10). RENAME the file to conf/" + PROPERTIES_FILE
					+ " - the hystrix.command.* / hystrix.threadpool.* KEY prefixes inside it are still"
					+ " supported, so renaming the file is all that is needed.");
		else
			logger.warn("conf/" + PROPERTIES_FILE + " could not be read - every circuit-breaker, timeout,"
					+ " bulkhead and thread-pool setting falls back to its built-in default.");

		return new FcResilienceConfig(new Properties(), PROPERTIES_FILE);
	}

	/**
	 * @return the parsed file, or null when it does not exist or cannot be read.
	 *
	 * Absence has to be a null and not an exception, which is why the catch is Exception and not
	 * IOException: {@code FCConfig.getConfigInputStream} signals "nowhere on disk or classpath" by
	 * THROWING a RuntimeException, so a narrower catch would let a missing conf/resilience.properties
	 * escape before the legacy file name is ever tried - i.e. it would break precisely the upgrade this
	 * fallback exists for.
	 */
	private static Properties read(String fileName)
	{
		InputStream is = null;
		try {
			is = FCConfig.getConfigInputStream(fileName);
			if (null == is)
				return null;

			Properties loaded = new Properties();
			loaded.load(is);
			return loaded;
		} catch (Exception e) {
			logger.debug("Can't read " + fileName, e);
			return null;
		} finally {
			if (null != is)
				try { is.close(); } catch (IOException ignored) { }
		}
	}

	public FcCommandConfig forCommand(final String commandKey, final String threadPoolKey)
	{
		FcCommandConfig cfg = commandConfigs.get(commandKey);
		if (null != cfg)
			return cfg;

		cfg = buildCommandConfig(commandKey, threadPoolKey);
		FcCommandConfig raced = commandConfigs.putIfAbsent(commandKey, cfg);
		return (null != raced) ? raced : cfg;
	}

	private FcCommandConfig buildCommandConfig(String commandKey, String threadPoolKey)
	{
		String strategy = command(commandKey, "execution.isolation.strategy", "THREAD");
		Isolation isolation = "SEMAPHORE".equalsIgnoreCase(strategy.trim()) ? Isolation.SEMAPHORE : Isolation.THREAD;

		int fallbackSemaphore = commandInt(commandKey, "fallback.isolation.semaphore.maxConcurrentRequests",
				DEFAULT_FALLBACK_SEMAPHORE_MAX_CONCURRENT);
		warnIfFallbackSemaphoreConfigured(commandKey);

		return new FcCommandConfig(
				commandKey,
				isolation,
				commandInt(commandKey, "execution.isolation.thread.timeoutInMilliseconds", DEFAULT_TIMEOUT_MS),
				commandBoolean(commandKey, "execution.isolation.thread.interruptOnTimeout", DEFAULT_INTERRUPT_ON_TIMEOUT),
				commandInt(commandKey, "execution.isolation.semaphore.maxConcurrentRequests", DEFAULT_SEMAPHORE_MAX_CONCURRENT),
				fallbackSemaphore,
				commandInt(commandKey, "circuitBreaker.errorThresholdPercentage", DEFAULT_ERROR_THRESHOLD_PERCENTAGE),
				commandInt(commandKey, "circuitBreaker.requestVolumeThreshold", DEFAULT_REQUEST_VOLUME_THRESHOLD),
				commandInt(commandKey, "circuitBreaker.sleepWindowInMilliseconds", DEFAULT_SLEEP_WINDOW_MS),
				commandInt(commandKey, "metrics.rollingStats.timeInMilliseconds", DEFAULT_ROLLING_STATS_MS),
				threadPoolKey);
	}

	/**
	 * The fallback semaphore is parsed and reported but never enforced. Say so
	 * once at startup: an operator who tunes the key would otherwise have no way to find out that
	 * nothing changed.
	 */
	private void warnIfFallbackSemaphoreConfigured(String commandKey)
	{
		boolean configured = null != commandRaw(commandKey, "fallback.isolation.semaphore.maxConcurrentRequests");

		if (configured && fallbackSemaphoreWarned.compareAndSet(false, true))
			logger.warn("fallback.isolation.semaphore.maxConcurrentRequests is set in " + loadedFrom
					+ " but is NOT enforced - it is parsed and reported on the dashboard only. Concurrent fallbacks are"
					+ " already bounded by execution.isolation.semaphore.maxConcurrentRequests, because a call only"
					+ " reaches its fallback while holding that permit. Tuning this key has no effect.");
	}

	// ---- thread pools -------------------------------------------------------

	public int poolCoreSize(String poolKey)
	{
		return threadPoolInt(poolKey, "coreSize", DEFAULT_CORE_SIZE);
	}

	public int poolMaximumSize(String poolKey)
	{
		return threadPoolInt(poolKey, "maximumSize", poolCoreSize(poolKey));
	}

	/** Hystrix default is -1, meaning "no queue" - a SynchronousQueue, not an unbounded one. */
	public int poolMaxQueueSize(String poolKey)
	{
		return threadPoolInt(poolKey, "maxQueueSize", DEFAULT_MAX_QUEUE_SIZE);
	}

	public int poolKeepAliveMinutes(String poolKey)
	{
		return threadPoolInt(poolKey, "keepAliveTimeMinutes", DEFAULT_KEEP_ALIVE_MINUTES);
	}

	public int streamMaxConcurrentConnections()
	{
		String value = props.getProperty(STREAM_MAX_CONNECTIONS_KEY);
		if (null == value)
			value = props.getProperty(LEGACY_STREAM_MAX_CONNECTIONS_KEY);

		return asInt(STREAM_MAX_CONNECTIONS_KEY, value, DEFAULT_STREAM_MAX_CONCURRENT_CONNECTIONS);
	}

	/** Every command key the file mentions - used by tests and by the config dump. */
	public List<String> configuredCommandKeys()
	{
		List<String> keys = new ArrayList<String>();
		for (Object raw : props.keySet())
		{
			String key = raw.toString();
			String rest;
			if (key.startsWith(COMMAND_PREFIX))
				rest = key.substring(COMMAND_PREFIX.length());
			else if (key.startsWith(LEGACY_COMMAND_PREFIX))
				rest = key.substring(LEGACY_COMMAND_PREFIX.length());
			else
				continue;

			int dot = rest.indexOf('.');
			if (dot < 1)
				continue;

			String commandKey = rest.substring(0, dot);
			if (!DEFAULT_SCOPE.equals(commandKey) && !keys.contains(commandKey))
				keys.add(commandKey);
		}
		return keys;
	}

	// ---- lookup helpers -----------------------------------------------------

	private String command(String commandKey, String property, String defaultValue)
	{
		String value = commandRaw(commandKey, property);
		return (null == value) ? defaultValue : value;
	}

	/**
	 * Specific scope beats default scope; within one scope the new prefix beats the legacy one. Getting
	 * that order the other way round would mean a file carrying both spellings resolved
	 * {@code hystrix.command.default.*} over {@code resilience.command.<key>.*}, i.e. a legacy default
	 * silently overriding a new per-command override.
	 */
	private String commandRaw(String commandKey, String property)
	{
		String value = props.getProperty(COMMAND_PREFIX + commandKey + "." + property);
		if (null == value)
			value = props.getProperty(LEGACY_COMMAND_PREFIX + commandKey + "." + property);

		// A command key added or renamed after an operator wrote their resilience.properties inherits
		// from the key it was split out of, or from the name it replaced, before falling back to
		// default scope. Without this step a new key lands on the built-in defaults - THREAD,
		// maxConcurrentRequests=10, timeout=1000 - because the shipped file sets `default` only for
		// circuit-breaker properties. That failure is silent: the command works, then starts shedding
		// into fallback fragments above 10 concurrent calls, or gives up on an origin call after one
		// second, on a node whose config file the operator never touched and has no reason to suspect.
		//
		// Walked as a chain, because a split and the renames stack: Cache-Include -> Include-Request ->
		// Cache-Input -> Input-Request -> Input-Requests. Bounded by a visited set rather than by trusting
		// the map to be acyclic - a cycle here would hang startup, which is a worse failure than the one
		// being prevented.
		Set<String> visited = null;
		String inheritFrom = COMMAND_KEY_INHERITANCE.get(commandKey);
		while (null == value && null != inheritFrom)
		{
			if (null == visited)
			{
				visited = new HashSet<String>();
				visited.add(commandKey);
			}
			if (!visited.add(inheritFrom))
				break;

			value = props.getProperty(COMMAND_PREFIX + inheritFrom + "." + property);
			if (null == value)
				value = props.getProperty(LEGACY_COMMAND_PREFIX + inheritFrom + "." + property);

			inheritFrom = COMMAND_KEY_INHERITANCE.get(inheritFrom);
		}

		if (null == value)
			value = props.getProperty(COMMAND_PREFIX + DEFAULT_SCOPE + "." + property);
		if (null == value)
			value = props.getProperty(LEGACY_COMMAND_PREFIX + DEFAULT_SCOPE + "." + property);
		return value;
	}

	private int commandInt(String commandKey, String property, int defaultValue)
	{
		return asInt(COMMAND_PREFIX + commandKey + "." + property, command(commandKey, property, null), defaultValue);
	}

	private boolean commandBoolean(String commandKey, String property, boolean defaultValue)
	{
		String value = command(commandKey, property, null);
		return (null == value) ? defaultValue : Boolean.parseBoolean(value.trim());
	}

	private int threadPoolInt(String poolKey, String property, int defaultValue)
	{
		String value = props.getProperty(THREADPOOL_PREFIX + poolKey + "." + property);
		if (null == value)
			value = props.getProperty(LEGACY_THREADPOOL_PREFIX + poolKey + "." + property);

		// The pool keys were renamed in 2.9.0 too, and fall back on their old names for the reason the
		// command keys do - except that here the consequence is worse. A command key that resolves to
		// nothing lands on a different number; a POOL key that resolves to nothing lands on
		// threadpool.default.coreSize, or on the built-in 10 for a file that never set one, which caps
		// every origin call on the node at ten threads. See FcCommandKeys.LEGACY_THREAD_POOL_KEYS.
		String inheritFrom = FcCommandKeys.LEGACY_THREAD_POOL_KEYS.get(poolKey);
		if (null == value && null != inheritFrom)
		{
			value = props.getProperty(THREADPOOL_PREFIX + inheritFrom + "." + property);
			if (null == value)
				value = props.getProperty(LEGACY_THREADPOOL_PREFIX + inheritFrom + "." + property);
		}

		if (null == value)
			value = props.getProperty(THREADPOOL_PREFIX + DEFAULT_SCOPE + "." + property);
		if (null == value)
			value = props.getProperty(LEGACY_THREADPOOL_PREFIX + DEFAULT_SCOPE + "." + property);
		return asInt(THREADPOOL_PREFIX + poolKey + "." + property, value, defaultValue);
	}

	/**
	 * A malformed number falls back to the default and logs, rather than failing startup. The file is
	 * operator-edited and a typo in one tuning key should not take the node down - but it must not
	 * pass silently either, since the symptom would be "my timeout is ignored".
	 */
	private static int asInt(String key, String value, int defaultValue)
	{
		if (null == value)
			return defaultValue;

		try {
			return Integer.parseInt(value.trim());
		} catch (NumberFormatException e) {
			logger.warn("Ignoring malformed value '" + value + "' for " + key + " - using " + defaultValue);
			return defaultValue;
		}
	}
}
