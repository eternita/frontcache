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
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.net.Socket;
import java.nio.charset.StandardCharsets;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.frontcache.tests.TestConfig;
import org.frontcache.tests.base.ApiKeys;
import org.frontcache.tests.base.TestsBase;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

/**
 * {@code rate: key=} (2.16.0) against a running node: {@code ratelimit-prefix-e2e} in
 * FRONTCACHE_HOME_STANDALONE/conf/guard-rules.conf counts 3 requests per 2-second slot per network - an IPv4 /24, an
 * IPv6 /64 - {@code ratelimit-header-e2e} / {@code ratelimit-cookie-e2e} per value of {@code X-Api-Key} / the
 * cookie {@code e2e_sid}, and {@code ratelimit-ja4-e2e} per TLS stack of the ones its {@code ja4:t12*} names (the
 * fingerprint read from the trusted peer, {@code X-JA4}, as from a TLS terminator).
 *
 * For the prefix rule each request comes from an address of its own: the test reaches the node over {@code [::1]}, the
 * one peer the node trusts, and names the client in {@code X-Forwarded-For}, as nginx in front of a node would. The
 * header and cookie rules are reached from one address, {@code 127.0.0.1}: each value has a budget of its own, and a
 * request without one spends the address's. What is pinned: the
 * addresses of one network share one budget (the client rotating through its /64 that a per-address counter never
 * counts twice), another network keeps its own, and the management API shows the key as written.
 */
public class StandaloneRateLimitKeyTests extends TestsBase {

	/** must match conf/guard-rules.conf on the standalone test node */
	private static final int LIMIT = 3;
	private static final long WINDOW_MILLIS = 2000L;

	private static final String TRUSTED = "http://[::1]:9080/";
	private static final String UNTRUSTED = TestConfig.FRONTCACHE_STANDALONE_TEST_BASE_URI_LOOPBACK;
	private static final String PAGE = "common/rate-prefix/a.jsp";
	private static final String HEADER_PAGE = "common/rate-header/a.jsp";
	private static final String COOKIE_PAGE = "common/rate-cookie/a.jsp";
	private static final String JA4_PAGE = "common/rate-ja4/a.jsp";

	/** TLS 1.2 stacks - the rule's ja4:t12* names them; a browser's TLS 1.3 stack it does not */
	private static final String TOOL = "t12d1209h1_d34a8e72043a_b39be8c56a14";
	private static final String OTHER_TOOL = "t12d1309h2_c8b4a66bc8a1_6e5b7b1b4c8e";
	private static final String CHROME = "t13d1516h2_8daaf6152771_02713d6af862";

	private CloseableHttpClient client;

	@Before
	public void openClient() throws Exception {
		// no automatic retries: HttpClient 5 retries a 429 after its Retry-After, which turns the refusal into a late 200
		client = HttpClients.custom().disableAutomaticRetries().build();
	}

	@After
	public void closeClient() throws Exception {
		if (null != client)
			client.close();
	}

	@Test
	public void anIpv6ClientRotatingThroughItsSixtyFourIsCountedOnce() throws Exception {
		Assume.assumeTrue("this host has no IPv6 loopback to be the trusted peer on", ipv6LoopbackReachable());
		assertNetworkIsOneClient("2001:db8:5:6::", "2001:db8:5:7::1");
	}

	@Test
	public void theAddressesOfAnIpv4TwentyFourShareOneBudget() throws Exception {
		Assume.assumeTrue("this host has no IPv6 loopback to be the trusted peer on", ipv6LoopbackReachable());
		assertNetworkIsOneClient("198.51.100.", "198.51.101.1");
	}

	@Test
	public void eachValueOfTheHeaderHasABudgetOfItsOwn() throws Exception {
		assertEachValueIsOneClient(HEADER_PAGE, "X-Api-Key");
	}

	@Test
	public void eachValueOfTheCookieHasABudgetOfItsOwn() throws Exception {
		assertEachValueIsOneClient(COOKIE_PAGE, "Cookie");
	}

	@Test
	public void aListedStackRotatingThroughAddressesIsCountedOnce() throws Exception {
		Assume.assumeTrue("this host has no IPv6 loopback to be the trusted peer on", ipv6LoopbackReachable());
		for (int attempt = 1; attempt <= 5; attempt++)
		{
			Thread.sleep(WINDOW_MILLIS + 200);

			boolean straddled = false;
			for (int i = 1; i <= LIMIT; i++)
				if (200 != fingerprinted(TRUSTED, "203.0.113." + (attempt * 10 + i), TOOL))
				{
					straddled = true;
					break;
				}
			if (straddled)
				continue;
			int next = fingerprinted(TRUSTED, "198.51.100." + attempt, TOOL);
			if (200 == next)
				continue;
			assertEquals("the stack's fourth request, from a fourth address, is over its limit", 429, next);
			assertEquals("another listed stack keeps its own budget, from the same address", 200,
					fingerprinted(TRUSTED, "198.51.100." + attempt, OTHER_TOOL));
			return;
		}
		fail("no request of one stack was refused after 5 bursts - is ratelimit-ja4-e2e loaded on the standalone node,"
				+ " does it trust ::1 and read X-JA4?");
	}

