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

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.io.entity.EntityUtils;

/**
 * What the slow-lane e2e tests of both nodes share: a timed GET, and the request-log lines of one request, found by a
 * marker in its query string.
 */
public final class SlowLaneE2e {

	/** must match the slow-lane rules' delay:1s in both nodes' conf/guard-rules.conf */
	public static final long HOLD_MILLIS = 1000L;

	/** a request served at once arrives well inside this; a held one never does */
	public static final long AT_ONCE_MILLIS = 700L;

	/** {@code ... toplevel cacheable dynamic 1003 12 "url" ...} - the is-cached column and the runtime */
	private static final Pattern TOPLEVEL_LINE = Pattern.compile(" toplevel (?:cacheable|direct) (\\S+) (-?\\d+) -?\\d+ \"");

	private SlowLaneE2e() {
	}

	public static final class Answer {
		public final int status;
		public final String body;
		public final long elapsedMillis;

		Answer(int status, String body, long elapsedMillis) {
			this.status = status;
			this.body = body;
			this.elapsedMillis = elapsedMillis;
		}

		@Override
		public String toString() {
			return status + " in " + elapsedMillis + " ms";
		}
	}

	/** One request-log line of a top-level request. */
	public static final class Line {
		public final String text;
		public final String isCached;  // from-cache | dynamic | ...
		public final long runtimeMillis;

		Line(String text, String isCached, long runtimeMillis) {
			this.text = text;
			this.isCached = isCached;
			this.runtimeMillis = runtimeMillis;
		}

		@Override
		public String toString() {
			return text;
		}
	}

	public static Answer get(String url) throws Exception
	{
		CloseableHttpClient client = HttpClients.createDefault();
		try {
			long start = System.nanoTime();
			ClassicHttpResponse response = client.execute(new HttpGet(url));
			try {
				String body = EntityUtils.toString(response.getEntity());
				return new Answer(response.getCode(), body, (System.nanoTime() - start) / 1_000_000L);
			} finally {
				response.close();
			}
		} finally {
			client.close();
		}
	}

	/**
	 * The top-level request-log lines carrying {@code marker}, once {@code expected} of them are there - and a moment
	 * later, so a line written twice would be seen (the log is written by an async appender).
	 */
	public static List<Line> toplevelLines(String home, String marker, int expected) throws Exception
	{
		String root = System.getProperty("frontcache-tests.home");
		assertNotNull("frontcache-tests.home is not set", root);
		File log = new File(root, home + "/logs/frontcache-requests.log");

		long deadline = System.currentTimeMillis() + 10_000;
		List<Line> lines = read(log, marker);
		while (lines.size() < expected)
		{
			assertTrue("expected " + expected + " request-log lines for " + marker + " in " + log + ", got " + lines,
					System.currentTimeMillis() < deadline);
			Thread.sleep(100);
			lines = read(log, marker);
		}
		Thread.sleep(500);
		return read(log, marker);
	}

	private static List<Line> read(File log, String marker) throws Exception
	{
		List<Line> lines = new ArrayList<Line>();
		if (!log.isFile())
			return lines;
		for (String text : Files.readAllLines(log.toPath(), StandardCharsets.UTF_8))
		{
			if (!text.contains(marker))
				continue;
			Matcher m = TOPLEVEL_LINE.matcher(text);
			if (m.find())
				lines.add(new Line(text, m.group(1), Long.parseLong(m.group(2))));
		}
		return lines;
	}
}
