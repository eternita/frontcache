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
 * {@code rate: key=prefix} (2.16.0) against a running node: {@code ratelimit-prefix-e2e} in
 * FRONTCACHE_HOME_STANDALONE/conf/guard-rules.conf counts 3 requests per 2-second slot per network - an IPv4 /24, an
 * IPv6 /64.
 *
 * Each request comes from an address of its own: the test reaches the node over {@code [::1]}, the one peer the node
 * trusts, and names the client in {@code X-Forwarded-For}, as nginx in front of a node would. What is pinned: the
 * addresses of one network share one budget (the client rotating through its /64 that a per-address counter never
 * counts twice), another network keeps its own, and the management API shows the key as written.
 */
public class StandaloneRateLimitKeyTests extends TestsBase {

	/** must match conf/guard-rules.conf on the standalone test node */
	private static final int LIMIT = 3;
	private static final long WINDOW_MILLIS = 2000L;

	private static final String TRUSTED = "http://[::1]:9080/";
	private static final String PAGE = "common/rate-prefix/a.jsp";

	private CloseableHttpClient client;

	@Before
	public void openClient() throws Exception {
		Assume.assumeTrue("this host has no IPv6 loopback to be the trusted peer on", ipv6LoopbackReachable());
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
		assertNetworkIsOneClient("2001:db8:5:6::", "2001:db8:5:7::1");
	}

	@Test
	public void theAddressesOfAnIpv4TwentyFourShareOneBudget() throws Exception {
		assertNetworkIsOneClient("198.51.100.", "198.51.101.1");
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
