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
import static org.frontcache.reqlog.RequestLoggerClientTypeRuleTest.VISITOR_TYPE;
import static org.frontcache.reqlog.RequestLoggerClientTypeRuleTest.context;
import static org.frontcache.reqlog.RequestLoggerClientTypeRuleTest.split;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.frontcache.core.FCHeaders;
import org.frontcache.core.RequestContext;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * The request log's guard column (2.14.0): what the guard rules did with the request, as the last token of every line
 * of frontcache-requests.log - so {@code grep presence-gate} finds the requests a dry-run rule would act on, beside how
 * they were served - and a request-log line for a request a guard rule answered, which had none before.
 *
 * Pinned here because each is silent when broken: an include logged under its page's context that keeps the page's
 * summary is a well-formed line that is wrong; a failed-requests line that gains the column moves nothing a test of
 * the request log would see; and a rule name in the trace header is visible to any client that asks for it.
 */
public class RequestLoggerGuardColumnTest {

	private static final int IS_CACHED = 8;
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

	@Test
	public void noRuleMatchedReadsAsADash() {

		RequestLogger.logRequest(URL, true, true, 1, 50874, context("guest", "default", "curl/8.4.0"));

		List<String> columns = onlyLine(requestAppender);
		assertEquals(REQUEST_LINE_COLUMNS, columns.size());
		assertEquals("-", columns.get(GUARD - 1));
		assertEquals("the visitor type stays where 2.13.0 put it", "guest", columns.get(VISITOR_TYPE - 1));
	}

	@Test
	public void aMatchedRequestNamesItsRulesLast() {

		RequestContext context = guarded("presence-gate:dry-run,office:allowed");

		RequestLogger.logRequest(URL, true, false, 12, 1676, context);

		List<String> columns = onlyLine(requestAppender);
		assertEquals(REQUEST_LINE_COLUMNS, columns.size());
		assertEquals("presence-gate:dry-run,office:allowed", columns.get(GUARD - 1));
		assertEquals("dynamic", columns.get(IS_CACHED - 1));
	}

	@Test
	public void aPluginServedLineNamesThemToo() {

		RequestLogger.logServedRequest("www.example-site.com/fc-x/challenge/?p=pow", "plugin:challenge", 200, 2, 10,
				guarded("presence-gate:dry-run"));

		List<String> columns = onlyLine(requestAppender);
		assertEquals(REQUEST_LINE_COLUMNS, columns.size());
		assertEquals("presence-gate:dry-run", columns.get(GUARD - 1));
	}

	/** The failed-requests log keeps the visitor type last: its consumers read the reason and status by position. */
	@Test
	public void theFailedRequestsCopyOfAFallbackHasNoGuardColumn() {

		RequestContext context = guarded("presence-gate:dry-run");
		context.setFallbackUsed("timeout");

		RequestLogger.logRequest(URL, true, false, 1000, -1, context);

		List<String> failed = onlyLine(failedAppender);
		assertEquals(BASE_LINE_COLUMNS + 3, failed.size());
		assertEquals("timeout", failed.get(BASE_LINE_COLUMNS));
		assertEquals("guest", failed.get(BASE_LINE_COLUMNS + 1));
		assertEquals("presence-gate:dry-run", onlyLine(requestAppender).get(GUARD - 1));
	}

	/** G2: the guard answered the request, so the request log gets its one line - and the failed log its usual one. */
	@Test
	public void aGuardAnsweredRequestHasALineOnBothLogs() {

		RequestContext context = guarded("presence-gate:dry-run,listed:rejected");

		RequestLogger.logGuardedRequest("www.example-site.com/en/coins.htm", "listed", 403, "rejected", true, context);

		List<String> failed = onlyLine(failedAppender);
		assertEquals("the failed-requests line is what it was, and the fingerprint", BASE_LINE_COLUMNS + 4, failed.size());
		assertEquals("listed", failed.get(BASE_LINE_COLUMNS));
		assertEquals("403", failed.get(BASE_LINE_COLUMNS + 1));
		assertEquals("guest", failed.get(BASE_LINE_COLUMNS + 2));

		List<String> request = onlyLine(requestAppender);
		assertEquals("the request log's layout, no reason and no status", REQUEST_LINE_COLUMNS, request.size());
		assertEquals("error", request.get(4));
		assertEquals("direct", request.get(6));
		assertEquals("rejected", request.get(IS_CACHED - 1));
		assertEquals("0", request.get(8));
		assertEquals("-1", request.get(9));
		assertEquals("guest", request.get(VISITOR_TYPE - 1));
		assertEquals("presence-gate:dry-run,listed:rejected", request.get(GUARD - 1));
	}

	/** A dry-run match does not end the request: its own line names the rule, so the guard writes none there. */
	@Test
	public void aDryRunMatchWritesNoRequestLogLineOfItsOwn() {

		RequestLogger.logGuardedRequest("www.example-site.com/en/coins.htm", "presence-gate:dry-run", 0, "dry-run", false,
				guarded("presence-gate:dry-run"));

		assertEquals(1, failedAppender.list.size());
		assertTrue(requestAppender.list.isEmpty());
	}

	/**
	 * The include processor logs an include under a copy of its page's context. The guard ran for the page: an include
	 * line that kept the summary would make a grep for the rule count one request once per fragment.
	 */
	@Test
	public void anIncludeLoggedUnderItsPagesContextDoesNotInheritTheGuard() {

		RequestContext page = guarded("presence-gate:dry-run");
		page.setLogToHTTPHeaders();

		RequestContext include = page.forInclude(FCHeaders.COMPONENT_INCLUDE);
		RequestLogger.logRequest("https://www.example-site.com/fc/include-footer.htm", true, true, 0, 1581, include);

		List<String> columns = onlyLine(requestAppender);
		assertEquals("include", columns.get(5));
		assertEquals("-", columns.get(GUARD - 1));
		assertEquals("the page keeps its own", "presence-gate:dry-run", page.getGuardSummary());
		assertEquals("the copy keeps the rest of the page's context", page.getRequestId(), include.getRequestId());
		assertTrue("and shares the page's trace buffer", page.getTraceHeaders() == include.getTraceHeaders());
		assertNull(include.getGuardSummary());
	}

	/** Any client can turn the trace header on: the rules that matched it would be an oracle for evading them. */
	@Test
	public void theTraceHeaderNeverNamesAGuardRule() {

		RequestContext context = guarded("presence-gate:dry-run");
		context.setLogToHTTPHeaders();

		RequestLogger.logRequestToHeader(URL, "toplevel", true, false, 1, 50874, context, "0");

		String header = context.getTraceHeaders().get(FCHeaders.X_FRONTCACHE_TRACE_REQUEST + ".0");
		assertTrue("nothing was buffered for the trace header", null != header);
		assertFalse(header, header.contains("presence-gate"));
	}

	private static RequestContext guarded(String summary) {

		RequestContext context = context("guest", "default", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)");
		context.setGuardSummary(summary);
		return context;
	}

	private static List<String> onlyLine(ListAppender<ILoggingEvent> appender) {

		assertEquals("expected exactly one line, got " + appender.list.size(), 1, appender.list.size());

		return split(appender.list.get(0).getFormattedMessage());
	}

}
