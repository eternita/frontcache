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
package org.frontcache.tests.filter;

import static org.junit.Assert.assertEquals;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.frontcache.tests.TestConfig;
import org.frontcache.tests.base.TestsBase;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * An answer the application behind the filter gives with {@code sendError} - or the container, for a path nothing serves
 * - is the container's to write (2.16.0). Before, Frontcache wrote its own copy over the closed response, the write
 * failed, a fallback was attempted over it, and the client lost its keep-alive connection: the NEXT request on it failed
 * with {@code NoHttpResponseException}. So each answer here is followed by another request on the same pooled
 * connection, with retries off - a retry would hide exactly that.
 */
public class FilterSendErrorTests extends TestsBase {

	private static final String DIR = TestConfig.FRONTCACHE_FILTER_TEST_BASE_URI_LOOPBACK + "common/filter-errors/";

	private CloseableHttpClient client;

	@Before
	public void openClient() throws Exception {
		client = HttpClients.custom().disableAutomaticRetries().build();
	}

	@After
	public void closeClient() throws Exception {
		if (null != client)
			client.close();
	}

	@Test
	public void aPathNothingServesIsTheContainersFourOhFourAndTheConnectionLives() throws Exception {
		for (int i = 0; i < 3; i++)
		{
			assertEquals(404, status(DIR + "missing-" + i));
			assertEquals("the next request on the same connection", 200, status(DIR + "a.jsp"));
		}
	}

	@Test
	public void anApplicationsSendErrorIsItsAnswerAndTheConnectionLives() throws Exception {
		for (int i = 0; i < 3; i++)
		{
			assertEquals(403, status(DIR + "send-error.jsp?n=" + i));
			assertEquals("the next request on the same connection", 200, status(DIR + "a.jsp"));
		}
	}

	private int status(String url) throws Exception
	{
		try (ClassicHttpResponse response = client.executeOpen(null, new HttpGet(url), null)) {
			EntityUtils.consume(response.getEntity());
			return response.getCode();
		}
	}

}
