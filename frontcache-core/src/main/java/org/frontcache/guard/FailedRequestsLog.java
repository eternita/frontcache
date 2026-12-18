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

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.regex.Pattern;

import org.slf4j.ILoggerFactory;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.FileAppender;
import ch.qos.logback.core.rolling.RollingFileAppender;
import ch.qos.logback.core.rolling.RollingPolicy;
import ch.qos.logback.core.rolling.TimeBasedRollingPolicy;
import ch.qos.logback.core.rolling.helper.DateTokenConverter;
import ch.qos.logback.core.rolling.helper.FileNamePattern;
import ch.qos.logback.core.rolling.helper.PeriodicityType;
import ch.qos.logback.core.rolling.helper.RollingCalendar;
import ch.qos.logback.core.spi.AppenderAttachable;

/**
 * Where the failed-requests log of one day is on this node (2.17.0, {@code guard-lookup}'s {@code day=}, phase L4 of
 * the address-dossier design) - read from the logback appender of the logger {@value #LOGGER}, <b>never from a
 * parameter</b>: a caller names a day, and the files are the ones the node's own logging config writes for it, so no
 * caller can name a path.
 *
 * <p>The appender is the logger's own (an {@code AsyncAppender} or another wrapper is looked through): a plain
 * {@code FileAppender} is its one file; a {@code RollingFileAppender} with a {@code TimeBasedRollingPolicy} (size and
 * time included) is the day's archives - every file in the pattern's directory whose name the pattern gives for a
 * period of that day, {@code %i} and a {@code .zip} / {@code .gz} suffix included - and the active file, when its first
 * line is not after the day. Anything else - another logging backend, no file appender, a policy whose archives name no
 * day ({@code FixedWindowRollingPolicy}), a period longer than a day or shorter than an hour, a date in the archive's
 * directory - is <b>not searchable</b>, with the reason: the operator's logging config is theirs, and a search that
 * guessed would answer "nothing found" for a day it never read.
 *
 * <p>Every logback type is named in this class only: a node whose logging is not logback still loads the lookup, and
 * {@link GuardLogSearch} turns a {@link LinkageError} here into "not searchable".
 */
final class FailedRequestsLog {

	/** The logger {@code RequestLogger} writes the failed-requests lines to. */
	static final String LOGGER = "frontcache.failed-requests";

	/** The most periods of one day the archives are looked up for: 24 hours, and 25 on the day a clock goes back. */
	private static final int MAX_PERIODS = 25;

	/** One file to scan. */
	record Source(File file, boolean active) {
	}

	/** The files of a day, oldest first, or why there are none to read. */
	record Located(List<Source> files, String reason) {

		static Located notSearchable(String reason) {
			return new Located(List.of(), reason);
		}
	}

	private FailedRequestsLog() {
	}

	/** The day's files as the node's own logging writes them. */
	static Located locate(LocalDate day) {
		ILoggerFactory factory = LoggerFactory.getILoggerFactory();
		if (!(factory instanceof LoggerContext context))
			return Located.notSearchable("the node's logging is not logback (" + factory.getClass().getName() + ")");
		Logger logger = context.exists(LOGGER);
		if (null == logger)
			return Located.notSearchable("no logger " + LOGGER + " in the node's logging config");
		return locate(logger, day);
	}

