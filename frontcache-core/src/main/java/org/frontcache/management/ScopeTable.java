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
package org.frontcache.management;

import static org.frontcache.management.ManagementScope.CACHE;
import static org.frontcache.management.ManagementScope.CONFIG;
import static org.frontcache.management.ManagementScope.INVALIDATE;
import static org.frontcache.management.ManagementScope.METRICS;
import static org.frontcache.management.ManagementScope.PLUGINS;
import static org.frontcache.management.ManagementScope.READ;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.frontcache.io.FrontcacheAction;

/**
 * Which scope a management action needs - the one table (2.17.0, {@code docs/management-keys}).
 *
 * <h2>Default-deny</h2>
 *
 * Every core action name is a {@link FrontcacheAction} constant, read here by reflection, so a constant added
 * without a row of this table is {@link Requirement#MASTER_ONLY}: only {@code front-cache.api-key} reaches it, never
 * a named key - whatever scopes it holds, {@code all} included. {@code ScopeTableTest} fails the build on such a
 * constant, and on a servlet {@code case} label that is no constant, until someone decides the action's scope. Never
 * give an action {@code read} to make that test pass.
 *
 * <h2>Plugin actions</h2>
 *
 * A plugin does not declare its reads and writes - it asks {@code ManagementRequest.isAuthorizedToWrite()}. So a
 * plugin's action is reached with {@code read} or {@code plugins}, and the write answer is {@code plugins}.
 *
 * <h2>Anything else</h2>
 *
 * An action no core constant and no plugin names is a ping, answered to any valid key - the "unknown action"
 * contract a console reads as "this node does not have it".
 */
public final class ScopeTable {

	/** What an action needs. */
	public record Requirement(String action, Set<ManagementScope> anyOf, boolean anyKey, boolean changesState) {

		/** Reached by {@code front-cache.api-key} only - an action the table has no row for. */
		public static Requirement masterOnly(String action) {
			return new Requirement(action, Set.of(), false, true);
		}

		/** Admits any valid key. */
		public static Requirement anyKey(String action) {
			return new Requirement(action, Set.of(), true, false);
		}

		public boolean isMasterOnly() {
			return !anyKey && anyOf.isEmpty();
		}

		/** Whether a caller holding this grant may make the call. */
		public boolean admits(KeyGrant grant) {
			if (null == grant)
				return false;
			if (grant.master())
				return true;
			if (anyKey)
				return true;
			if (anyOf.isEmpty())
				return false;
			for (ManagementScope scope : anyOf)
				if (grant.has(scope))
					return true;
			return false;
		}

		/** The scope a refusal names: the narrowest that admits, or {@code master} for an action with no row. */
		public String requiredScope() {
			if (anyKey)
				return "any";
			if (anyOf.isEmpty())
				return KeyGrant.MASTER;
			return anyOf.iterator().next().id();
		}
	}

	/** {@code /fc-metrics}: {@code metrics} or {@code read}. */
	public static final Requirement METRICS_ENDPOINT = new Requirement("fc-metrics", ordered(METRICS, READ), false, false);

	/** The dashboard stream: {@code read}. */
	public static final Requirement STREAM_ENDPOINT = new Requirement("dashboard-stream", ordered(READ), false, false);

	/** The pseudo-action the servlet's literal {@code reload} case is (the engine's whole reload). */
	static final String RELOAD = FrontcacheAction.RELOAD;

	private static final Map<String, Requirement> TABLE = new LinkedHashMap<>();

	private static final Set<String> CORE_ACTIONS;

