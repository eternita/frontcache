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

import java.io.BufferedInputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipInputStream;

import org.frontcache.FCConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * {@code guard-lookup?request-id=<id>&day=<yyyy-MM-dd>} (2.17.0, phase L4 of the address-dossier design): the
 * failed-requests log of that day, searched on the node for the id - for a ticket older than the {@link GuardJournal}
 * reaches. Where the files are is {@link FailedRequestsLog}'s - the node's logging config, never a parameter.
 *
 * <p><b>Bounded</b>, because it reads up to hundreds of MiB on the management path: one search at a time per node (a
 * second answers {@link #BUSY}), at most {@value #LOG_SCAN_MIB_PROPERTY} MiB read (uncompressed - what is scanned;
 * {@value #DEFAULT_LOG_SCAN_MIB} by default, {@code 0} - off), stopped at {@value #TIME_LIMIT_MILLIS} ms, at most
 * {@value #MAX_MATCHES} lines. A search that stopped early says why ({@link Result#stopped()}) and how far it read: "not
 * found" in a search that stopped is not "not refused".
 *
 * <p><b>The id is the line's second column, compared byte for byte</b> - never a substring of the line: a URL or a user
 * agent carrying someone else's id must not make that line theirs. Each line found is parsed back into a
 * {@link GuardJournalEntry} ({@link #parse}) with what the journal would keep: the path without its query, the user
 * agent cut to {@link GuardJournal#MAX_USER_AGENT} characters - a viewer's console shows it, and the log keeps the whole
 * line for whoever has the shell.
 */
public final class GuardLogSearch {

	private static final Logger logger = LoggerFactory.getLogger(GuardLogSearch.class);

	public static final String LOG_SCAN_MIB_PROPERTY = "front-cache.guard-rules.journal.log-scan-mib";
	public static final int DEFAULT_LOG_SCAN_MIB = 512;
	public static final int MAX_LOG_SCAN_MIB = 16384;

	/** The most lines one search answers. */
	public static final int MAX_MATCHES = 50;
	/** How long one search may read. */
	public static final long TIME_LIMIT_MILLIS = 10_000;

	/** {@link Result#state()}: the day's files were read (possibly none - {@link Result#files()} says). */
	public static final String SEARCHED = "searched";
	/** {@link Result#state()}: another search was running - nothing read; ask again. */
	public static final String BUSY = "busy";
	/** {@link Result#state()}: the node's logging config says nothing a search can rely on - {@link Result#reason()}. */
	public static final String NOT_SEARCHABLE = "not-searchable";

	/** {@link Result#stopped()}: the read budget ran out. */
	public static final String STOPPED_LIMIT = "limit";
	/** {@link Result#stopped()}: the time limit ran out. */
	public static final String STOPPED_TIME = "time";
	/** {@link Result#stopped()}: {@link #MAX_MATCHES} lines were found. */
	public static final String STOPPED_MATCHES = "matches";

	/** The longest line kept for parsing; the rest of a longer one is read and dropped. */
	static final int MAX_LINE = 32 * 1024;

	/**
	 * One file the search read, or meant to.
	 *
	 * @param name       the file's name, without its directory
	 * @param size       its size on disk
	 * @param compressed whether it is a {@code .zip} / {@code .gz} archive
	 * @param active     whether it is the file being written now
	 * @param scanned    the bytes read from it - uncompressed
	 * @param complete   whether it was read to its end
	 * @param error      why it could not be read, or null
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public record LogFile(String name, long size, boolean compressed, boolean active, long scanned, boolean complete,
			String error) {
	}

	/**
	 * What {@code day=} found - on the wire as {@code GuardLookupActionResponse.log}.
	 *
	 * @param day     the day asked, {@code yyyy-MM-dd}, in the archives' time zone
	 * @param state   {@link #SEARCHED}, {@link #BUSY} or {@link #NOT_SEARCHABLE}
	 * @param reason  why not searchable, or null
	 * @param files   the files of the day, oldest first - empty when the node has none for it
	 * @param scanned the bytes read, uncompressed
	 * @param limit   the bytes a search may read
	 * @param stopped why the search stopped before the last file's end ({@link #STOPPED_LIMIT}, {@link #STOPPED_TIME},
	 *                {@link #STOPPED_MATCHES}), or null - read to the end
	 * @param entries the lines of the id, newest first, parsed ({@link #parse})
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public record Result(String day, String state, String reason, List<LogFile> files, long scanned, long limit,
			String stopped, List<GuardJournalEntry> entries) {

		static Result notSearchable(LocalDate day, String reason) {
			return new Result(day.toString(), NOT_SEARCHABLE, reason, List.of(), 0, 0, null, List.of());
		}
	}

	/** Whether a search is running - package-private for the test of {@link #BUSY}. */
	static final AtomicBoolean running = new AtomicBoolean();

	private GuardLogSearch() {
	}

	/** The day's failed-requests log searched for a request id - the caller checked its shape. */
	public static Result search(String requestId, LocalDate day) {
		long limit = limitBytes();
		if (0 == limit)
			return Result.notSearchable(day, LOG_SCAN_MIB_PROPERTY + " = 0 - switched off on this node");
		if (!running.compareAndSet(false, true))
			return new Result(day.toString(), BUSY, "another log search is running on this node", List.of(), 0, limit,
					null, List.of());
		try {
			FailedRequestsLog.Located located;
			try {
				located = FailedRequestsLog.locate(day);
			} catch (LinkageError e) {
				return Result.notSearchable(day, "the node's logging is not logback");
			} catch (RuntimeException e) {
				logger.warn("The failed-requests log of {} could not be located: {}", day, e.toString());
				return Result.notSearchable(day, "the node's logging config could not be read: " + e.getClass().getSimpleName());
			}
			if (null != located.reason())
				return Result.notSearchable(day, located.reason());
			return scan(day, requestId, located.files(), limit, System.nanoTime() + TIME_LIMIT_MILLIS * 1_000_000L);
		} finally {
			running.set(false);
		}
	}

	private static long limitBytes() {
		String value = FCConfig.getProperty(LOG_SCAN_MIB_PROPERTY, Integer.toString(DEFAULT_LOG_SCAN_MIB));
		long mib = DEFAULT_LOG_SCAN_MIB;
		try {
			mib = Long.parseLong(value.trim());
			if (0 > mib || mib > MAX_LOG_SCAN_MIB) {
				logger.warn("{} = {} is outside 0-{} - using {}", LOG_SCAN_MIB_PROPERTY, value, MAX_LOG_SCAN_MIB, DEFAULT_LOG_SCAN_MIB);
				mib = DEFAULT_LOG_SCAN_MIB;
			}
		} catch (NumberFormatException e) {
			logger.warn("{} = {} is not a number - using {}", LOG_SCAN_MIB_PROPERTY, value, DEFAULT_LOG_SCAN_MIB);
		}
		return mib * 1024 * 1024;
	}

	/** The scan proper, over files already located - the tests' way in. */
	static Result scan(LocalDate day, String requestId, List<FailedRequestsLog.Source> sources, long limit, long deadlineNanos) {
		Scanner scanner = new Scanner(requestId.getBytes(StandardCharsets.US_ASCII), limit, deadlineNanos);
		List<LogFile> files = new ArrayList<>();
		for (FailedRequestsLog.Source source : sources) {
			String name = source.file().getName();
			boolean compressed = name.endsWith(".zip") || name.endsWith(".gz");
			long size = source.file().length();
			if (null != scanner.stopped) {
				files.add(new LogFile(name, size, compressed, source.active(), 0, false, null));
				continue;
			}
			if (name.endsWith(".xz")) {
				files.add(new LogFile(name, size, true, source.active(), 0, false, "an .xz archive is not read"));
				continue;
			}
			long before = scanner.scanned;
			String error = null;
			boolean complete;
			try (InputStream in = open(source)) {
				complete = scanner.scan(in);
			} catch (IOException | RuntimeException e) {
				complete = false;
				error = e.getClass().getSimpleName();
			}
			files.add(new LogFile(name, size, compressed, source.active(), scanner.scanned - before, complete, error));
		}
		List<GuardJournalEntry> entries = new ArrayList<>();
		for (String line : scanner.matches) {
			GuardJournalEntry entry = parse(line);
			if (null != entry)
				entries.add(entry);
		}
		entries.sort(Comparator.comparingLong(GuardJournalEntry::time).reversed());
		return new Result(day.toString(), SEARCHED, null, files, scanner.scanned, limit, scanner.stopped, entries);
	}

	private static InputStream open(FailedRequestsLog.Source source) throws IOException {
		String name = source.file().getName();
		InputStream file = new BufferedInputStream(new FileInputStream(source.file()), 64 * 1024);
		try {
			if (name.endsWith(".gz"))
				return new GZIPInputStream(file, 64 * 1024);
			if (name.endsWith(".zip")) {
				ZipInputStream zip = new ZipInputStream(file);
				if (null == zip.getNextEntry())
					throw new IOException("an empty archive");
				return new ZipEntries(zip);
			}
			return file;
		} catch (IOException | RuntimeException e) {
			file.close();
			throw e;
		}
	}

	/** Every entry of a zip, read as one stream - logback writes one, but a hand-made archive may hold more. */
	private static final class ZipEntries extends InputStream {

		private final ZipInputStream zip;

		ZipEntries(ZipInputStream zip) {
			this.zip = zip;
		}

		@Override
		public int read() throws IOException {
			byte[] one = new byte[1];
			return (-1 == read(one, 0, 1)) ? -1 : (one[0] & 0xff);
		}

		@Override
		public int read(byte[] buffer, int offset, int length) throws IOException {
			while (true) {
				int read = zip.read(buffer, offset, length);
				if (-1 != read)
					return read;
				if (null == zip.getNextEntry())
					return -1;
			}
		}

		@Override
		public void close() throws IOException {
			zip.close();
		}
	}

	/** Reads lines as bytes and keeps the ones whose second column is the id. */
	private static final class Scanner {

		private final byte[] id;
		private final long limit;
		private final long deadlineNanos;
		private final byte[] buffer = new byte[64 * 1024];
		private final byte[] line = new byte[MAX_LINE];
		private int length;
		final List<String> matches = new ArrayList<>();
		long scanned;
		String stopped;

		Scanner(byte[] id, long limit, long deadlineNanos) {
			this.id = id;
			this.limit = limit;
			this.deadlineNanos = deadlineNanos;
		}

		/** @return whether the stream was read to its end */
		boolean scan(InputStream in) throws IOException {
			length = 0;
			while (null == stopped) {
				if (scanned >= limit) {
					if (-1 == in.read()) { // the budget ending exactly at the file's end is the end, not a stop
						line();
						return true;
					}
					stopped = STOPPED_LIMIT;
					return false;
				}
				if (System.nanoTime() - deadlineNanos > 0) {
					stopped = STOPPED_TIME;
					return false;
				}
				int read = in.read(buffer, 0, (int) Math.min(buffer.length, limit - scanned));
				if (-1 == read) {
					line(); // a last line without its line break - the appender may be writing it
					return true;
				}
				scanned += read;
				for (int i = 0; i < read && null == stopped; i++) {
					byte b = buffer[i];
					if ('\n' == b)
						line();
					else if (length < MAX_LINE)
						line[length++] = b;
					else
						length = MAX_LINE; // kept to its first MAX_LINE bytes
				}
			}
			return false;
		}

		private void line() {
			int end = length;
			length = 0;
			if (0 < end && '\r' == line[end - 1])
				end--;
			int space = -1;
			for (int i = 0; i < Math.min(end, 64); i++)
				if (' ' == line[i]) {
					space = i;
					break;
				}
			int from = space + 1;
			if (0 > space || end <= from + id.length || ' ' != line[from + id.length])
				return;
			for (int i = 0; i < id.length; i++)
				if (line[from + i] != id[i])
					return;
			if (matches.size() >= MAX_MATCHES) {
				stopped = STOPPED_MATCHES;
				return;
			}
			matches.add(new String(line, 0, end, StandardCharsets.UTF_8));
		}
	}

	/** {@code RequestLogger}'s timestamp - {@code 2026-12-18T14:03:12,118-0600}. */
	private static final DateTimeFormatter LOG_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss,SSSZ");

	/** @return a log line's time as millis, 0 when it is not one */
	static long parseTime(String text) {
		try {
			return OffsetDateTime.parse(text, LOG_TIME).toInstant().toEpochMilli();
		} catch (DateTimeParseException e) {
			return 0;
		}
	}

	/**
	 * The columns after the ten unquoted ones: {@code "url" "client-ip" frontcache-id client-type "client-type-rule"
	 * "user-agent" "reason" [status] ["visitor-type"] ["tls-fingerprint"]} - a guard line and a failed plugin-served line
	 * have the status, a fallback line has none, and a line older than 2.13.0 / 2.16.0 lacks the last two. The URL and
	 * the user agent are written unescaped, so both are matched lazily and the tail strictly: a quote in a user agent can
	 * only misplace the columns of its own line.
	 */
	private static final Pattern TAIL = Pattern.compile(
			"\"(.*?)\" \"([^\"]*)\" (\\S+) (\\S+) \"([^\"]*)\" \"(.*?)\" \"([^\"]*)\"(?: (\\d+))?(?: \"([^\"]*)\")?(?: \"([^\"]*)\")?");

	private static final Pattern SCHEME = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*://");

	/**
	 * A failed-requests line as a {@link GuardJournalEntry}, by {@code RequestLogger}'s columns. {@code kind}: an
	 * {@link GuardJournalEntry#ANSWER} for a guard answer (rejected / redirected / challenged), a
	 * {@link GuardJournalEntry#DRY_RUN} for a dry-run match, {@link GuardJournalEntry#FAILED} for every other line (a
	 * fallback, a failed plugin-served answer) - its {@code outcome} the failure's reason, its {@code disposition} the
	 * log's is-cached column. {@code rule} is the reason's rule name, without the {@code #<address>} and
	 * {@code #score:} a trap, a rate rule or a score rule add. {@code address} is that resolved {@code #<address>} when
	 * the reason names one, else the client-IP column (the header-derived address the log has always written).
	 * {@code page}, {@code provider} and {@code guard} are not in the log: false and null.
	 *
	 * @return the entry, or null when the line has not the ten leading columns of one
	 */
	public static GuardJournalEntry parse(String line) {
		String[] head = new String[10];
		int at = 0;
		for (int i = 0; i < head.length; i++) {
			int space = line.indexOf(' ', at);
			if (-1 == space)
				return null;
			head[i] = line.substring(at, space);
			at = space + 1;
		}
		String disposition = head[7];
		String kind = switch (disposition) {
			case "rejected", "redirected", "challenged" -> GuardJournalEntry.ANSWER;
			case "dry-run" -> GuardJournalEntry.DRY_RUN;
			default -> GuardJournalEntry.FAILED;
		};
		long held = GuardJournalEntry.FAILED.equals(kind) ? 0 : number(head[8]);

		String url = null, clientIp = null, clientType = null, clientTypeRule = null, userAgent = null, reason = null;
		String visitorType = null, tls = null;
		int status = 0;
		Matcher tail = TAIL.matcher(line.substring(at));
		if (tail.matches()) {
			url = tail.group(1);
			clientIp = dash(tail.group(2));
			clientType = dash(tail.group(4));
			clientTypeRule = dash(tail.group(5));
			userAgent = dash(tail.group(6));
			reason = tail.group(7);
			status = (null != tail.group(8)) ? (int) number(tail.group(8)) : 0;
			visitorType = dash(tail.group(9));
			tls = dash(tail.group(10));
		}

		String rule = null;
		String outcome = null;
		String address = clientIp;
		if (null != reason) {
			String[] parts = reason.split("#");
			for (int i = 1; i < parts.length; i++)
				if (!parts[i].startsWith("score:") && !parts[i].isEmpty())
					address = parts[i];
			if (GuardJournalEntry.FAILED.equals(kind))
				outcome = reason;
			else
				rule = GuardJournalEntry.DRY_RUN.equals(kind) && parts[0].endsWith(":dry-run")
						? parts[0].substring(0, parts[0].length() - ":dry-run".length())
						: parts[0];
		}

		String host = head[2];
		String path = null;
		if (null != url) {
			String rest = SCHEME.matcher(url).replaceFirst("");
			int slash = rest.indexOf('/');
			int query = rest.indexOf('?');
			int hostEnd = (-1 == slash) ? ((-1 == query) ? rest.length() : query) : ((-1 == query) ? slash : Math.min(slash, query));
			if (0 < hostEnd)
				host = rest.substring(0, hostEnd);
			String pathAndQuery = rest.substring(hostEnd);
			int cut = pathAndQuery.length();
			for (char c : new char[] { '?', '#' }) {
				int i = pathAndQuery.indexOf(c);
				if (-1 < i && i < cut)
					cut = i;
			}
			path = cap(pathAndQuery.substring(0, cut), GuardJournal.MAX_PATH);
			if (path.isEmpty())
				path = "/";
		}

		return new GuardJournalEntry(parseTime(head[0]), kind, head[1], head[5], address, dash(head[3]), host, path,
				rule, disposition, status, held, null, outcome, null, clientType, clientTypeRule, visitorType,
				cap(userAgent, GuardJournal.MAX_USER_AGENT), tls, false);
	}

	private static long number(String text) {
		try {
			return Long.parseLong(text);
		} catch (NumberFormatException e) {
			return 0;
		}
	}

	/** The log writes {@code -} - and {@code null}, for a value the request never had - where there is none. */
	private static String dash(String value) {
		return (null == value || "-".equals(value) || "null".equals(value) || value.isEmpty()) ? null : value;
	}

	private static String cap(String value, int max) {
		return (null == value || value.length() <= max) ? value : value.substring(0, max);
	}
}
