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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import org.frontcache.FCConfig;
import org.frontcache.io.PluginStats;
import org.frontcache.plugin.FrontcachePlugin;
import org.frontcache.plugin.PluginContext;
import org.frontcache.plugin.PluginManifest;
import org.frontcache.plugin.event.FcEvent;
import org.frontcache.plugin.event.PluginStateChanged;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * {@code PluginContext.reportHealth}: a plugin saying it is not doing its job is {@code degraded} exactly as one whose
 * list cannot be written is - the state and reason in the stats, one {@code plugin.state} event each way - and the two
 * causes hold the state together. {@link ListsAndSchedulerTest} has the list's half.
 */
public class PluginHealthTest {

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private String previousHome;
	private File conf;

	/** Keeps its context; reports what the test tells it to from {@code start} and from {@code stop}. */
	public static class Feeder implements FrontcachePlugin {
		static volatile PluginContext context;
		static volatile String atStart;
		static volatile String atStop;
		static volatile String listAtStart;
		static volatile boolean failStart;

		@Override
		public void start(PluginContext c) {
			context = c;
			if (null != atStart)
				c.reportHealth(atStart);
			if (null != listAtStart)
			{
				try {
					c.writeList(listAtStart, List.of("198.51.100.9"));
				} catch (IOException e) {
					// an operator's file: the node has it as this plugin's failing list
				}
			}
			if (failStart)
				throw new IllegalStateException("no start");
		}

		@Override
		public void stop(boolean shutdown) {
			if (null != atStop)
				context.reportHealth(atStop);
		}
	}

	/** Observes only: health is not a kind's. */
	public static class Watcher implements FrontcachePlugin {
		static volatile PluginContext context;

		@Override
		public void start(PluginContext c) {
			context = c;
		}
	}

