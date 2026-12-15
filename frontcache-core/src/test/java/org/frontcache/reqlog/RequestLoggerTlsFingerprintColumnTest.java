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

import static org.frontcache.reqlog.RequestLoggerClientTypeRuleTest.BASE_LINE_COLUMNS;
import static org.frontcache.reqlog.RequestLoggerClientTypeRuleTest.GUARD;
import static org.frontcache.reqlog.RequestLoggerClientTypeRuleTest.REQUEST_LINE_COLUMNS;
import static org.frontcache.reqlog.RequestLoggerClientTypeRuleTest.TLS_FINGERPRINT;
import static org.frontcache.reqlog.RequestLoggerClientTypeRuleTest.VISITOR_TYPE;
import static org.frontcache.reqlog.RequestLoggerClientTypeRuleTest.context;
import static org.frontcache.reqlog.RequestLoggerClientTypeRuleTest.split;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.frontcache.core.FCHeaders;
import org.frontcache.core.RequestContext;
import org.frontcache.core.TlsFingerprint.Resolved;
import org.frontcache.core.TlsFingerprint.State;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * The tls-fingerprint column (2.16.0): the visitor's JA4 as the node resolved it, appended as the last token of every
 * line of both logs - after the guard column on the request log, after the visitor type on the failed-requests log -
 * so the columns a consumer reads by position stay where they were. It is how an operator finds the fingerprints worth
 * listing: the top values of the column for the rows that came 300 times a minute.
 */
public class RequestLoggerTlsFingerprintColumnTest {

	private static final String CHROME = "t13d1516h2_8daaf6152771_02713d6af862";
	private static final String URL = "https://www.example-site.com/en/coins.htm";

	private Logger requestLog;
	private Logger failedRequestLog;
	private ListAppender<ILoggingEvent> requestAppender;
	private ListAppender<ILoggingEvent> failedAppender;
	private Level previousRequestLevel;
	private Level previousFailedLevel;

	@Before
	public void captureLogs() {
		requestLog = (Logger) LoggerFactory.getLogger(RequestLogger.class);
		failedRequestLog = (Logger) LoggerFactory.getLogger("frontcache.failed-requests");
		previousRequestLevel = requestLog.getLevel();
		previousFailedLevel = failedRequestLog.getLevel();
		requestAppender = new ListAppender<ILoggingEvent>();
		requestAppender.start();
		failedAppender = new ListAppender<ILoggingEvent>();
		failedAppender.start();
		requestLog.setLevel(Level.TRACE);
		requestLog.addAppender(requestAppender);
		failedRequestLog.setLevel(Level.TRACE);
		failedRequestLog.addAppender(failedAppender);
	}

	@After
	public void releaseLogs() {
		requestLog.detachAppender(requestAppender);
		requestLog.setLevel(previousRequestLevel);
		failedRequestLog.detachAppender(failedAppender);
		failedRequestLog.setLevel(previousFailedLevel);
	}

	private static RequestContext fingerprinted(State state, String value) {
		RequestContext context = context("guest", "default", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)");
		context.setGuardSummary("impostor-search:dry-run");
		context.setTlsFingerprint(new Resolved(state, value));
		return context;
	}

	@Test
	public void theRequestLineEndsWithTheFingerprint() {
		RequestLogger.logRequest(URL, true, true, 1, 50874, fingerprinted(State.PRESENT, CHROME));

		List<String> columns = onlyLine(requestAppender);
		assertEquals(REQUEST_LINE_COLUMNS, columns.size());
		assertEquals(CHROME, columns.get(TLS_FINGERPRINT - 1));
		assertEquals("the guard column stays where 2.14.0 put it", "impostor-search:dry-run", columns.get(GUARD - 1));
		assertEquals("guest", columns.get(VISITOR_TYPE - 1));
	}

