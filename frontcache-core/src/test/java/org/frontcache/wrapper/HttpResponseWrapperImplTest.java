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
package org.frontcache.wrapper;

import static org.junit.Assert.assertEquals;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import jakarta.servlet.http.HttpServletResponse;

import org.junit.Test;

/**
 * Filter mode's response wrapper remembers a {@code sendError} and still passes it on (2.16.0): the container renders the
 * error page - the site's own {@code <error-page>} included - and the engine, told by {@link HttpResponseWrapperImpl#getErrorSent()}, writes
 * nothing over it.
 */
public class HttpResponseWrapperImplTest {

	@Test
	public void aSendErrorIsPassedOnAndRemembered() throws Exception {
		List<String> calls = new ArrayList<String>();
		HttpResponseWrapperImpl wrapper = new HttpResponseWrapperImpl(response(calls));
		assertEquals("nothing sent yet", 0, wrapper.getErrorSent());

		wrapper.sendError(404);
		assertEquals(404, wrapper.getErrorSent());
		wrapper.sendError(403, "Forbidden");
		assertEquals(403, wrapper.getErrorSent());
		assertEquals("the container still renders the answer", List.of("sendError", "sendError"), calls);
	}

	@Test
	public void anAnswerWrittenThroughTheWriterIsNotAnError() throws Exception {
		HttpResponseWrapperImpl wrapper = new HttpResponseWrapperImpl(response(new ArrayList<String>()));
		wrapper.setStatus(404);
		wrapper.getWriter().write("not found, as the site says it");
		assertEquals("a page that sets its own 404 is written by Frontcache, as any page", 0, wrapper.getErrorSent());
	}

	private static HttpServletResponse response(List<String> calls) {
		return (HttpServletResponse) Proxy.newProxyInstance(HttpResponseWrapperImplTest.class.getClassLoader(),
				new Class[] { HttpServletResponse.class }, (proxy, method, args) -> {
					calls.add(method.getName());
					return null;
				});
	}

}
