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
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.frontcache.FCConfig;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * {@code guard-lookup}'s {@code day=} (2.17.0, L4): the failed-requests lines of a request id, found by their second
 * column and parsed back into journal entries with no more than the journal keeps - read within a budget of bytes, time
 * and matches, each stop said. Where the files are is {@code FailedRequestsLogTest}'s; that the parser reads what
 * {@code RequestLogger} writes is {@code RequestLoggerParsedBackTest}'s.
 */
public class GuardLogSearchTest {

	private static final String ID = "8e1c4b0a-0b9e-4a5f-9f3e-1c2d3e4f5a6b";
	private static final String OTHER = "55ba8287-cedd-43b6-ae47-357292664cb3";
	private static final LocalDate DAY = LocalDate.of(2026, 12, 18);
	private static final long FAR = Long.MAX_VALUE / 4;

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private static String guardLine(String time, String id, String reason, int status) {
		return time + " " + id + " www.example.com GET error toplevel direct rejected 0 -1"
				+ " \"www.example.com/en/coins.htm?token=s3cret\" \"203.0.113.7\" front-cache-local-1 guest \"default\""
				+ " \"Mozilla/5.0 (Windows NT 10.0)\" \"" + reason + "\" " + status + " \"customer\" \"-\"";
	}

	private static String guardLine(String id) {
		return guardLine("2026-12-18T14:03:12,118-0600", id, "listed", 403);
	}

