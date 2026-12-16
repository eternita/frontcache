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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import org.frontcache.FCConfig;
import org.frontcache.core.ClientIpResolver;
import org.frontcache.core.RequestContext;
import org.frontcache.guard.GuardRule;
import org.frontcache.guard.GuardRuleParser;
import org.frontcache.guard.ratelimit.GuardPaceRegistry;
import org.frontcache.guard.ratelimit.GuardRateLimiterRegistry;
import org.frontcache.guard.ratelimit.PaceSchedule;
import org.frontcache.guard.ratelimit.RateKeyRequests;
import org.frontcache.guard.ratelimit.WindowLimiter;
import org.frontcache.metrics.FcMetricsExport;
import org.frontcache.plugin.event.FcEvent;
import org.frontcache.plugin.event.RateLimitExceeded;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * {@code key=header:} and {@code key=cookie:} count by a value that is a credential - an API key, a session id
 * (2.16.0). It goes into the counter's hash and nowhere else. This feeds two recognisable values through a crossing, a
 * dry run, a refusal and a pace, and looks for them everywhere the guard writes: the event, the log lines (every
 * logger under org.frontcache, at TRACE), the request log's guard reason, the rule as the console and get-guard-rules
 * render it, the registries, and the metrics scrape (whose rate-limit series an engine binds - none runs here; their
 * one label is the bucket's name, {@code guard.ratelimit.takeovers{name}}).
 */
public class RateKeySecretTest {

	private static final String API_KEY = "sk-live-7f3c9a2e1b";
	private static final String SESSION = "sess-41d8cd98f00b";

	/** FcMetricsExport.EXPORT_KEY, package-private there */
	private static final String METRICS_EXPORT = "front-cache.metrics.export";

	private final GuardRuleParser parser = new GuardRuleParser(Collections.<String>emptySet());

	private Logger frontcacheLogger;
	private Level previousLevel;
	private final ListAppender<ILoggingEvent> appender = new ListAppender<ILoggingEvent>();

	@Before
	public void setUp() {
		GuardRateLimiterRegistry.reset();
		GuardPaceRegistry.reset();
		ClientIpResolver.install(new ClientIpResolver("", "X-Forwarded-For"));
		frontcacheLogger = (Logger) LoggerFactory.getLogger("org.frontcache");
		previousLevel = frontcacheLogger.getLevel();
		frontcacheLogger.setLevel(Level.TRACE);
		appender.start();
		frontcacheLogger.addAppender(appender);
	}

	@After
	public void tearDown() {
		frontcacheLogger.detachAppender(appender);
		frontcacheLogger.setLevel(previousLevel);
		FcEventBus.stopAll();
		FcMetricsExport.stop();
		FCConfig.setProperty(METRICS_EXPORT, "none");
		GuardRateLimiterRegistry.reset();
		GuardPaceRegistry.reset();
		ClientIpResolver.reload();
	}

	@Test
	public void aHeadersOrACookiesValueIsInNothingTheGuardWrites() throws InterruptedException {
		List<FcEvent> received = Collections.synchronizedList(new ArrayList<>());
		PluginCounters counters = new PluginCounters();
		FcEventBus.subscribe("test", FcEventBusTest.listener(Set.of(RateLimitExceeded.class), received::addAll), 100,
				counters);
		FCConfig.setProperty(METRICS_EXPORT, "prometheus");
		FcMetricsExport.start();

		GuardRule api = bound("api-key | rate:2/1m key=header:X-Api-Key | reject:429 Too Many Requests");
		GuardRule session = bound("session | rate:2/1m key=cookie:sid | reject:429 Too Many Requests");
		GuardRule dryRun = bound("api-dry | rate:1/1m key=header:X-Api-Key | reject:429 | dry-run");
		GuardRule paced = bound("api-pace | uri~^/api/ | pace:1/1m key=header:X-Api-Key");

		List<String> written = new ArrayList<String>();
		for (int i = 0; i < 3; i++)
		{
			RequestContext withKey = RateKeyRequests.from("203.0.113.7").header("X-Api-Key", API_KEY).context();
			if (api.matches(withKey))
				written.add(api.logReason(withKey, false));
			RequestContext withSession = RateKeyRequests.from("203.0.113.8").cookie("sid", SESSION).context();
			if (session.matches(withSession))
				written.add(session.logReason(withSession, false));
			RequestContext dry = RateKeyRequests.from("203.0.113.9").header("X-Api-Key", API_KEY).context();
			if (dryRun.matches(dry))
				written.add(dryRun.logReason(dry, true));
		}
		PaceSchedule schedule = paced.getAction().getPaceSchedule();
		assertNotNull(schedule);

		FcEventBusTest.waitFor(() -> 3 <= counters.delivered.sum());
		assertEquals("three crossings: " + received, 3, received.size());
		for (FcEvent event : received)
		{
			RateLimitExceeded exceeded = (RateLimitExceeded) event;
			assertTrue("the client key is the address: " + exceeded, exceeded.clientKey().startsWith("203.0.113."));
			assertTrue(RateLimitExceeded.KEY_HEADER.equals(exceeded.keyKind()) || RateLimitExceeded.KEY_COOKIE.equals(exceeded.keyKind()));
			written.add(exceeded.toString());
		}
		assertTrue("the refusals' log reasons name the address: " + written, written.contains("api-key#203.0.113.7"));
		assertTrue(written.toString(), written.contains("session#203.0.113.8"));
		assertTrue(written.toString(), written.contains("api-dry:dry-run"));

		for (GuardRule rule : new GuardRule[] { api, session, dryRun, paced })
		{
			written.add(rule.toString());
			written.add(rule.getCondition());
			written.add(rule.getAction().toString());
		}
		for (WindowLimiter limiter : GuardRateLimiterRegistry.getLimiters())
			written.add(limiter + " " + limiter.getKey());
		written.add(schedule.getBucket() + " " + schedule.getKey());
		for (ILoggingEvent line : appender.list)
			written.add(line.getFormattedMessage());

		FcMetricsExport.refresh();
		String scrape = FcMetricsExport.scrape();
		assertNotNull(scrape);
		written.add(scrape);

		assertFalse("nothing written", written.isEmpty());
		for (String text : written)
		{
			assertFalse("the API key leaked into: " + text, text.contains(API_KEY));
			assertFalse("the session id leaked into: " + text, text.contains(SESSION));
		}
	}

	private GuardRule bound(String line) {
		GuardRule rule = parser.parse(line);
		rule.bindCounters();
		return rule;
	}

}
