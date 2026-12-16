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
package org.frontcache.guard.ratelimit;

import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;

import org.frontcache.core.FCHeaders;
import org.frontcache.core.RequestContext;
import org.frontcache.core.TlsFingerprint;

/** A stand-in top-level request with an address, headers and cookies - what a {@code key=} reads. */
public final class RateKeyRequests {

	private final String remoteAddr;
	private final Map<String, String> headers = new LinkedHashMap<String, String>();
	private final Map<String, String> cookies = new LinkedHashMap<String, String>();
	private String requestType = FCHeaders.COMPONENT_TOPLEVEL;
	private String ja4;

	private RateKeyRequests(String remoteAddr) {
		this.remoteAddr = remoteAddr;
	}

	public static RateKeyRequests from(String remoteAddr) {
		return new RateKeyRequests(remoteAddr);
	}

	public RateKeyRequests header(String name, String value) {
		headers.put(name, value);
		return this;
	}

	public RateKeyRequests userAgent(String value) {
		return header("User-Agent", value);
	}

	public RateKeyRequests cookie(String name, String value) {
		cookies.put(name, value);
		return this;
	}

	/** The fingerprint {@code TlsFingerprint} resolved from a trusted proxy - present, as a JA4 (36 characters). */
	public RateKeyRequests ja4(String value) {
		ja4 = value;
		return this;
	}

	public RateKeyRequests include() {
		requestType = FCHeaders.COMPONENT_INCLUDE;
		return this;
	}

	public RequestContext context() {
		RequestContext context = new RequestContext();
		context.setRequestType(requestType);
		context.setRequestURI("/api/items");
		context.setRequestQueryString("");
		context.setFrontCacheHost("www.example.com");
		context.setRequest((HttpServletRequest) Proxy.newProxyInstance(RateKeyRequests.class.getClassLoader(),
				new Class[] { HttpServletRequest.class }, (proxy, method, args) -> {
					switch (method.getName())
					{
					case "getRemoteAddr":
						return remoteAddr;
					case "getHeader":
						for (Map.Entry<String, String> header : headers.entrySet())
							if (header.getKey().equalsIgnoreCase((String) args[0]))
								return header.getValue();
						return null;
					case "getHeaders":
						return Collections.enumeration(Collections.<String>emptyList());
					case "getCookies":
						if (cookies.isEmpty())
							return null;
						Cookie[] sent = new Cookie[cookies.size()];
						int i = 0;
						for (Map.Entry<String, String> cookie : cookies.entrySet())
							sent[i++] = new Cookie(cookie.getKey(), cookie.getValue());
						return sent;
					case "getMethod":
						return "GET";
					default:
						return null;
					}
				}));
		if (null != ja4)
			context.setTlsFingerprint(new TlsFingerprint.Resolved(TlsFingerprint.State.PRESENT, ja4));
		return context;
	}

}
