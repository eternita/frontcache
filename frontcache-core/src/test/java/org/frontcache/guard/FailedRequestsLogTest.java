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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ch.qos.logback.classic.AsyncAppender;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.FileAppender;
import ch.qos.logback.core.rolling.FixedWindowRollingPolicy;
import ch.qos.logback.core.rolling.RollingFileAppender;
import ch.qos.logback.core.rolling.SizeAndTimeBasedRollingPolicy;
import ch.qos.logback.core.rolling.TimeBasedRollingPolicy;

/**
 * Where {@code day=} reads (2.17.0, L4): the files the node's own logback appender of {@code frontcache.failed-requests}
 * writes for that day - looked up through an {@code AsyncAppender}, by the rolling policy's pattern, {@code %i} and
 * compression included - and the active file only when it holds the day. A config a search cannot rely on is "not
 * searchable", with the reason - never a search that read nothing and answered "not found".
 */
public class FailedRequestsLogTest {

	private static final LocalDate DAY = LocalDate.of(2026, 12, 18);
	private static final DateTimeFormatter LOG_TIME =
			DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss,SSSZ").withZone(ZoneId.systemDefault());

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private LoggerContext context;
	private Logger logger;
	private File dir;
	private File active;

	@Before
	public void setUp() {
		context = new LoggerContext();
		logger = context.getLogger(FailedRequestsLog.LOGGER);
		dir = folder.getRoot();
		active = new File(dir, "frontcache-failed-requests.log");
	}

	/** A line of the day at that hour, in the node's zone - the way RequestLogger stamps it. */
	private static String lineAt(LocalDate day, int hour) {
		return LOG_TIME.format(day.atTime(hour, 0).atZone(ZoneId.systemDefault()).toInstant()) + " 8e1c x\n";
	}

	private File touch(String name, String content) throws IOException {
		File file = new File(dir, name);
		Files.writeString(file.toPath(), content, StandardCharsets.UTF_8);
		return file;
	}

	/** The e2e and shipped layout: an AsyncAppender around a RollingFileAppender. */
	private void rolling(TimeBasedRollingPolicy<ILoggingEvent> policy, String pattern, boolean withFile) {
		RollingFileAppender<ILoggingEvent> appender = new RollingFileAppender<>();
		appender.setContext(context);
		if (withFile)
			appender.setFile(active.getPath());
		policy.setContext(context);
		policy.setParent(appender);
		policy.setFileNamePattern(pattern);
		appender.setRollingPolicy(policy);
		AsyncAppender async = new AsyncAppender();
		async.setContext(context);
		async.addAppender(appender);
		logger.addAppender(async);
	}

	private static List<String> names(FailedRequestsLog.Located located) {
		List<String> names = new ArrayList<>();
		for (FailedRequestsLog.Source source : located.files())
			names.add(source.file().getName() + (source.active() ? " (active)" : ""));
		return names;
	}

	@Test
	public void theDaysArchiveAndTheActiveFileHoldingTheDay() throws Exception {
		rolling(new TimeBasedRollingPolicy<>(), dir + "/frontcache-failed-requests-%d{yyyy-MM-dd}.log.zip", true);
		touch("frontcache-failed-requests-2026-12-17.log.zip", "x");
		touch("frontcache-failed-requests-2026-12-18.log.zip", "x");
		touch("frontcache-failed-requests-2026-12-19.log.zip", "x");
		touch("frontcache-requests-2026-12-18.log.zip", "x");
		touch(active.getName(), lineAt(DAY, 23) + lineAt(DAY.plusDays(1), 1));

		FailedRequestsLog.Located located = FailedRequestsLog.locate(logger, DAY);
		assertNull(located.reason());
		assertEquals("a quiet midnight leaves the day's tail in the active file",
				List.of("frontcache-failed-requests-2026-12-18.log.zip", active.getName() + " (active)"), names(located));
	}