	/** A value the node dropped is never written - an untrusted peer's would be a client's choice in the log. */
	@Test
	public void noValueOrADroppedOneIsADash() {
		for (State state : new State[] { State.UNCONFIGURED, State.ABSENT, State.UNTRUSTED, State.MALFORMED })
			RequestLogger.logRequest(URL, true, true, 1, 2, fingerprinted(state, null));
		RequestLogger.logRequest(URL, true, true, 1, 2, context("guest", "default", "curl/8.4.0"));

		assertEquals(5, requestAppender.list.size());
		for (ILoggingEvent event : requestAppender.list)
		{
			List<String> columns = split(event.getFormattedMessage());
			assertEquals(REQUEST_LINE_COLUMNS, columns.size());
			assertEquals("-", columns.get(TLS_FINGERPRINT - 1));
		}
	}

	@Test
	public void theFailedRequestsLinesEndWithItAfterTheVisitorType() {
		RequestContext context = fingerprinted(State.PRESENT, CHROME);
		RequestLogger.logGuardedRequest("www.example-site.com/search", "impostor-search", 302, "challenged", true, context);

		List<String> failed = onlyLine(failedAppender);
		assertEquals(BASE_LINE_COLUMNS + 4, failed.size());
		assertEquals("impostor-search", failed.get(BASE_LINE_COLUMNS));
		assertEquals("302", failed.get(BASE_LINE_COLUMNS + 1));
		assertEquals("guest", failed.get(BASE_LINE_COLUMNS + 2));
		assertEquals(CHROME, failed.get(BASE_LINE_COLUMNS + 3));

		List<String> request = onlyLine(requestAppender);
		assertEquals(REQUEST_LINE_COLUMNS, request.size());
		assertEquals(CHROME, request.get(TLS_FINGERPRINT - 1));

		failedAppender.list.clear();
		RequestContext fallback = fingerprinted(State.PRESENT, CHROME);
		fallback.setFallbackUsed("timeout");
		RequestLogger.logRequest(URL, true, false, 1000, -1, fallback);
		failed = onlyLine(failedAppender);
		assertEquals(BASE_LINE_COLUMNS + 3, failed.size());
		assertEquals("timeout", failed.get(BASE_LINE_COLUMNS));
		assertEquals(CHROME, failed.get(BASE_LINE_COLUMNS + 2));

		failedAppender.list.clear();
		RequestLogger.logServedRequest("www.example-site.com/fc-x/debug/", "plugin:debug", 503, 1, 10,
				fingerprinted(State.PRESENT, CHROME));
		failed = onlyLine(failedAppender);
		assertEquals(BASE_LINE_COLUMNS + 4, failed.size());
		assertEquals(CHROME, failed.get(BASE_LINE_COLUMNS + 3));
	}

	/** An include logged under its page's context: the fingerprint is the page request's, counted once. */
	@Test
	public void anIncludeDoesNotInheritItsPagesFingerprint() {
		RequestContext page = fingerprinted(State.PRESENT, CHROME);
		RequestLogger.logRequest("https://www.example-site.com/fc/footer.htm", true, true, 0, 1581,
				page.forInclude(FCHeaders.COMPONENT_INCLUDE));

		assertEquals("-", onlyLine(requestAppender).get(TLS_FINGERPRINT - 1));
	}

	@Test
	public void theTraceHeaderNeverCarriesIt() {
		RequestContext context = fingerprinted(State.PRESENT, CHROME);
		context.setLogToHTTPHeaders();
		RequestLogger.logRequestToHeader(URL, "toplevel", true, false, 1, 50874, context, "0");

		String header = context.getTraceHeaders().get(FCHeaders.X_FRONTCACHE_TRACE_REQUEST + ".0");
		assertTrue(null != header);
		assertFalse(header, header.contains(CHROME));
	}

	private static List<String> onlyLine(ListAppender<ILoggingEvent> appender) {
		assertEquals("expected exactly one line, got " + appender.list.size(), 1, appender.list.size());
		return split(appender.list.get(0).getFormattedMessage());
	}
}