	private File file(String name, String... lines) throws IOException {
		File file = new File(folder.getRoot(), name);
		byte[] body = (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8);
		try (OutputStream out = new FileOutputStream(file)) {
			if (name.endsWith(".gz")) {
				try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
					gz.write(body);
				}
			} else if (name.endsWith(".zip")) {
				try (ZipOutputStream zip = new ZipOutputStream(out)) {
					zip.putNextEntry(new ZipEntry(name.substring(0, name.length() - ".zip".length())));
					zip.write(body);
					zip.closeEntry();
				}
			} else
				out.write(body);
		}
		return file;
	}

	private static List<FailedRequestsLog.Source> sources(File... files) {
		List<FailedRequestsLog.Source> sources = new ArrayList<>();
		for (File file : files)
			sources.add(new FailedRequestsLog.Source(file, false));
		return sources;
	}

	private static GuardLogSearch.Result scan(long limit, File... files) {
		return GuardLogSearch.scan(DAY, ID, sources(files), limit, System.nanoTime() + FAR);
	}

	@Test
	public void aGuardLineIsParsedBackWithWhatTheJournalKeeps() {
		GuardJournalEntry entry = GuardLogSearch.parse(guardLine(ID));

		assertEquals(GuardJournalEntry.ANSWER, entry.kind());
		assertEquals(ID, entry.requestId());
		assertEquals(GuardLogSearch.parseTime("2026-12-18T14:03:12,118-0600"), entry.time());
		assertEquals(1797624192118L, entry.time());
		assertEquals("toplevel", entry.requestType());
		assertEquals("GET", entry.method());
		assertEquals("www.example.com", entry.host());
		assertEquals("the path without its query", "/en/coins.htm", entry.path());
		assertEquals("203.0.113.7", entry.address());
		assertEquals("listed", entry.rule());
		assertEquals("rejected", entry.disposition());
		assertEquals(403, entry.status());
		assertEquals("guest", entry.clientType());
		assertEquals("default", entry.clientTypeRule());
		assertEquals("customer", entry.visitorType());
		assertEquals("Mozilla/5.0 (Windows NT 10.0)", entry.userAgent());
		assertNull("'-' is no fingerprint", entry.tlsFingerprint());
		assertFalse("the log does not say whether the page was shown", entry.page());
		assertFalse(entry.toString().contains("s3cret"));
	}

	@Test
	public void theReasonsAddressAndScoresAreNotTheRuleAndTheResolvedAddressWins() {
		GuardJournalEntry trap = GuardLogSearch.parse(guardLine("2026-12-18T14:03:12,118-0600", ID,
				"honeypot#198.51.100.9#score:abuse=12", 404));
		assertEquals("honeypot", trap.rule());
		assertEquals("the address the rules used, not the header's", "198.51.100.9", trap.address());

		GuardJournalEntry v6 = GuardLogSearch.parse(guardLine("2026-12-18T14:03:12,118-0600", ID, "rate#2001:db8::1", 429));
		assertEquals("rate", v6.rule());
		assertEquals("2001:db8::1", v6.address());
	}

	@Test
	public void aDryRunAFallbackAndAnOlderLineAreReadToo() {
		GuardJournalEntry dryRun = GuardLogSearch.parse("2026-12-18T14:03:12,118-0600 " + ID
				+ " www.example.com GET error toplevel direct dry-run 2000 -1 \"https://www.example.com/a?b=c\" \"203.0.113.7\""
				+ " fc-1 bot \"bingbot\" \"Mozilla/5.0 (compatible; bingbot/2.0)\" \"slow-lane:dry-run\" 0 \"bot\" \"t13d_x_y\"");
		assertEquals(GuardJournalEntry.DRY_RUN, dryRun.kind());
		assertEquals("slow-lane", dryRun.rule());
		assertEquals("the hold it would have applied", 2000, dryRun.heldMillis());
		assertEquals("www.example.com", dryRun.host());
		assertEquals("/a", dryRun.path());
		assertEquals("t13d_x_y", dryRun.tlsFingerprint());

		GuardJournalEntry fallback = GuardLogSearch.parse("2026-12-18T14:03:12,118-0600 " + ID
				+ " www.example.com GET error include cacheable dynamic 1000 -1 \"http://www.example.com:8080/fc/footer.htm\""
				+ " \"203.0.113.7\" fc-1 guest \"default\" \"curl/8.4.0\" \"timeout\" \"guest\" \"-\"");
		assertEquals(GuardJournalEntry.FAILED, fallback.kind());
		assertNull(fallback.rule());
		assertEquals("timeout", fallback.outcome());
		assertEquals("dynamic", fallback.disposition());
		assertEquals(0, fallback.status());
		assertEquals(0, fallback.heldMillis());
		assertEquals("include", fallback.requestType());
		assertEquals("www.example.com:8080", fallback.host());
		assertEquals("guest", fallback.visitorType());

		GuardJournalEntry older = GuardLogSearch.parse("2026-09-21T09:14:02,118-0600 " + ID
				+ " www.example.com GET error toplevel direct redirected 0 -1 \"www.example.com/\" \"203.0.113.7\""
				+ " fc-1 guest \"default\" \"curl/8.4.0\" \"ip-access\" 301");
		assertEquals("ip-access", older.rule());
		assertEquals(301, older.status());
		assertNull("2.12.0 wrote no visitor type", older.visitorType());
	}

	@Test
	public void aQuoteInTheUserAgentMisplacesNothingAndANonLineIsNull() {
		GuardJournalEntry entry = GuardLogSearch.parse("2026-12-18T14:03:12,118-0600 " + ID
				+ " www.example.com GET error toplevel direct rejected 0 -1 \"www.example.com/x\" \"203.0.113.7\""
				+ " fc-1 guest \"default\" \"Evil\" \"agent\" \"listed\" 403 \"guest\" \"-\"");
		assertEquals("Evil\" \"agent", entry.userAgent());
		assertEquals("listed", entry.rule());
		assertEquals(403, entry.status());

		assertNull(GuardLogSearch.parse("not a log line"));
		GuardJournalEntry truncated = GuardLogSearch.parse("2026-12-18T14:03:12,118-0600 " + ID
				+ " www.example.com GET error toplevel direct rejected 0 -1 \"www.example.com/x");
		assertEquals("a line cut short keeps its head", ID, truncated.requestId());
		assertEquals("rejected", truncated.disposition());
		assertNull(truncated.path());
	}

	@Test
	public void theIdIsTheSecondColumnNeverASubstring() throws Exception {
		File log = file("failed.log",
				guardLine(OTHER),
				"2026-12-18T14:03:12,118-0600 " + OTHER + " www.example.com GET error toplevel direct rejected 0 -1 \"www.example.com/?id="
						+ ID + "\" \"203.0.113.7\" fc-1 guest \"default\" \"" + ID + "\" \"listed\" 403 \"guest\" \"-\"",
				guardLine(ID + "x"),
				guardLine(ID));

		GuardLogSearch.Result result = scan(1 << 20, log);
		assertEquals(GuardLogSearch.SEARCHED, result.state());
		assertEquals(1, result.entries().size());
		assertEquals(ID, result.entries().get(0).requestId());
		assertNull(result.stopped());
		assertTrue(result.files().get(0).complete());
		assertEquals(log.length(), result.scanned());
	}

	@Test
	public void archivesAreReadThroughTheirCompressionNewestFirst() throws Exception {
		File zip = file("failed-2026-12-18.log.zip", guardLine("2026-12-18T09:00:00,000-0600", ID, "a", 403));
		File gz = file("failed-2026-12-18.1.log.gz", guardLine("2026-12-18T10:00:00,000-0600", ID, "b", 403));
		File plain = file("failed.log", "", guardLine("2026-12-18T11:00:00,000-0600", ID, "c", 403) + "\r");
		File xz = file("failed-2026-12-18.2.log.xz", "whatever");

		GuardLogSearch.Result result = scan(1 << 20, zip, gz, plain, xz);
		assertEquals(3, result.entries().size());
		assertEquals("c", result.entries().get(0).rule());
		assertEquals("b", result.entries().get(1).rule());
		assertEquals("a", result.entries().get(2).rule());
		assertTrue(result.files().get(0).compressed());
		assertTrue(result.files().get(0).scanned() > zip.length() / 2);
		assertTrue(result.files().get(1).complete());
		assertEquals("an .xz archive is not read", result.files().get(3).error());
		assertFalse(result.files().get(3).complete());
	}

	@Test
	public void theReadBudgetStopsTheSearchAndSaysSo() throws Exception {
		String line = guardLine(OTHER);
		List<String> lines = new ArrayList<>();
		for (int i = 0; i < 100; i++)
			lines.add(line);
		File first = file("failed-1.log", lines.toArray(new String[0]));
		File second = file("failed-2.log", guardLine(ID));

		GuardLogSearch.Result result = scan(4096, first, second);
		assertEquals(GuardLogSearch.STOPPED_LIMIT, result.stopped());
		assertEquals(4096, result.scanned());
		assertEquals(4096, result.limit());
		assertFalse(result.files().get(0).complete());
		assertEquals("the file after the stop is named, not read", 0, result.files().get(1).scanned());
		assertTrue("nothing found in a search that stopped", result.entries().isEmpty());

		File exact = file("failed-3.log", guardLine(ID));
		GuardLogSearch.Result fits = scan(exact.length(), exact);
		assertNull("a budget ending at the file's end is no stop", fits.stopped());
		assertTrue(fits.files().get(0).complete());
		assertEquals(1, fits.entries().size());
	}

	@Test
	public void theTimeLimitAndTheMatchCapStopItToo() throws Exception {
		File log = file("failed.log", guardLine(ID));
		GuardLogSearch.Result late = GuardLogSearch.scan(DAY, ID, sources(log), 1 << 20, System.nanoTime() - 1);
		assertEquals(GuardLogSearch.STOPPED_TIME, late.stopped());
		assertEquals(0, late.scanned());

		List<String> lines = new ArrayList<>();
		for (int i = 0; i < GuardLogSearch.MAX_MATCHES + 5; i++)
			lines.add(guardLine(ID));
		GuardLogSearch.Result many = scan(1 << 20, file("many.log", lines.toArray(new String[0])));
		assertEquals(GuardLogSearch.STOPPED_MATCHES, many.stopped());
		assertEquals(GuardLogSearch.MAX_MATCHES, many.entries().size());
	}

	@Test
	public void aLineLongerThanItsBufferIsStillFoundAndBounded() throws Exception {
		String agent = "A".repeat(GuardLogSearch.MAX_LINE * 2);
		File log = file("failed.log", "2026-12-18T14:03:12,118-0600 " + ID
				+ " www.example.com GET error toplevel direct rejected 0 -1 \"www.example.com/x\" \"203.0.113.7\""
				+ " fc-1 guest \"default\" \"" + agent + "\" \"listed\" 403 \"guest\" \"-\"", guardLine(ID));

		GuardLogSearch.Result result = scan(1 << 20, log);
		assertEquals(2, result.entries().size());
		assertTrue(result.files().get(0).complete());
	}

	@Test
	public void aSecondSearchIsBusyAndAZeroBudgetIsOff() {
		assertTrue(GuardLogSearch.running.compareAndSet(false, true));
		try {
			GuardLogSearch.Result busy = GuardLogSearch.search(ID, DAY);
			assertEquals(GuardLogSearch.BUSY, busy.state());
			assertEquals(DAY.toString(), busy.day());
			assertTrue(busy.entries().isEmpty());
		} finally {
			GuardLogSearch.running.set(false);
		}

		FCConfig.setProperty(GuardLogSearch.LOG_SCAN_MIB_PROPERTY, "0");
		try {
			GuardLogSearch.Result off = GuardLogSearch.search(ID, DAY);
			assertEquals(GuardLogSearch.NOT_SEARCHABLE, off.state());
			assertNotNull(off.reason());
			assertTrue(off.reason(), off.reason().contains(GuardLogSearch.LOG_SCAN_MIB_PROPERTY));
		} finally {
			FCConfig.setProperty(GuardLogSearch.LOG_SCAN_MIB_PROPERTY, Integer.toString(GuardLogSearch.DEFAULT_LOG_SCAN_MIB));
		}
		assertFalse("a search releases the flag", GuardLogSearch.running.get());
	}
}