	@Test
	public void anActiveFileThatStartedAfterTheDayOrIsEmptyIsNotRead() throws Exception {
		rolling(new TimeBasedRollingPolicy<>(), dir + "/frontcache-failed-requests-%d{yyyy-MM-dd}.log.zip", true);
		touch("frontcache-failed-requests-2026-12-18.log.zip", "x");

		touch(active.getName(), lineAt(DAY.plusDays(1), 0));
		assertEquals(List.of("frontcache-failed-requests-2026-12-18.log.zip"), names(FailedRequestsLog.locate(logger, DAY)));

		touch(active.getName(), "");
		assertEquals(List.of("frontcache-failed-requests-2026-12-18.log.zip"), names(FailedRequestsLog.locate(logger, DAY)));

		touch(active.getName(), "not a log line\n");
		assertEquals("a first line that is no log line is read, not skipped", 2, FailedRequestsLog.locate(logger, DAY).files().size());

		touch(active.getName(), lineAt(DAY, 0));
		assertEquals(List.of("frontcache-failed-requests-2026-12-18.log.zip", active.getName() + " (active)"),
				names(FailedRequestsLog.locate(logger, DAY)));
	}

	@Test
	public void sizeAndTimeArchivesAreEveryIndexOfTheDay() throws Exception {
		rolling(new SizeAndTimeBasedRollingPolicy<>(), dir + "/failed-%d{yyyy-MM-dd}.%i.log.gz", true);
		touch("failed-2026-12-18.0.log.gz", "x");
		touch("failed-2026-12-18.1.log.gz", "x");
		touch("failed-2026-12-18.12.log.gz", "x");
		touch("failed-2026-12-17.0.log.gz", "x");

		List<String> names = names(FailedRequestsLog.locate(logger, DAY));
		assertEquals(names.toString(), 3, names.size());
		assertTrue(names.contains("failed-2026-12-18.12.log.gz"));
	}

	@Test
	public void hourlyArchivesAreEveryHourOfTheDay() throws Exception {
		rolling(new TimeBasedRollingPolicy<>(), dir + "/failed-%d{yyyy-MM-dd_HH}.log", false);
		for (int hour = 0; hour < 24; hour++)
			touch(String.format("failed-2026-12-18_%02d.log", hour), "x");
		touch("failed-2026-12-19_00.log", "x");
		touch("failed-2026-12-17_23.log", "x");

		List<String> names = names(FailedRequestsLog.locate(logger, DAY));
		assertEquals(names.toString(), 24, names.size());
		assertFalse(names.contains("failed-2026-12-19_00.log"));
	}

	@Test
	public void aPlainFileAppenderIsItsOneFile() throws Exception {
		FileAppender<ILoggingEvent> appender = new FileAppender<>();
		appender.setContext(context);
		appender.setFile(active.getPath());
		logger.addAppender(appender);

		touch(active.getName(), lineAt(DAY.minusDays(30), 1));
		assertEquals(List.of(active.getName() + " (active)"), names(FailedRequestsLog.locate(logger, DAY)));
		assertTrue(FailedRequestsLog.locate(logger, DAY.minusDays(31)).files().isEmpty());
	}

	@Test
	public void aConfigASearchCannotRelyOnIsNotSearchableAndSaysWhy() throws Exception {
		assertNotNull("no appender", FailedRequestsLog.locate(logger, DAY).reason());

		rolling(new TimeBasedRollingPolicy<>(), dir + "/failed-%d{yyyy-MM}.log.zip", true);
		String monthly = FailedRequestsLog.locate(logger, DAY).reason();
		assertTrue(monthly, monthly.contains("monthly"));

		logger.detachAndStopAllAppenders();
		rolling(new TimeBasedRollingPolicy<>(), dir + "/%d{yyyy-MM-dd}/failed.log.zip", true);
		String inDirectory = FailedRequestsLog.locate(logger, DAY).reason();
		assertTrue(inDirectory, inDirectory.contains("directory"));

		logger.detachAndStopAllAppenders();
		RollingFileAppender<ILoggingEvent> fixed = new RollingFileAppender<>();
		fixed.setContext(context);
		fixed.setFile(active.getPath());
		FixedWindowRollingPolicy window = new FixedWindowRollingPolicy();
		window.setContext(context);
		window.setParent(fixed);
		window.setFileNamePattern(dir + "/failed.%i.log");
		fixed.setRollingPolicy(window);
		logger.addAppender(fixed);
		String noDay = FailedRequestsLog.locate(logger, DAY).reason();
		assertTrue(noDay, noDay.contains("FixedWindowRollingPolicy"));
	}
}
