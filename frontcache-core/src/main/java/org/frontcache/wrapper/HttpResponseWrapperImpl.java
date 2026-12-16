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

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;

/**
 *
 * Wrapper for response
 *
 */
public class HttpResponseWrapperImpl extends HttpServletResponseWrapper implements FrontCacheHttpResponseWrapper {
	int BUFFER_SIZE = 4000;
	private StringWriter sw = new StringWriter(BUFFER_SIZE);
	private volatile int errorSent; // the status of a sendError - the container's answer from then on, see getErrorSent

	public HttpResponseWrapperImpl(HttpServletResponse response) {
		super(response);
	}

	public PrintWriter getWriter() throws IOException {
		return new PrintWriter(sw);
	}

	public String getContentString() {
		return sw.toString();
	}

	/**
	 * Passed on - the container renders the error page, the site's own {@code <error-page>} included - and remembered:
	 * after it the response is closed, and a write over it throws and costs the client its connection.
	 */
	@Override
	public void sendError(int sc) throws IOException {
		errorSent = sc;
		super.sendError(sc);
	}

	@Override
	public void sendError(int sc, String msg) throws IOException {
		errorSent = sc;
		super.sendError(sc, msg);
	}

	@Override
	public int getErrorSent() {
		return errorSent;
	}

}