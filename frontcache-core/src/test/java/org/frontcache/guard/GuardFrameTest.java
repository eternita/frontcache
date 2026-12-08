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
package org.frontcache.guard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import org.frontcache.core.FCHeaders;
import org.frontcache.core.RequestContext;
import org.frontcache.resilience.stream.FcDashboardJson;
import org.junit.Before;
import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The {@code FrontcacheGuard} frame on the dashboard stream (2.15.0): its keys are frozen by
 * {@code guard-frame-keys.txt} (the command and thread-pool frames' {@code dashboard-json-keys.txt} is unchanged),
 * it is not a {@code HystrixCommand}, it is first, and its {@code requestCount} is the outcomes added up.
 */
public class GuardFrameTest {

	private static final String GOLDEN_FILE = "src/test/resources/guard-frame-keys.txt";

	private static final ObjectMapper MAPPER = new ObjectMapper();

	@Before
	public void freshCounters() {
		GuardTraffic.reset();
	}

	@Test
	public void theFrameCarriesExactlyTheFrozenKeysInOrder() throws Exception {
		record(GuardTraffic.Count.PASSED, 1);

		JsonNode frame = MAPPER.readTree(FcDashboardJson.guardFrame(GuardTraffic.existingInstance()));

		List<String> emitted = new ArrayList<String>();
		for (Iterator<String> names = frame.fieldNames(); names.hasNext(); )
			emitted.add(names.next());
		assertEquals("add a key to guard-frame-keys.txt with the emitter, never rename one", golden(), emitted);

		// the same percentile shape as a command frame's latency, so the card's table code is shared
		List<String> percentiles = new ArrayList<String>();
		for (Iterator<String> names = frame.get("latencyHeld").fieldNames(); names.hasNext(); )
			percentiles.add(names.next());
		assertEquals("[0, 25, 50, 75, 90, 95, 99, 99.5, 100]", percentiles.toString());
	}

	@Test
	public void itIsNotAHystrixFrameAndItsRequestCountIsArrivals() throws Exception {
		record(GuardTraffic.Count.PASSED, 6);
		record(GuardTraffic.Count.PLUGIN, 1);
		record(GuardTraffic.Count.REJECTED, 2);
		record(GuardTraffic.Count.CHALLENGED, 1);
		// held, and not an outcome: a held reject is in rejected above and here
		GuardTraffic.slowed(request());
		GuardTraffic.slowed(request());
		GuardTraffic.dryRun(request());
		GuardTraffic.held(request(), 2000);

		JsonNode frame = MAPPER.readTree(FcDashboardJson.guardFrame(GuardTraffic.existingInstance()));

		assertEquals(FcDashboardJson.GUARD_FRAME_TYPE, frame.get("type").asText());
		assertEquals("Guard", frame.get("name").asText());
		assertEquals("www.example-site.com", frame.get("group").asText());
		assertEquals("passed + plugin + rejected + challenged + redirected - never slowed", 10, frame.get("requestCount").asLong());
		assertEquals("rejected + challenged + redirected", 30, frame.get("refusedPercentage").asLong());
		assertEquals(6, frame.get("rollingCountPassed").asLong());
		assertEquals(1, frame.get("rollingCountPlugin").asLong());
		assertEquals(2, frame.get("rollingCountSlowed").asLong());
		assertEquals(2, frame.get("rollingCountRejected").asLong());
		assertEquals(1, frame.get("rollingCountChallenged").asLong());
		assertEquals(0, frame.get("rollingCountRedirected").asLong());
		assertEquals(1, frame.get("rollingCountDryRun").asLong());
		assertEquals(1, frame.get("latencyHeldCount").asLong());
		assertEquals(2000, frame.get("latencyHeld").get("50").asLong(), 2);
		assertEquals(GuardTraffic.existingInstance().getRollingStatsMs(),
				frame.get("propertyValue_metricsRollingStatisticalWindowInMilliseconds").asLong());
		assertEquals(1, frame.get("reportingHosts").asLong());
	}

	@Test
	public void nothingHeldReadsAsACountOfZero() throws Exception {
		record(GuardTraffic.Count.PASSED, 1);

		JsonNode frame = MAPPER.readTree(FcDashboardJson.guardFrame(GuardTraffic.existingInstance()));

		assertEquals(0, frame.get("latencyHeldCount").asLong());
		assertEquals(0, frame.get("latencyHeld_mean").asLong());
	}

	@Test
	public void theGuardFrameIsFirstAndOnlyOnceARequestReachedTheGuard() throws Exception {
		for (String frame : FcDashboardJson.frames())
			assertFalse("no guard frame before a request reached the guard - an older node's stream",
					frame.contains(FcDashboardJson.GUARD_FRAME_TYPE));

		record(GuardTraffic.Count.PASSED, 1);

		List<String> frames = FcDashboardJson.frames();
		assertEquals(FcDashboardJson.GUARD_FRAME_TYPE, MAPPER.readTree(frames.get(0)).get("type").asText());
		int guardFrames = 0;
		for (String frame : frames)
			if (FcDashboardJson.GUARD_FRAME_TYPE.equals(MAPPER.readTree(frame).get("type").asText()))
				guardFrames++;
		assertEquals(1, guardFrames);
	}

	private static void record(GuardTraffic.Count outcome, int times) {
		for (int i = 0; i < times; i++)
			GuardTraffic.record(request(), outcome);
	}

	private static RequestContext request() {
		RequestContext context = new RequestContext();
		context.setRequestType(FCHeaders.COMPONENT_TOPLEVEL);
		context.setDomain("www.example-site.com");
		return context;
	}

	private static List<String> golden() throws IOException {
		List<String> keys = new ArrayList<String>();
		for (String line : Files.readAllLines(Paths.get(GOLDEN_FILE), StandardCharsets.UTF_8))
		{
			String key = line.trim();
			if (0 < key.length() && !key.startsWith("#"))
				keys.add(key);
		}
		assertTrue(GOLDEN_FILE + " is empty", !keys.isEmpty());
		return keys;
	}
}
