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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.frontcache.io.FrontcacheAction;
import org.frontcache.management.ScopeTable.Requirement;
import org.junit.Test;

/**
 * The one table: every core action has a row, a row is what the proposal decided, and an action without one reaches
 * {@code master} only. Never give an action {@code read} - or a key a scope - to make this pass.
 */
public class ScopeTableTest {

	/** The decided table (docs: management keys, section 4.1) - a change to a row is a change to this map. */
	private static final Map<String, Set<ManagementScope>> DECIDED = Map.ofEntries(
			Map.entry("get-cache-state", EnumSet.of(ManagementScope.READ)),
			Map.entry("get-node-stats", EnumSet.of(ManagementScope.READ)),
			Map.entry("get-cached-keys", EnumSet.of(ManagementScope.READ)),
			Map.entry("get-from-cache", EnumSet.of(ManagementScope.READ)),
			Map.entry("get-fallback-configs", EnumSet.of(ManagementScope.READ)),
			Map.entry("get-fallbacks-config", EnumSet.of(ManagementScope.READ)),
			Map.entry("get-bots", EnumSet.of(ManagementScope.READ)),
			Map.entry("get-bots-config", EnumSet.of(ManagementScope.READ)),
			Map.entry("get-dynamic-urls", EnumSet.of(ManagementScope.READ)),
			Map.entry("get-dynamic-urls-config", EnumSet.of(ManagementScope.READ)),
			Map.entry("get-resilience-configs", EnumSet.of(ManagementScope.READ)),
			Map.entry("get-hystrix-configs", EnumSet.of(ManagementScope.READ)),
			Map.entry("get-guard-rules", EnumSet.of(ManagementScope.READ)),
			Map.entry("get-guard-config", EnumSet.of(ManagementScope.READ)),
			Map.entry("guard-lookup", EnumSet.of(ManagementScope.READ)),
			Map.entry("get-plugin-config", EnumSet.of(ManagementScope.READ)),
			Map.entry("get-management-keys", EnumSet.of(ManagementScope.READ)),
			Map.entry("invalidate", EnumSet.of(ManagementScope.INVALIDATE, ManagementScope.CACHE)),
			Map.entry("purge", EnumSet.of(ManagementScope.CACHE)),
			Map.entry("put-to-cache", EnumSet.of(ManagementScope.CACHE)),
			Map.entry("patch", EnumSet.of(ManagementScope.CACHE)),
			Map.entry("dump-keys", EnumSet.of(ManagementScope.CACHE)),
			Map.entry("backup-index", EnumSet.of(ManagementScope.CACHE)),
			Map.entry("set-config", EnumSet.of(ManagementScope.CONFIG)),
			Map.entry("reload", EnumSet.of(ManagementScope.CONFIG)),
			Map.entry("reload-fallbacks", EnumSet.of(ManagementScope.CONFIG)),
			Map.entry("reload-bots", EnumSet.of(ManagementScope.CONFIG)),
			Map.entry("reload-guard-rules", EnumSet.of(ManagementScope.CONFIG)),
			Map.entry("reload-resilience", EnumSet.of(ManagementScope.CONFIG)),
			Map.entry("reload-dynamic-urls", EnumSet.of(ManagementScope.CONFIG)),
			Map.entry("reload-plugin-config", EnumSet.of(ManagementScope.CONFIG)),
			Map.entry("reload-management-keys", EnumSet.of(ManagementScope.CONFIG)));

	private static final Set<String> ANY_KEY = Set.of("ping", "help", "get-key-info");

	private static final Set<ManagementScope> NAMED = EnumSet.complementOf(EnumSet.of(ManagementScope.ALL));

	private static KeyGrant key(Set<ManagementScope> scopes) {
		return new KeyGrant("k", scopes, false, false);
	}

	private static KeyGrant key(ManagementScope scope) {
		return key(EnumSet.of(scope));
	}

	/** Every constant has a row, and every row is a constant. */
	@Test
	public void everyCoreActionHasARow() {
		Set<String> missing = new TreeSet<>(ScopeTable.coreActions());
		missing.removeAll(ScopeTable.rows().keySet());
		assertEquals("decide these actions' scope in ScopeTable - until then only front-cache.api-key reaches them",
				Set.of(), missing);

		Set<String> stray = new TreeSet<>(ScopeTable.rows().keySet());
		stray.removeAll(ScopeTable.coreActions());
		assertEquals("a row for no FrontcacheAction constant", Set.of(), stray);
	}