	@Test
	public void aStackTheRuleDoesNotNameAndAnUntrustedFingerprintAreNotCounted() throws Exception {
		Assume.assumeTrue("this host has no IPv6 loopback to be the trusted peer on", ipv6LoopbackReachable());
		for (int i = 0; i < 3 * LIMIT; i++)
		{
			assertEquals("a browser's stack is not the rule's to count", 200,
					fingerprinted(TRUSTED, "192.0.2.7", CHROME));
			assertEquals("a client reaching the node directly does not choose its fingerprint", 200,
					fingerprinted(UNTRUSTED, null, TOOL));
		}
	}

	@Test
	public void theRuleIsReportedWithItsKey() throws Exception {
		HttpGet get = new HttpGet(TestConfig.FRONTCACHE_STANDALONE_TEST_BASE_URI_LOOPBACK + "frontcache-io?action=get-guard-rules");
		get.addHeader("Authorization", "Bearer " + ApiKeys.TEST_API_KEY_LOCALHOST);
		try (ClassicHttpResponse response = client.executeOpen(null, get, null)) {
			assertEquals(200, response.getCode());
			String json = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
			assertTrue("the condition as written, key included:\n" + json,
					json.contains("uri~^/common/rate-prefix/ ; rate:" + LIMIT + "/2s key=prefix"));
			assertTrue("the header's name, as written:\n" + json,
					json.contains("uri~^/common/rate-header/ ; rate:" + LIMIT + "/2s key=header:X-Api-Key"));
			assertTrue("the stacks, then the key:\n" + json,
					json.contains("uri~^/common/rate-ja4/ ; ja4:t12* ; rate:" + LIMIT + "/2s key=ja4"));
		}
	}

	// ---- helpers --------------------------------------------------------------------------------------

	/**
	 * LIMIT addresses of one network pass, the next address of it is refused, an address of another network passes.
	 * Retried as StandaloneRateLimitTests is: the window is a slot on a fixed grid, and a burst straddling a boundary
	 * can only pass when it should fail - never the reverse.
	 */
	private void assertNetworkIsOneClient(String network, String elsewhere) throws Exception
	{
		for (int attempt = 1; attempt <= 5; attempt++)
		{
			Thread.sleep(WINDOW_MILLIS + 200);

			boolean straddled = false;
			for (int i = 1; i <= LIMIT; i++)
				if (200 != status(network + (attempt * 10 + i)))
				{
					straddled = true; // refused early - the previous window had not rolled over
					break;
				}
			if (straddled)
				continue;

			int next = status(network + (attempt * 10 + LIMIT + 1));
			if (200 == next)
				continue; // the window rolled over inside the burst

			assertEquals("another address of the same network is over the network's limit", 429, next);
			assertEquals("another network keeps its own budget", 200, status(elsewhere));
			return;
		}
		fail("no address of " + network + " was refused after 5 bursts - is ratelimit-prefix-e2e loaded on the standalone"
				+ " node, and does it trust ::1?");
	}

	private int status(String forwardedFor) throws Exception
	{
		HttpGet get = new HttpGet(TRUSTED + PAGE);
		get.addHeader("X-Forwarded-For", forwardedFor);
		return status(get);
	}

	/**
	 * From one address: LIMIT requests with one value pass and the next is refused, another value passes, and requests
	 * with no value spend the address's own budget. Retried for a burst straddling a window, as above.
	 *
	 * @param header {@code X-Api-Key} for the header rule, {@code Cookie} for the cookie rule ({@code e2e_sid=<value>})
	 */
	private void assertEachValueIsOneClient(String page, String header) throws Exception
	{
		for (int attempt = 1; attempt <= 5; attempt++)
		{
			Thread.sleep(WINDOW_MILLIS + 200);

			String value = "v-" + attempt + "-" + System.nanoTime();
			boolean straddled = false;
			for (int i = 1; i <= LIMIT; i++)
				if (200 != valued(page, header, value))
				{
					straddled = true;
					break;
				}
			if (straddled)
				continue;
			int next = valued(page, header, value);
			if (200 == next)
				continue;
			assertEquals("the value's fourth request is over its limit", 429, next);
			assertEquals("another value from the same address has its own budget", 200, valued(page, header, value + "-other"));

			for (int i = 1; i <= LIMIT; i++)
				if (200 != valued(page, header, null))
				{
					straddled = true;
					break;
				}
			if (straddled)
				continue;
			int bare = valued(page, header, null);
			if (200 == bare)
				continue;
			assertEquals("without a value the address is counted - leaving it off is no way out", 429, bare);
			return;
		}
		fail("no value was refused on " + page + " after 5 bursts - is its rule loaded on the standalone node?");
	}

	private int valued(String page, String header, String value) throws Exception
	{
		HttpGet get = new HttpGet(UNTRUSTED + page);
		if (null != value)
			get.addHeader(header, "Cookie".equals(header) ? "e2e_sid=" + value : value);
		return status(get);
	}

	private int fingerprinted(String base, String forwardedFor, String ja4) throws Exception
	{
		HttpGet get = new HttpGet(base + JA4_PAGE);
		if (null != forwardedFor)
			get.addHeader("X-Forwarded-For", forwardedFor);
		get.addHeader("X-JA4", ja4);
		return status(get);
	}

	private int status(HttpGet get) throws Exception
	{
		try (ClassicHttpResponse response = client.executeOpen(null, get, null)) {
			EntityUtils.consume(response.getEntity());
			return response.getCode();
		}
	}

	private static boolean ipv6LoopbackReachable() {
		try (Socket socket = new Socket("::1", 9080)) {
			return true;
		} catch (Exception e) {
			return false;
		}
	}

}
