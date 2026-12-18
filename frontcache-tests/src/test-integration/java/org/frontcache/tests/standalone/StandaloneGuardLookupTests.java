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
package org.frontcache.tests.standalone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.frontcache.client.FrontCacheClient;
import org.frontcache.guard.GuardJournal;
import org.frontcache.guard.GuardJournalEntry;
import org.frontcache.guard.GuardLogSearch;
import org.frontcache.guard.GuardLookup;
import org.frontcache.io.ActionResponse;
import org.frontcache.io.GuardLookupActionResponse;
import org.frontcache.tests.TestConfig;
import org.frontcache.tests.base.ApiKeys;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * {@code guard-lookup} (2.17.0) on the standalone node: the id on the block page finds its answer, an
 * address finds what holds it - a rate bucket, a list with the comment above its entry. The arithmetic is
 * {@code GuardJournalTest}'s and {@code GuardLookupTest}'s; this pins the action, its wire form and the node's own
 * wiring (the answer is journaled where it is sent, the lists are the home's, {@code day=} reads the failed-requests
 * log the home's {@code fc-logback.xml} writes).
 */
public class StandaloneGuardLookupTests {

	private static final String STANDALONE = TestConfig.FRONTCACHE_STANDALONE_TEST_BASE_URI_LOCALHOST;
	private static final String HTML = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8";
	private static final String LOOKUP_LIST = "e2e-lookup.txt";

	private CloseableHttpClient client;
	private FrontCacheClient node;

	@Before
	public void setUp() {
		// no retries: Apache HttpClient retries a 429 after its Retry-After, into the next window
		client = HttpClients.custom().disableAutomaticRetries().build();
		node = new FrontCacheClient(STANDALONE, ApiKeys.TEST_API_KEY_LOCALHOST);
	}

	@After
	public void tearDown() throws Exception {
		client.close();
		Files.deleteIfExists(lookupList().toPath());
	}

	private static File lookupList() {
		String home = System.getProperty("frontcache-tests.home");
		assertNotNull("frontcache-tests.home is not set", home);
		return new File(home, "FRONTCACHE_HOME_STANDALONE/conf/lists/" + LOOKUP_LIST);
	}

	/** @return the request id of the answer */
	private String get(String path, String accept, int expectedStatus) throws Exception {
		HttpGet get = new HttpGet(STANDALONE + path);
		get.addHeader("Accept", accept);
		try (ClassicHttpResponse response = client.executeOpen(null, get, null)) {
			assertEquals(path, expectedStatus, response.getCode());
			EntityUtils.consume(response.getEntity());
			return response.getFirstHeader("x-frontcache-request-id").getValue();
		}
	}

	private GuardLookupActionResponse byId(String id) {
		GuardLookupActionResponse answer = node.guardLookup(id, null);
		assertNotNull(answer);
		assertFalse("a 2.17.0 node answers guard-lookup itself", FrontCacheClient.isPing(answer));
		return answer;
	}

	@Test
	public void theIdOnTheBlockPageFindsItsAnswerAndWhatHoldsItsAddress() throws Exception {
		String marker = UUID.randomUUID().toString();
		String id = get("common/page/" + marker + ".jsp?token=s3cret", HTML, 403);

		GuardLookupActionResponse answer = byId(id);
		assertEquals(ActionResponse.RESPONSE_STATUS_OK, answer.getResponseStatus());
		assertEquals(GuardLookupActionResponse.BY_REQUEST_ID, answer.getQuery());
		assertEquals(id, answer.getValue());
		assertEquals("localhost-fc-standalone", answer.getNode());
		assertEquals(1, answer.getEntries().size());

		GuardJournalEntry entry = answer.getEntries().get(0);
		assertEquals(GuardJournalEntry.ANSWER, entry.kind());
		assertEquals("page-e2e", entry.rule());
		assertEquals("rejected", entry.disposition());
		assertEquals(403, entry.status());
		assertTrue("the block page was shown", entry.page());
		assertEquals("/common/page/" + marker + ".jsp", entry.path());
		assertNotNull(entry.address());

		GuardJournal.Coverage navigations = answer.getCoverage().get(0);
		assertEquals(GuardJournal.RING_NAVIGATIONS, navigations.ring());
		assertTrue(navigations.written() >= 1);
		assertTrue(navigations.oldest() > 0 && navigations.oldest() <= entry.time());
		assertTrue(answer.getSince() <= entry.time());

		assertEquals("the address the entry names is explained", 1, answer.getAddresses().size());
		assertEquals(entry.address(), answer.getAddresses().get(0).address());
		assertTrue("the query never leaves the node: " + answer.getEntries(),
				!answer.getEntries().toString().contains("s3cret"));
	}

	@Test
	public void anAddressFindsItsRateBucketAndItsRefusals() throws Exception {
		String prefix = "common/rate-limit/" + UUID.randomUUID();
		String refused = null;
		for (int i = 0; i < 6 && null == refused; i++) {
			HttpGet get = new HttpGet(STANDALONE + prefix + "-" + i + ".jsp");
			try (ClassicHttpResponse response = client.executeOpen(null, get, null)) {
				EntityUtils.consume(response.getEntity());
				if (429 == response.getCode())
					refused = response.getFirstHeader("x-frontcache-request-id").getValue();
			}
		}
		assertNotNull("ratelimit-e2e (3/2s) refused one of six", refused);
		String refusedId = refused;

		GuardJournalEntry entry = byId(refusedId).getEntries().get(0);
		assertEquals("ratelimit-e2e", entry.rule());
		assertFalse("no Accept naming text/html: not a navigation, and no page", entry.page());

		GuardLookupActionResponse answer = node.guardLookup(null, entry.address());
		assertEquals(GuardLookupActionResponse.BY_ADDRESS, answer.getQuery());
		assertTrue(answer.getEntries().stream().anyMatch(e -> refusedId.equals(e.requestId())));
		GuardLookup.Bucket bucket = answer.getAddresses().get(0).buckets().stream()
				.filter(b -> "ratelimit-e2e".equals(b.bucket())).findFirst().orElseThrow();
		assertEquals("rate", bucket.type());
		assertEquals("ip", bucket.key());
		assertEquals(3, bucket.limit());
		assertEquals(2, bucket.windowSeconds());
		assertTrue(bucket.readable());
	}

	@Test
	public void aListHoldingTheAddressSaysWhoseItIsAndWhatTheCommentAboveItSays() throws Exception {
		String id = get("common/page/" + UUID.randomUUID() + ".jsp", HTML, 403);
		String address = byId(id).getEntries().get(0).address();
		lookupList().getParentFile().mkdirs(); // conf/lists/ is a plugin's to create - a fresh home has none
		Files.writeString(lookupList().toPath(), "# e2e: written by StandaloneGuardLookupTests\n" + address + "\n",
				StandardCharsets.UTF_8);

		List<GuardLookup.ListHit> lists = node.guardLookup(null, address).getAddresses().get(0).lists();
		GuardLookup.ListHit hit = lists.stream().filter(l -> ("lists/" + LOOKUP_LIST).equals(l.list())).findFirst()
				.orElseThrow(() -> new AssertionError("no " + LOOKUP_LIST + " in " + lists));
		assertEquals(GuardLookup.OWNER_OPERATOR, hit.owner());
		assertTrue("no rule reads it", hit.readBy().isEmpty());
		assertEquals("# e2e: written by StandaloneGuardLookupTests", hit.entries().get(0).comment());
		assertEquals(address, hit.entries().get(0).block());
	}

	@Test
	public void aBadQueryIsRefusedAndAnUnknownIdIsNothingFoundWithItsCoverage() {
		assertEquals(ActionResponse.RESPONSE_STATUS_ERROR, node.guardLookup(null, null).getResponseStatus());
		assertEquals(ActionResponse.RESPONSE_STATUS_ERROR, node.guardLookup("a", "127.0.0.1").getResponseStatus());
		assertEquals(ActionResponse.RESPONSE_STATUS_ERROR, node.guardLookup("<script>", null).getResponseStatus());
		assertEquals(ActionResponse.RESPONSE_STATUS_ERROR, node.guardLookup(null, "127.0.0.0/8").getResponseStatus());

		GuardLookupActionResponse none = byId(UUID.randomUUID().toString());
		assertEquals(ActionResponse.RESPONSE_STATUS_OK, none.getResponseStatus());
		assertTrue(none.getEntries().isEmpty());
		assertEquals("both rings say how far back they reach", 2, none.getCoverage().size());
		assertTrue(none.getSince() > 0);
	}

	/**
	 * {@code day=} (L4): the day's failed-requests log on the node - the files the home's {@code fc-logback.xml} names,
	 * the active one today - holds the block page's line, parsed back as the journal has it, its address explained.
	 */
	@Test
	public void theDaysFailedRequestsLogHoldsTheBlockPagesLine() throws Exception {
		String marker = UUID.randomUUID().toString();
		String id = get("common/page/" + marker + ".jsp?token=s3cret", HTML, 403);
		String today = LocalDate.now().toString();

		// the failed-requests appender is asynchronous: the line reaches the file a moment after the answer
		GuardLookupActionResponse answer = null;
		for (int i = 0; i < 50; i++) {
			answer = node.guardLookup(id, null, today);
			assertNotNull(answer);
			assertEquals(ActionResponse.RESPONSE_STATUS_OK, answer.getResponseStatus());
			if (null != answer.getLog() && !answer.getLog().entries().isEmpty())
				break;
			Thread.sleep(100);
		}
		GuardLogSearch.Result log = answer.getLog();
		assertNotNull("a 2.17.0 node answers day=", log);
		assertEquals(log.reason(), GuardLogSearch.SEARCHED, log.state());
		assertEquals(today, log.day());
		assertNull("read to the end: " + log, log.stopped());
		assertTrue("today's active file was read: " + log.files(), log.files().stream()
				.anyMatch(f -> f.active() && "frontcache-failed-requests.log".equals(f.name()) && f.complete()));
		assertEquals(1, log.entries().size());

		GuardJournalEntry line = log.entries().get(0);
		GuardJournalEntry journaled = answer.getEntries().get(0);
		assertEquals(GuardJournalEntry.ANSWER, line.kind());
		assertEquals(id, line.requestId());
		assertEquals("page-e2e", line.rule());
		assertEquals("rejected", line.disposition());
		assertEquals(403, line.status());
		assertEquals("/common/page/" + marker + ".jsp", line.path());
		assertEquals(journaled.address(), line.address());
		assertTrue("the log line and the journal agree on when (" + line.time() + " / " + journaled.time() + ")",
				Math.abs(line.time() - journaled.time()) < 5000);
		assertFalse("the query never leaves the node: " + log, log.toString().contains("s3cret"));
		assertEquals(1, answer.getAddresses().size());
	}

	@Test
	public void aDayWithNoLogIsSearchedAndEmptyAndABadDayIsRefused() {
		GuardLookupActionResponse old = node.guardLookup(UUID.randomUUID().toString(), null, "2001-01-01");
		assertEquals(ActionResponse.RESPONSE_STATUS_OK, old.getResponseStatus());
		assertEquals(GuardLogSearch.SEARCHED, old.getLog().state());
		assertTrue("no file of that day: " + old.getLog().files(), old.getLog().files().isEmpty());
		assertTrue(old.getLog().entries().isEmpty());

		assertNull("no day, no log search", byId(UUID.randomUUID().toString()).getLog());
		assertEquals(ActionResponse.RESPONSE_STATUS_ERROR,
				node.guardLookup(UUID.randomUUID().toString(), null, "18.12.2026").getResponseStatus());
		assertEquals(ActionResponse.RESPONSE_STATUS_ERROR,
				node.guardLookup(UUID.randomUUID().toString(), null, "2026-02-30").getResponseStatus());
		assertEquals("a day is for a request id", ActionResponse.RESPONSE_STATUS_ERROR,
				node.guardLookup(null, "127.0.0.1", "2026-12-18").getResponseStatus());
	}
}
