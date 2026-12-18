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
package org.frontcache.reqlog;

import static org.frontcache.reqlog.RequestLoggerClientTypeRuleTest.context;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.frontcache.core.RequestContext;
import org.frontcache.core.TlsFingerprint.Resolved;
import org.frontcache.core.TlsFingerprint.State;
import org.frontcache.guard.GuardJournalEntry;
import org.frontcache.guard.GuardLogSearch;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * The failed-requests log is written here and read back by {@code guard-lookup}'s {@code day=} (2.17.0,
 * {@link GuardLogSearch#parse}) - two sides of one format. A column added to a failed-requests line must still parse
 * back into the same entry: change this test and the parser together, never one of them.
 */
public class RequestLoggerParsedBackTest {

	private static final String CHROME = "t13d1516h2_8daaf6152771_02713d6af862";
	private static final String AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64)";

	private Logger failedRequestLog;
	private ListAppender<ILoggingEvent> failedAppender;
	private Level previousLevel;

	@Before
	public void captureLog() {
		failedRequestLog = (Logger) LoggerFactory.getLogger("frontcache.failed-requests");
		previousLevel = failedRequestLog.getLevel();
		failedAppender = new ListAppender<ILoggingEvent>();
		failedAppender.start();
		failedRequestLog.setLevel(Level.TRACE);
		failedRequestLog.addAppender(failedAppender);
	}

	@After
	public void releaseLog() {
		failedRequestLog.detachAppender(failedAppender);
		failedRequestLog.setLevel(previousLevel);
	}

	private GuardJournalEntry onlyLineParsed() {
		assertEquals(1, failedAppender.list.size());
		String line = failedAppender.list.get(0).getFormattedMessage();
		failedAppender.list.clear();
		GuardJournalEntry entry = GuardLogSearch.parse(line);
		assertNotNull(line, entry);
		return entry;
	}

	private static RequestContext visitor() {
		RequestContext context = context("guest", "default", AGENT);
		context.setVisitorType("customer", "guest");
		context.setTlsFingerprint(new Resolved(State.PRESENT, CHROME));
		return context;
	}

	@Test
	public void aGuardAnswerParsesBackAsTheJournalWouldHaveIt() {
		long before = System.currentTimeMillis() - 1000;
		RequestLogger.logGuardedRequest("www.example-site.com/en/coins.htm?token=s3cret", "listed", 403, "rejected", true,
				visitor(), 1500);

		GuardJournalEntry entry = onlyLineParsed();
		assertEquals(GuardJournalEntry.ANSWER, entry.kind());
		assertEquals("1649b11f-8acf-4718-8e0b-abdcf7356212", entry.requestId());
		assertTrue(entry.time() >= before && entry.time() <= System.currentTimeMillis());
		assertEquals("toplevel", entry.requestType());
		assertEquals("203.0.113.7", entry.address());
		assertEquals("www.example-site.com", entry.host());
		assertEquals("/en/coins.htm", entry.path());
		assertEquals("listed", entry.rule());
		assertEquals("rejected", entry.disposition());
		assertEquals(403, entry.status());
		assertEquals(1500, entry.heldMillis());
		assertEquals("guest", entry.clientType());
		assertEquals("default", entry.clientTypeRule());
		assertEquals("customer", entry.visitorType());
		assertEquals(AGENT, entry.userAgent());
		assertEquals(CHROME, entry.tlsFingerprint());
	}

	@Test
	public void aDryRunMatchParsesBackAsOne() {
		RequestLogger.logGuardedRequest("www.example-site.com/search", "impostor-search:dry-run", 0, "dry-run", false,
				visitor());

		GuardJournalEntry entry = onlyLineParsed();
		assertEquals(GuardJournalEntry.DRY_RUN, entry.kind());
		assertEquals("impostor-search", entry.rule());
		assertEquals(0, entry.status());
	}

	@Test
	public void aFallbackAndAFailedPluginAnswerParseBackAsFailed() {
		RequestContext fallback = visitor();
		fallback.setFallbackUsed("timeout");
		RequestLogger.logRequest("https://www.example-site.com/fc/footer.htm?x=1", true, false, 1000, -1, fallback);

		GuardJournalEntry entry = onlyLineParsed();
		assertEquals(GuardJournalEntry.FAILED, entry.kind());
		assertEquals("timeout", entry.outcome());
		assertNull(entry.rule());
		assertEquals("/fc/footer.htm", entry.path());
		assertEquals("customer", entry.visitorType());
		assertEquals(CHROME, entry.tlsFingerprint());

		RequestLogger.logServedRequest("www.example-site.com/fc-x/debug/", "plugin:debug", 503, 1, 10, visitor());
		GuardJournalEntry plugin = onlyLineParsed();
		assertEquals(GuardJournalEntry.FAILED, plugin.kind());
		assertEquals("plugin:debug", plugin.outcome());
		assertEquals(503, plugin.status());
		assertEquals("customer", plugin.visitorType());
	}
}