	static {
		anyKey(FrontcacheAction.PING);
		anyKey(FrontcacheAction.HELP);
		anyKey(FrontcacheAction.GET_KEY_INFO);

		read(FrontcacheAction.GET_CACHE_STATE);
		read(FrontcacheAction.GET_NODE_STATS);
		read(FrontcacheAction.GET_CACHED_KEYS);
		read(FrontcacheAction.GET_FROM_CACHE);
		read(FrontcacheAction.GET_FALLBACK_CONFIGS);
		read(FrontcacheAction.GET_FALLBACKS_CONFIG);
		read(FrontcacheAction.GET_BOTS);
		read(FrontcacheAction.GET_BOTS_CONFIG);
		read(FrontcacheAction.GET_DYNAMIC_URLS);
		read(FrontcacheAction.GET_DYNAMIC_URLS_CONFIG);
		read(FrontcacheAction.GET_RESILIENCE_CONFIGS);
		read(FrontcacheAction.GET_HYSTRIX_CONFIGS);
		read(FrontcacheAction.GET_GUARD_RULES);
		read(FrontcacheAction.GET_GUARD_CONFIG);
		read(FrontcacheAction.GUARD_LOOKUP);
		read(FrontcacheAction.GET_PLUGIN_CONFIG);
		read(FrontcacheAction.GET_MANAGEMENT_KEYS);

		// invalidate is decided by its filter in required(): invalidate or cache, cache alone for "*"
		put(FrontcacheAction.INVALIDATE, true, INVALIDATE, CACHE);

		// cache: what changes the cache's content wholesale or stores into it. patch is a no-op in every
		// CacheProcessor as of 2.17.0 - under cache because it is the cache's maintenance call
		put(FrontcacheAction.PURGE, true, CACHE);
		put(FrontcacheAction.PUT_TO_CACHE, true, CACHE);
		put(FrontcacheAction.PATCH, true, CACHE);
		put(FrontcacheAction.DUMP_KEYS, true, CACHE);
		put(FrontcacheAction.BACKUP_INDEX, true, CACHE);

		put(FrontcacheAction.SET_CONFIG, true, CONFIG);
		put(RELOAD, true, CONFIG);
		put(FrontcacheAction.RELOAD_FALLBACKS, true, CONFIG);
		put(FrontcacheAction.RELOAD_BOTS, true, CONFIG);
		put(FrontcacheAction.RELOAD_GUARD_RULES, true, CONFIG);
		put(FrontcacheAction.RELOAD_RESILIENCE, true, CONFIG);
		put(FrontcacheAction.RELOAD_DYNAMIC_URLS, true, CONFIG);
		put(FrontcacheAction.RELOAD_PLUGIN_CONFIG, true, CONFIG);
		put(FrontcacheAction.RELOAD_MANAGEMENT_KEYS, true, CONFIG);

		CORE_ACTIONS = Collections.unmodifiableSet(coreActionNames());
	}

	private static final Requirement INVALIDATE_WHOLE_NODE = new Requirement(FrontcacheAction.INVALIDATE, ordered(CACHE),
			false, true);

	private ScopeTable() {
	}

	/**
	 * @param action         the action the caller named
	 * @param filter         the {@code filter} parameter - read only for {@code invalidate}
	 * @param pluginAnswers  whether a started plugin answers this action
	 * @return what the call needs
	 */
	public static Requirement required(String action, String filter, boolean pluginAnswers) {
		String name = (null == action) ? "" : action;
		if (CORE_ACTIONS.contains(name))
		{
			if (FrontcacheAction.INVALIDATE.equals(name) && isWholeNode(filter))
				return INVALIDATE_WHOLE_NODE;
			Requirement row = TABLE.get(name);
			return (null == row) ? Requirement.masterOnly(name) : row;
		}

		if (pluginAnswers)
			return new Requirement(name, ordered(READ, PLUGINS), false, false);

		return Requirement.anyKey(name);
	}

	/** {@code invalidate}'s "empty the node" filter - the servlet's own test, so the two cannot disagree. */
	public static boolean isWholeNode(String filter) {
		return "*".equals(filter);
	}

	/** Every core action name - the {@link FrontcacheAction} constants. */
	public static Set<String> coreActions() {
		return CORE_ACTIONS;
	}

	/** The rows, for the test that holds every core action to one. */
	static Map<String, Requirement> rows() {
		return Collections.unmodifiableMap(TABLE);
	}

	private static void anyKey(String action) {
		TABLE.put(action, Requirement.anyKey(action));
	}

	private static void read(String action) {
		TABLE.put(action, new Requirement(action, ordered(READ), false, false));
	}

	private static void put(String action, boolean changesState, ManagementScope... scopes) {
		TABLE.put(action, new Requirement(action, ordered(scopes), false, changesState));
	}

	/** In the order given - the first is the one a refusal names. */
	private static Set<ManagementScope> ordered(ManagementScope... scopes) {
		java.util.LinkedHashSet<ManagementScope> set = new java.util.LinkedHashSet<>();
		for (ManagementScope scope : scopes)
			set.add(scope);
		return Collections.unmodifiableSet(set);
	}

	private static Set<String> coreActionNames() {
		Set<String> names = new TreeSet<>();
		for (Field field : FrontcacheAction.class.getFields())
		{
			int modifiers = field.getModifiers();
			if (!Modifier.isStatic(modifiers) || !Modifier.isFinal(modifiers) || String.class != field.getType())
				continue;
			try {
				names.add((String) field.get(null));
			} catch (IllegalAccessException e) {
				throw new IllegalStateException("FrontcacheAction." + field.getName() + " cannot be read", e);
			}
		}
		return names;
	}
}
