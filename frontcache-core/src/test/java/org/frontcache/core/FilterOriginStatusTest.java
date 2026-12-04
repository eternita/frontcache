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
package org.frontcache.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Collections;

import org.frontcache.wrapper.FrontCacheHttpResponseWrapper;
import org.junit.Test;

/**
 * Filter mode reads the app's answer from the response wrapper, not over HTTP. An app answering 5xx
 * must be an origin failure there as it is for an HTTP origin: thrown with its status, so the command
 * counts it toward the circuit breaker and the visitor gets the fallback. It used to come back as an
 * ordinary response, and the app's error page went to the visitor as it was.
 */
public class FilterOriginStatusTest {

	private static FrontCacheHttpResponseWrapper appAnswered(int status) {
		FrontCacheHttpResponseWrapper wrapper = mock(FrontCacheHttpResponseWrapper.class);
		when(wrapper.getStatus()).thenReturn(status);
		when(wrapper.getContentType()).thenReturn("text/plain");
		when(wrapper.getContentString()).thenReturn("an answer\n");
		when(wrapper.getHeaderNames()).thenReturn(Collections.emptyList());
		return wrapper;
	}

	@Test
	public void aServerErrorIsAnOriginFailure() throws Exception {
		for (int status : new int[] { 500, 502, 503 })
			try {
				FCUtils.httpResponse2WebComponent("http://localhost/p/1", appAnswered(status), new RequestContext());
				fail(status + " must be thrown, as FC_ThroughCache_HttpClient throws it");
			} catch (FrontCacheException e) {
				assertEquals("the status travels with it, for the breaker's classification", status, e.getOriginStatus());
			}
	}

	@Test
	public void anythingBelow500IsTheAppsAnswer() throws Exception {
		for (int status : new int[] { 200, 302, 404 })
		{
			WebResponse response = FCUtils.httpResponse2WebComponent("http://localhost/p/1", appAnswered(status), new RequestContext());
			assertNotNull(response);
			assertEquals(status, response.getStatusCode());
		}
	}
}