	/** A case label the servlet answers that is no constant would be a ping-level action to any key. */
	@Test
	public void everyServletCaseIsACoreAction() throws Exception {
		File servlet = new File("src/main/java/org/frontcache/io/FrontCacheIOServlet.java");
		assertTrue("run from frontcache-core: " + servlet.getAbsolutePath(), servlet.isFile());
		String source = new String(Files.readAllBytes(servlet.toPath()), StandardCharsets.UTF_8);

		Set<String> labels = new LinkedHashSet<>();
		Matcher constant = Pattern.compile("case\\s+FrontcacheAction\\.([A-Z_]+)\\s*:").matcher(source);
		while (constant.find())
			labels.add((String) FrontcacheAction.class.getField(constant.group(1)).get(null));
		Matcher literal = Pattern.compile("case\\s+\"([^\"]*)\"\\s*:").matcher(source);
		while (literal.find())
			labels.add(literal.group(1));

		assertTrue("found the switch: " + labels, labels.size() > 30);
		for (String label : labels)
		{
			assertTrue("servlet case '" + label + "' is no FrontcacheAction constant", ScopeTable.coreActions().contains(label));
			assertTrue("servlet case '" + label + "' has no row", ScopeTable.rows().containsKey(label));
		}
	}

	/** Each scope against each action, both ways. */
	@Test
	public void eachRowAdmitsExactlyItsScopes() {
		assertEquals(DECIDED.keySet().size() + ANY_KEY.size(), ScopeTable.rows().size());
		for (Map.Entry<String, Set<ManagementScope>> row : DECIDED.entrySet())
		{
			Requirement requirement = ScopeTable.required(row.getKey(), "/product/1", false);
			for (ManagementScope scope : NAMED)
				assertEquals(row.getKey() + " with " + scope, row.getValue().contains(scope), requirement.admits(key(scope)));
			assertTrue(row.getKey() + " with all", requirement.admits(key(ManagementScope.ALL)));
			assertTrue(row.getKey() + " with master", requirement.admits(KeyGrant.master(false)));
		}
		for (String action : ANY_KEY)
			for (ManagementScope scope : ManagementScope.values())
				assertTrue(action + " with " + scope, ScopeTable.required(action, null, false).admits(key(scope)));
	}

	/** Emptying a node is one call that sends the whole site to the origin: not an invalidate key's. */
	@Test
	public void invalidatingEverythingNeedsCache() {
		Requirement whole = ScopeTable.required("invalidate", "*", false);
		assertFalse(whole.admits(key(ManagementScope.INVALIDATE)));
		assertTrue(whole.admits(key(ManagementScope.CACHE)));
		assertEquals("cache", whole.requiredScope());

		Requirement tag = ScopeTable.required("invalidate", "product-42", false);
		assertTrue(tag.admits(key(ManagementScope.INVALIDATE)));
		assertEquals("invalidate", tag.requiredScope());

		assertTrue("no filter is an invalidate call that fails, not a wholesale one",
				ScopeTable.required("invalidate", null, false).admits(key(ManagementScope.INVALIDATE)));
	}

	/** What a new action without a row gets: master only - every named scope refused, all included. */
	@Test
	public void anActionWithNoRowIsRefusedToEveryNamedKey() {
		Requirement none = Requirement.masterOnly("new-action");

		assertTrue(none.isMasterOnly());
		assertFalse(none.admits(key(EnumSet.allOf(ManagementScope.class))));
		assertTrue(none.admits(KeyGrant.master(false)));
		assertEquals("master", none.requiredScope());
	}

	@Test
	public void aPluginsActionIsReachedWithReadOrPlugins() {
		Requirement plugin = ScopeTable.required("defence-unban", null, true);

		assertTrue(plugin.admits(key(ManagementScope.READ)));
		assertTrue(plugin.admits(key(ManagementScope.PLUGINS)));
		assertFalse(plugin.admits(key(ManagementScope.INVALIDATE)));
		assertFalse(plugin.admits(key(ManagementScope.METRICS)));
		assertFalse(plugin.admits(key(ManagementScope.CONFIG)));
	}

	/** An action nothing answers is a ping - the "unknown action" contract - to any valid key. */
	@Test
	public void anActionNothingAnswersIsAPingToAnyKey() {
		assertTrue(ScopeTable.required("warmer-status", null, false).admits(key(ManagementScope.METRICS)));
		assertFalse("never to nobody", ScopeTable.required("warmer-status", null, false).admits(null));
	}

	@Test
	public void theEndpointsScopes() {
		assertTrue(ScopeTable.METRICS_ENDPOINT.admits(key(ManagementScope.METRICS)));
		assertTrue(ScopeTable.METRICS_ENDPOINT.admits(key(ManagementScope.READ)));
		assertFalse(ScopeTable.METRICS_ENDPOINT.admits(key(ManagementScope.INVALIDATE)));
		assertTrue(ScopeTable.STREAM_ENDPOINT.admits(key(ManagementScope.READ)));
		assertFalse("a metrics key is refused the stream", ScopeTable.STREAM_ENDPOINT.admits(key(ManagementScope.METRICS)));
	}
}