	@Before
	public void setUp() throws IOException {
		FCConfig.getProperty("front-cache.id");
		File home = folder.newFolder("home");
		conf = new File(home, "conf");
		conf.mkdirs();
		previousHome = System.getProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY);
		System.setProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY, home.getAbsolutePath());
		org.frontcache.guard.LiveListsAccess.clear();
		Feeder.atStart = null;
		Feeder.atStop = null;
		Feeder.listAtStart = null;
		Feeder.failStart = false;
	}

	@After
	public void tearDown() {
		Feeder.atStop = null;
		FrontcachePlugins.install(List.of());
		PluginHealth.clock(null);
		org.frontcache.guard.LiveListsAccess.clear();
		if (null == previousHome)
			System.clearProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY);
		else
			System.setProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY, previousHome);
	}

	/** Loaded, not started - {@code install} stops the plugins, and with them every listener. */
	private void install(String... idClassKinds) throws IOException {
		URL[] urls = new URL[idClassKinds.length / 3];
		for (int i = 0; i < idClassKinds.length; i += 3) {
			File root = folder.newFolder("plugin-" + idClassKinds[i]);
			File file = new File(root, PluginManifest.RESOURCE);
			file.getParentFile().mkdirs();
			Files.writeString(file.toPath(), "id = " + idClassKinds[i] + "\nclass = " + idClassKinds[i + 1]
					+ "\nversion = 1.0.0\nplugin-api = 1\nkinds = " + idClassKinds[i + 2] + "\n", StandardCharsets.UTF_8);
			urls[i / 3] = root.toURI().toURL();
		}
		FrontcachePlugins.install(FrontcachePlugins.load(new URLClassLoader(urls, getClass().getClassLoader())));
	}

	private void installAndStart(String... idClassKinds) throws IOException {
		install(idClassKinds);
		FrontcachePlugins.start(null, List::of);
	}

	private static List<PluginStateChanged> stateEvents() {
		List<PluginStateChanged> events = Collections.synchronizedList(new ArrayList<>());
		FcEventBus.subscribe("test", FcEventBusTest.listener(Set.of(PluginStateChanged.class), batch -> {
			for (FcEvent e : batch)
				events.add((PluginStateChanged) e);
		}), 100, new PluginCounters());
		return events;
	}

	private static PluginStats feeder() {
		return FrontcachePlugins.stats("feeder");
	}

	// ---- a report -------------------------------------------------------------------------------------------------

	@Test
	public void aReportDegradesThePluginAtOnceAndNullEndsIt() throws Exception {
		installAndStart("feeder", Feeder.class.getName(), "manage");
		List<PluginStateChanged> events = stateEvents();

		Feeder.context.reportHealth("feed tor-exits expired - its blocks are off lists/tor-exits.txt");
		assertEquals("degraded", feeder().getState());
		assertEquals("feed tor-exits expired - its blocks are off lists/tor-exits.txt", feeder().getReason());
		FcEventBusTest.waitFor(() -> 1 == events.size());
		assertEquals("degraded", events.get(0).state());
		assertEquals("feeder", events.get(0).plugin());
		assertEquals("feed tor-exits expired - its blocks are off lists/tor-exits.txt", events.get(0).reason());

		// said again, and said differently: the reason shown follows, the state did not change
		Feeder.context.reportHealth("feed tor-exits expired - its blocks are off lists/tor-exits.txt");
		Feeder.context.reportHealth("feeds tor-exits, aws expired");
		assertEquals("feeds tor-exits, aws expired", feeder().getReason());

		Feeder.context.reportHealth(null);
		Feeder.context.reportHealth(null);
		assertEquals("started", feeder().getState());
		assertNull(feeder().getReason());
		FcEventBusTest.waitFor(() -> 2 == events.size());
		Thread.sleep(100);
		assertEquals("one event each way, not one per report", 2, events.size());
		assertEquals("started", events.get(1).state());
	}

	@Test
	public void aPluginThatWritesNoListMayReportToo() throws Exception {
		installAndStart("watcher", Watcher.class.getName(), "observe");
		Watcher.context.reportHealth("the webhook has refused every notification for an hour");
		assertEquals("degraded", FrontcachePlugins.stats("watcher").getState());
		Watcher.context.reportHealth(null);
		assertEquals("started", FrontcachePlugins.stats("watcher").getState());
	}

	@Test
	public void takingBackAReportNeverMadeChangesNothing() throws Exception {
		installAndStart("feeder", Feeder.class.getName(), "manage");
		List<PluginStateChanged> events = stateEvents();
		Feeder.context.reportHealth(null);
		Thread.sleep(100);
		assertEquals("started", feeder().getState());
		assertTrue(events.toString(), events.isEmpty());
	}

	// ---- with a list that cannot be written -------------------------------------------------------------------------

	@Test
	public void aFailingListAndAReportHoldTheStateTogether() throws Exception {
		installAndStart("feeder", Feeder.class.getName(), "manage");
		List<PluginStateChanged> events = stateEvents();
		new File(conf, "lists").mkdirs();
		File operators = new File(conf, "lists/datacenter.txt");
		Files.writeString(operators.toPath(), "10.0.0.0/8\n");

		Feeder.context.reportHealth("feed aws expired");
		try {
			Feeder.context.writeList("datacenter", List.of("198.51.100.9"));
			fail("an operator's list");
		} catch (IOException expected) {
		}
		String both = feeder().getReason();
		assertTrue(both, both.startsWith("conf/lists/datacenter.txt cannot be written since "));
		assertTrue(both, both.endsWith("; feed aws expired"));

		// the feed is back - the list still is not written
		Feeder.context.reportHealth(null);
		assertEquals("degraded", feeder().getState());
		assertFalse(feeder().getReason(), feeder().getReason().contains("feed aws"));

		// and the other way round: the list is written - the plugin still says a feed is gone
		Feeder.context.reportHealth("feed gcp expired");
		assertTrue(operators.delete());
		Feeder.context.writeList("datacenter", List.of("198.51.100.9"));
		assertEquals("degraded", feeder().getState());
		assertEquals("feed gcp expired", feeder().getReason());

		Feeder.context.reportHealth(null);
		assertEquals("started", feeder().getState());
		FcEventBusTest.waitFor(() -> 2 == events.size());
		Thread.sleep(100);
		assertEquals("one event each way, whatever happened in between: " + events, 2, events.size());
		assertEquals("degraded", events.get(0).state());
		assertEquals("started", events.get(1).state());
	}

	// ---- start and stop ---------------------------------------------------------------------------------------------

	/**
	 * The listeners are subscribed after a plugin's {@code start}, so what it reported there reached nobody - and the
	 * event that closes the start used to say {@code started}, which clears an alert that should fire.
	 */
	@Test
	public void aPluginDegradedInItsOwnStartIsAnnouncedAsDegraded() throws Exception {
		Feeder.atStart = "every feed expired while the node was down";
		install("feeder", Feeder.class.getName(), "manage");
		List<PluginStateChanged> events = stateEvents();
		FrontcachePlugins.start(null, List::of);

		assertEquals("degraded", feeder().getState());
		FcEventBusTest.waitFor(() -> 2 == events.size());
		Thread.sleep(100);
		assertEquals(events.toString(), 2, events.size()); // the report itself, then the start's own announcement
		for (PluginStateChanged event : events)
		{
			assertEquals("never 'started' while it is degraded", "degraded", event.state());
			assertEquals("every feed expired while the node was down", event.reason());
		}

		Feeder.context.reportHealth(null);
		FcEventBusTest.waitFor(() -> 3 == events.size());
		assertEquals("started", events.get(2).state());
	}

	@Test
	public void aListRefusedInItsOwnStartIsAnnouncedAsDegradedToo() throws Exception {
		new File(conf, "lists").mkdirs();
		Files.writeString(new File(conf, "lists/banned.txt").toPath(), "10.0.0.0/8\n");
		Feeder.listAtStart = "banned";
		install("feeder", Feeder.class.getName(), "manage");
		List<PluginStateChanged> events = stateEvents();
		FrontcachePlugins.start(null, List::of);

		assertEquals("degraded", feeder().getState());
		FcEventBusTest.waitFor(() -> 2 == events.size());
		Thread.sleep(100);
		for (PluginStateChanged event : events)
			assertEquals(events.toString(), "degraded", event.state());
	}

	@Test
	public void aStopForgetsAReportAndTheNextStartBeginsClean() throws Exception {
		installAndStart("feeder", Feeder.class.getName(), "manage");
		Feeder.context.reportHealth("feed aws expired");
		assertEquals(1, PluginHealth.reports());

		FrontcachePlugins.stop(false);
		assertEquals(0, PluginHealth.reports());
		FrontcachePlugins.start(null, List::of);
		assertEquals("a plugin that still has the trouble says so in its start", "started", feeder().getState());
	}

	@Test
	public void aReportFromStopOrAfterItIsIgnored() throws Exception {
		installAndStart("feeder", Feeder.class.getName(), "manage");
		PluginContext stale = Feeder.context;
		Feeder.atStop = "going down";

		FrontcachePlugins.stop(false);
		assertEquals("made from stop", 0, PluginHealth.reports());
		stale.reportHealth("a thread that outlived the stop");
		assertEquals("made after it", 0, PluginHealth.reports());

		Feeder.atStop = null;
		FrontcachePlugins.start(null, List::of);
		assertEquals("started", feeder().getState());
		assertNull(feeder().getReason());
	}

	@Test
	public void aPluginWhoseStartFailsIsFailedNotDegraded() throws Exception {
		Feeder.atStart = "half way there";
		Feeder.failStart = true;
		installAndStart("feeder", Feeder.class.getName(), "manage");
		assertEquals("failed", feeder().getState());
		assertTrue(feeder().getReason(), feeder().getReason().startsWith("start threw "));

		// its next start is its own: nothing the failed one said is carried into it
		Feeder.atStart = null;
		Feeder.failStart = false;
		FrontcachePlugins.stop(false);
		FrontcachePlugins.start(null, List::of);
		assertEquals("started", feeder().getState());
	}

	// ---- the reason -------------------------------------------------------------------------------------------------

	@Test
	public void theReasonIsOneBoundedLine() throws Exception {
		installAndStart("feeder", Feeder.class.getName(), "manage");

		Feeder.context.reportHealth("  feed aws expired\r\nPlugin 'pro' failed\tto start now\u0000 ");
		assertEquals("a reason is a plugin's text, possibly built from what it fetched: never a second log line",
				"feed aws expired  Plugin 'pro' failed to start now", feeder().getReason());

		Feeder.context.reportHealth("x".repeat(5_000));
		assertEquals("x".repeat(PluginHealth.MAX_REASON) + "...", feeder().getReason());

		// cut between the two halves of one character: neither half is kept
		Feeder.context.reportHealth("x".repeat(PluginHealth.MAX_REASON - 1) + "😀 and more");
		assertEquals("x".repeat(PluginHealth.MAX_REASON - 1) + "...", feeder().getReason());

		// a blank reason is still a report - only null takes one back
		for (String blank : new String[] { "", "   ", "\n\t" })
		{
			Feeder.context.reportHealth(blank);
			assertEquals("degraded", feeder().getState());
			assertEquals(PluginHealth.NO_REASON, feeder().getReason());
		}
	}

	// ---- a dropped-in plugin ----------------------------------------------------------------------------------------

	/**
	 * A dropped-in plugin is handed a wrapper. A {@code PluginContext} method the wrapper does not pass on answers
	 * with the interface's default - {@code reportHealth}'s does nothing, so a dropped-in plugin's reports would
	 * vanish without a sign.
	 */
	@Test
	public void theDroppedInContextPassesOnEveryMethodOfTheApi() throws Exception {
		List<String> missing = new ArrayList<>();
		for (Method method : PluginContext.class.getMethods())
		{
			if (Modifier.isStatic(method.getModifiers()))
				continue;
			try {
				DroppedInPluginContext.class.getDeclaredMethod(method.getName(), method.getParameterTypes());
			} catch (NoSuchMethodException e) {
				missing.add(method.getName());
			}
		}
		assertTrue("DroppedInPluginContext does not pass on " + missing, missing.isEmpty());
	}

	@Test
	public void aReportThroughTheDroppedInContextReachesTheNode() throws Exception {
		installAndStart("feeder", Feeder.class.getName(), "manage");
		PluginContext droppedIn = new DroppedInPluginContext(Feeder.context);
		droppedIn.reportHealth("feed aws expired");
		assertEquals("degraded", feeder().getState());
		assertEquals("feed aws expired", feeder().getReason());

		// and the way a plugin built for an older node finds the method: on the public interface, never the context's class
		Method reportHealth = PluginContext.class.getMethod("reportHealth", String.class);
		reportHealth.invoke(droppedIn, (Object) null);
		assertEquals("started", feeder().getState());
	}
}
