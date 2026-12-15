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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.frontcache.core.FCHeaders;
import org.frontcache.tests.TestConfig;
import org.frontcache.tests.base.ApiKeys;
import org.frontcache.tests.base.TestsBase;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

/**
 * The TLS fingerprint (JA4) end to end on the standalone node, whose {@code frontcache.properties} reads it from
 * {@code X-JA4} and trusts {@code ::1} only, and whose {@code bots.conf} has {@code ja4-e2e} (one exact stack) and
 * {@code ja4-not-e2e} (any other stack), both scoped to the User-Agent {@code fc-e2e-ja4}.
 *
 * The e2e runs no TLS: the test is the trusted peer nginx would be when it reaches the node over {@code [::1]}, and an
 * untrusted client when it reaches it as {@code 127.0.0.1}. What is pinned: a JA4 from the trusted peer classifies; the
 * same value from an untrusted peer, a malformed value and no value at all match neither rule - negated or not; and
 * {@code get-node-stats} counts each state.
 */
public class StandaloneTlsFingerprintTests extends TestsBase {

	private static final String TRUSTED = "http://[::1]:9080/";
	private static final String UNTRUSTED = TestConfig.FRONTCACHE_STANDALONE_TEST_BASE_URI_LOOPBACK;

	private static final String PAGE = "common/debug/a.jsp";
	private static final String UA = "fc-e2e-ja4/1.0";
	private static final String CHROME = "t13d1516h2_8daaf6152771_02713d6af862";
	private static final String TLS12 = "t12d1209h2_d34a8e72043a_b39be8c56a14";

	private CloseableHttpClient client;

	@Before
	public void openClient() {
		Assume.assumeTrue("this host has no IPv6 loopback to be the trusted peer on", ipv6LoopbackReachable());
		client = HttpClients.createDefault();
	}

	@After
	public void closeClient() throws Exception {
		if (null != client)
			client.close();
	}

	@Test
	public void aTrustedProxysFingerprintClassifies() throws Exception {
		List<String> trace = trace(TRUSTED, CHROME);
		assertEquals("the deciding rule: " + trace, "ja4-e2e", column(trace, -2));
		assertEquals("bot", column(trace, -3));

		assertEquals("upper case is the same stack", "ja4-e2e", column(trace(TRUSTED, CHROME.toUpperCase()), -2));
		assertEquals("another stack: the negated rule", "ja4-not-e2e", column(trace(TRUSTED, TLS12), -2));
	}

	/** The point of trust by peer: a client reaching the node directly does not choose its fingerprint. */
	@Test
	public void anUntrustedPeersFingerprintIsDropped() throws Exception {
		List<String> trace = trace(UNTRUSTED, CHROME);
		assertEquals("neither rule - the value was dropped, and no fingerprint is no answer: " + trace, "default",
				column(trace, -2));
		assertEquals("guest", column(trace, -3));
	}

	@Test
	public void aMalformedOrMissingFingerprintMatchesNeitherRule() throws Exception {
		for (String value : new String[] { "1d8f1a3e1d8f1a3e1d8f1a3e1d8f1a3e", CHROME + "0", null })
			assertEquals(String.valueOf(value), "default", column(trace(TRUSTED, value), -2));
	}

	@Test
	public void getNodeStatsCountsTheStates() throws Exception {
		trace(TRUSTED, CHROME);
		trace(UNTRUSTED, CHROME);
		trace(TRUSTED, "not-a-ja4");

		HttpGet get = new HttpGet(UNTRUSTED + "frontcache-io?action=get-node-stats");
		get.addHeader("Authorization", "Bearer " + ApiKeys.TEST_API_KEY_LOCALHOST);
		String body;
		try (ClassicHttpResponse response = client.executeOpen(null, get, null)) {
			body = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
		}
		assertTrue(body, body.contains("\"tlsFingerprint\":{\"header\":\"X-JA4\""));
		for (String state : new String[] { "present", "untrusted", "malformed" })
		{
			java.util.regex.Matcher count = java.util.regex.Pattern.compile("\"" + state + "\":(\\d+)").matcher(body);
			assertTrue(state + " in " + body, count.find());
			assertTrue(state + " counted in " + body, 0 < Long.parseLong(count.group(1)));
		}
		assertTrue(body, body.contains("\"absent\":"));
	}

	// ---- helpers --------------------------------------------------------------------------

	private List<String> trace(String base, String ja4) throws Exception {
		HttpGet get = new HttpGet(base + PAGE);
		get.addHeader("User-Agent", UA);
		get.addHeader(FCHeaders.X_FRONTCACHE_TRACE, "true");
		if (null != ja4)
			get.addHeader("X-JA4", ja4);
		try (ClassicHttpResponse response = client.executeOpen(null, get, null)) {
			assertEquals(200, response.getCode());
			EntityUtils.consume(response.getEntity());
			Header trace = response.getFirstHeader(FCHeaders.X_FRONTCACHE_TRACE_REQUEST + ".0");
			assertNotNull("no trace header", trace);
			return split(trace.getValue());
		}
	}

	/** a column counted from the end (-1 = last: the visitor type, -2 the deciding rule, -3 the client type) */
	private static String column(List<String> columns, int fromEnd) {
		return columns.get(columns.size() + fromEnd);
	}

	private static List<String> split(String line) {
		List<String> columns = new ArrayList<String>();
		StringBuilder current = new StringBuilder();
		boolean quoted = false;
		for (char c : line.toCharArray())
		{
			if ('"' == c)
				quoted = !quoted;
			else if (' ' == c && !quoted)
			{
				columns.add(current.toString());
				current.setLength(0);
			}
			else
				current.append(c);
		}
		columns.add(current.toString());
		return columns;
	}

	private static boolean ipv6LoopbackReachable() {
		try (Socket socket = new Socket("::1", 9080)) {
			return true;
		} catch (Exception e) {
			return false;
		}
	}
}
