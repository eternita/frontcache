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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.frontedge.mcp.FakeNode;
import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;

public class MetricsTest {

	private static final String SCRAPE = """
			# HELP frontcache_cache_reads_total reads
			# TYPE frontcache_cache_reads_total counter
			frontcache_cache_reads_total{result="hit",tier="L1"} 5.0
			frontcache_cache_reads_total{result="miss",tier="L1"} 2.0
			# TYPE frontcache_uptime_seconds gauge
			frontcache_uptime_seconds 12.0
			""";

	@Test
	public void onlyTheSeriesAskedFor() throws IOException {
		JsonNode row = read(FakeNode.withKey("read", Map.of()).scraped(200, SCRAPE), "frontcache_cache_reads_total");
		assertEquals(2, row.at("/answer/series").size());
		assertEquals("frontcache_cache_reads_total{result=\"hit\",tier=\"L1\"} 5.0", row.at("/answer/series/0").asText());
		assertFalse(row.at("/answer/more").asBoolean());

		row = read(FakeNode.withKey("read", Map.of()).scraped(200, SCRAPE), "frontcache_hits");
		assertEquals(0, row.at("/answer/matched").asInt());
		assertEquals(2, row.at("/answer/availableNames").size());
	}

	@Test
	public void manySeriesAreCutAndCounted() throws IOException {
		String many = "# TYPE a counter\n" + IntStream.range(0, 300).mapToObj(i -> "a{n=\"" + i + "\"} 1\n").collect(Collectors.joining());
		JsonNode answer = read(FakeNode.withKey("read", Map.of()).scraped(200, many), "a").get("answer");
		assertEquals(Scrape.MAX_SERIES, answer.get("series").size());
		assertEquals(300, answer.get("matched").asInt());
		assertTrue(answer.get("more").asBoolean());
	}

	/** Its refusals are HTTP statuses, and a proxy in front has those too. */
	@Test
	public void eachRefusalIsItsOutcome() throws IOException {
		assertEquals("denied", outcome(401, "Metrics require this node's front-cache.api-key"));
		assertEquals("scope-denied", outcome(403, "Management key 'cms' has neither the 'metrics' nor"));
		assertEquals("unreachable", outcome(403, "<html>Forbidden</html>"));
		assertEquals("unsupported", outcome(404, "Prometheus export is not enabled - set front-cache.metrics.export"));
		assertEquals("unsupported", outcome(404, "Not Found"));
		assertEquals("unreachable", outcome(200, "<html>a page of the site</html>"));
	}

	/** Prometheus' own key: it may read this and nothing else. */
	@Test
	public void aKeyForTheScrapeAloneIsEnough() throws IOException {
		Map<String, String> noRead = Map.of("get-node-stats", "{\"action\":\"get-node-stats\",\"responseStatus\":\"ERROR\","
				+ "\"denied\":\"scope\",\"keyName\":\"mcp-ops\",\"requiredScope\":\"read\"}");
		assertEquals("ok", read(FakeNode.withKey("metrics", noRead).scraped(200, SCRAPE), "frontcache_").get("outcome").asText());
	}

	@Test
	public void theWholeScrapeIsNotOffered() throws IOException {
		try (FakeNode node = FakeNode.withKey("read", Map.of())) {
			for (List<String> names : List.of(List.<String>of(), List.of(""), List.of("frontcache_", " ")))
				assertThrows(IllegalArgumentException.class,
						() -> Ask.row(node, "get-metrics", Map.of("edge", "e", "names", names)));
		}
	}

	private static String outcome(int status, String body) throws IOException {
		return read(FakeNode.withKey("read", Map.of()).scraped(status, body), "frontcache_").get("outcome").asText();
	}

	private static JsonNode read(FakeNode node, String name) {
		try (node) {
			return Ask.row(node, "get-metrics", Map.of("edge", "e", "names", List.of(name)));
		}
	}
}