	/** The day's files of this logger's file appender - for tests, with a logger of their own context. */
	static Located locate(Logger logger, LocalDate day) {
		FileAppender<ILoggingEvent> appender = fileAppender(logger.iteratorForAppenders(), 0);
		if (null == appender)
			return Located.notSearchable("the logger " + LOGGER + " has no file appender of its own");

		// the configured file - getFile() of a rolling appender without one is the current period's archive name, which
		// the pattern below finds anyway
		String configured = appender.rawFileProperty();
		File active = (null != configured) ? new File(configured) : null;
		if (!(appender instanceof RollingFileAppender<ILoggingEvent> rolling)) {
			// one file, every day in it - read when it holds the day
			List<Source> files = new ArrayList<>();
			if (null != active && active.isFile() && !startsAfter(active, day.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant()))
				files.add(new Source(active, true));
			return new Located(files, null);
		}

		RollingPolicy policy = rolling.getRollingPolicy();
		if (!(policy instanceof TimeBasedRollingPolicy<?> timeBased))
			return Located.notSearchable("the appender rolls by " + ((null == policy) ? "no policy" : policy.getClass().getSimpleName())
					+ ", whose archives name no day");
		String pattern = timeBased.getFileNamePattern();
		if (null == pattern)
			return Located.notSearchable("the appender's rolling policy has no file name pattern");

		File patternFile = new File(pattern);
		File directory = patternFile.getAbsoluteFile().getParentFile();
		if (null == directory || -1 < directory.getPath().indexOf('%'))
			return Located.notSearchable("the archives' directory has a date in it (" + pattern + ") - only a date in the file name is searched");

		FileNamePattern names = new FileNamePattern(patternFile.getName(), rolling.getContext());
		DateTokenConverter<Object> date = names.getPrimaryDateTokenConverter();
		if (null == date)
			return Located.notSearchable("the archives' name has no date (" + pattern + ")");
		ZoneId zone = (null != date.getZoneId()) ? date.getZoneId() : ZoneId.systemDefault();
		RollingCalendar calendar = new RollingCalendar(date.getDatePattern(), TimeZone.getTimeZone(zone), Locale.getDefault());
		PeriodicityType period = calendar.getPeriodicityType();
		if (PeriodicityType.TOP_OF_DAY != period && PeriodicityType.HALF_DAY != period && PeriodicityType.TOP_OF_HOUR != period)
			return Located.notSearchable("the archives roll " + describe(period) + " (" + date.getDatePattern()
					+ ") - only a day, half a day or an hour is searched");

		Instant start = day.atStartOfDay(zone).toInstant();
		Instant end = day.plusDays(1).atStartOfDay(zone).toInstant();
		Set<Pattern> archiveNames = new LinkedHashSet<>();
		for (Instant t = start; t.isBefore(end) && archiveNames.size() < MAX_PERIODS; t = calendar.getNextTriggeringDate(t))
			archiveNames.add(Pattern.compile(names.toRegexForFixedDate(t)));

		List<File> archives = new ArrayList<>();
		File[] candidates = directory.listFiles();
		if (null != candidates)
			for (File candidate : candidates)
				if (candidate.isFile() && !candidate.getAbsoluteFile().equals((null != active) ? active.getAbsoluteFile() : null)
						&& matchesAny(archiveNames, candidate.getName()))
					archives.add(candidate);
		archives.sort(Comparator.comparingLong(File::lastModified).thenComparing(File::getName));

		List<Source> files = new ArrayList<>();
		for (File archive : archives)
			files.add(new Source(archive, false));
		if (null != active && active.isFile() && !startsAfter(active, end))
			files.add(new Source(active, true));
		return new Located(files, null);
	}

	/** The logger's first file appender, looked for through wrappers ({@code AsyncAppender}) a few levels deep. */
	@SuppressWarnings("unchecked")
	private static FileAppender<ILoggingEvent> fileAppender(Iterator<Appender<ILoggingEvent>> appenders, int depth) {
		while (appenders.hasNext()) {
			Appender<ILoggingEvent> appender = appenders.next();
			if (appender instanceof FileAppender<ILoggingEvent> file)
				return file;
			if (depth < 3 && appender instanceof AppenderAttachable<?> wrapper) {
				FileAppender<ILoggingEvent> inner = fileAppender(((AppenderAttachable<ILoggingEvent>) wrapper).iteratorForAppenders(), depth + 1);
				if (null != inner)
					return inner;
			}
		}
		return null;
	}

	private static boolean matchesAny(Set<Pattern> patterns, String name) {
		for (Pattern pattern : patterns)
			if (pattern.matcher(name).matches())
				return true;
		return false;
	}

	/**
	 * Whether a log file's first line is at or after {@code end} - then it holds nothing of the day before. The active
	 * file is rolled at the first line after its period ends, so after a quiet midnight it still holds yesterday's tail:
	 * its first line, not today's date, says which days it has. An empty file or a first line that is not a log line
	 * reads as "not after" - read rather than skipped.
	 */
	static boolean startsAfter(File file, Instant end) {
		try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
			char[] head = new char[64];
			int read = reader.read(head);
			if (read <= 0)
				return true; // empty: nothing of any day
			String first = new String(head, 0, read);
			int space = first.indexOf(' ');
			long time = GuardLogSearch.parseTime((-1 < space) ? first.substring(0, space) : first);
			return 0 != time && time >= end.toEpochMilli();
		} catch (IOException e) {
			return false;
		}
	}

	private static String describe(PeriodicityType period) {
		return switch (period) {
			case TOP_OF_WEEK -> "weekly";
			case TOP_OF_MONTH -> "monthly";
			case TOP_OF_MINUTE -> "every minute";
			case TOP_OF_SECOND -> "every second";
			case TOP_OF_MILLISECOND -> "every millisecond";
			default -> "on no period logback recognizes";
		};
	}
}
