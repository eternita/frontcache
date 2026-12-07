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
package org.frontcache;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.TreeMap;

import jakarta.servlet.http.HttpServletRequest;

import org.frontcache.core.ClientIpResolver;
import org.junit.Test;

/**
 * {@code front-cache.origin-scheme} - which scheme an origin call uses ({@link FrontCacheEngine#isOriginSecure}).
 *
 * The bug: {@code X-Forwarded-Proto: https} from ANY client sent the origin call to the origin's https port. The
 * bundled launcher's Jetty {@code ForwardedRequestCustomizer} sets {@code isSecure()} from the header for every
 * peer, and the origin's scheme followed {@code isSecure()}. A plain-HTTP origin - the usual one behind a
 * TLS-terminating proxy - failed every such call: a page was a fallback or a 503, a bypassed POST a 500, on demand.
 * And a documented front door ({@code proxy_set_header X-Forwarded-Proto $scheme}, from a trusted proxy) failed
 * every request that reached the origin, with no setting to say the origin speaks http.
 */
public class FrontCacheEngineOriginSchemeTest {

	/** what the bundled launcher hands the engine: isSecure() as Jetty rewrote it, and the connection's own */
	private static HttpServletRequest launcherRequest(String peer, boolean connectionSecure, String forwardedProto) {
		Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
		if (null != forwardedProto)
			headers.put("X-Forwarded-Proto", forwardedProto);
		boolean rewritten = (null != forwardedProto) ? forwardedProto.startsWith("https") : connectionSecure;
		return request(peer, rewritten, Boolean.valueOf(connectionSecure), headers);
	}

	/** another container: no attribute, its own isSecure() */
	private static HttpServletRequest containerRequest(String peer, boolean secure, String forwardedProto) {
		Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
		if (null != forwardedProto)
			headers.put("X-Forwarded-Proto", forwardedProto);
		return request(peer, secure, null, headers);
	}

	private static HttpServletRequest request(String peer, boolean secure, Boolean connectionSecure, Map<String, String> headers) {
		return (HttpServletRequest) Proxy.newProxyInstance(FrontCacheEngineOriginSchemeTest.class.getClassLoader(),
				new Class[] { HttpServletRequest.class }, (proxy, m, args) -> {
					switch (m.getName())
					{
					case "getRemoteAddr":
						return peer;
					case "isSecure":
						return secure;
					case "getScheme":
						return secure ? "https" : "http";
					case "getAttribute":
						return FrontCacheEngine.CONNECTION_SECURE_ATTRIBUTE.equals(args[0]) ? connectionSecure : null;
					case "getHeader":
						return headers.get((String) args[0]);
					case "hashCode":
						return System.identityHashCode(proxy);
					case "equals":
						return proxy == args[0];
					default:
						return null;
					}
				});
	}

	private static final ClientIpResolver LOOPBACK_TRUSTED = new ClientIpResolver("127.0.0.1/32,::1/128", null);
	private static final ClientIpResolver NO_TRUST_LIST = new ClientIpResolver("", null);

	private static boolean match(HttpServletRequest request, ClientIpResolver resolver) {
		return FrontCacheEngine.isOriginSecure(FrontCacheEngine.ORIGIN_SCHEME_MATCH, request, false, resolver);
	}

	@Test
	public void aClientsXForwardedProtoNoLongerSendsTheOriginCallToHttps() {
		assertFalse("from an untrusted client", match(launcherRequest("203.0.113.7", false, "https"), LOOPBACK_TRUSTED));
		assertFalse("with no trust list nothing is trusted", match(launcherRequest("127.0.0.1", false, "https"), NO_TRUST_LIST));
	}

	@Test
	public void aTrustedProxysXForwardedProtoIsTheVisitorsScheme() {
		assertTrue(match(launcherRequest("127.0.0.1", false, "https"), LOOPBACK_TRUSTED));
		assertTrue("the leftmost entry", match(launcherRequest("127.0.0.1", false, "https, http"), LOOPBACK_TRUSTED));
		assertFalse(match(launcherRequest("127.0.0.1", true, "http"), LOOPBACK_TRUSTED));
		assertFalse("a value naming neither: the connection", match(launcherRequest("127.0.0.1", false, "ftp"), LOOPBACK_TRUSTED));
	}

	@Test
	public void withoutAHeaderTheConnectionDecides() {
		assertFalse(match(launcherRequest("203.0.113.7", false, null), LOOPBACK_TRUSTED));
		assertTrue(match(launcherRequest("203.0.113.7", true, null), LOOPBACK_TRUSTED));
	}

	/** loopback plus the in-memory token: the warmer sends the key's scheme, and the origin call follows it as before */
	@Test
	public void aWarmRequestsXForwardedProtoCounts() {
		assertTrue(FrontCacheEngine.isOriginSecure(FrontCacheEngine.ORIGIN_SCHEME_MATCH,
				launcherRequest("127.0.0.1", false, "https"), true, NO_TRUST_LIST));
	}

	/** filter mode, or the war in a container of the operator's: its own forwarding configuration decides, unchanged */
	@Test
	public void inAnotherContainerItsOwnIsSecureDecides() {
		assertTrue(match(containerRequest("203.0.113.7", true, null), LOOPBACK_TRUSTED));
		assertFalse("the header is the container's business", match(containerRequest("127.0.0.1", false, "https"), LOOPBACK_TRUSTED));
	}

	@Test
	public void httpAndHttpsAreFixed() {
		assertFalse(FrontCacheEngine.isOriginSecure("http", launcherRequest("127.0.0.1", true, "https"), true, LOOPBACK_TRUSTED));
		assertTrue(FrontCacheEngine.isOriginSecure("https", launcherRequest("203.0.113.7", false, null), false, LOOPBACK_TRUSTED));
		assertTrue(FrontCacheEngine.isOriginSecure("https", null, false, LOOPBACK_TRUSTED));
		assertFalse("match without a request", FrontCacheEngine.isOriginSecure("match", null, false, LOOPBACK_TRUSTED));
	}

	/**
	 * The cache key's scheme is still Jetty's rewritten one, so a client reaching a node that has a trust list
	 * directly, with X-Forwarded-Proto: https, gets the https key and an http origin call. Stored, that http render
	 * would be what every https visitor gets - so such a request writes nothing.
	 */
	@Test
	public void aKeyAndAnOriginCallThatDisagreeAreAMismatch() {
		assertTrue("a client's forged https", mismatch("match", launcherRequest("203.0.113.7", false, "https"), false, LOOPBACK_TRUSTED, true));

		assertFalse("the trusted front door's https", mismatch("match", launcherRequest("127.0.0.1", false, "https"), false, LOOPBACK_TRUSTED, true));
		assertFalse("no header", mismatch("match", launcherRequest("203.0.113.7", false, null), false, LOOPBACK_TRUSTED, false));
		assertFalse("a warm request", mismatch("match", launcherRequest("127.0.0.1", false, "https"), true, NO_TRUST_LIST, true));
	}

	/** where every request with the https key fetches over one scheme, the entries agree whoever wrote them */
	@Test
	public void noMismatchWhereEveryFetchOfAKeyAgrees() {
		assertFalse("no trust list: nothing is trusted, front door and client alike",
				mismatch("match", launcherRequest("127.0.0.1", false, "https"), false, NO_TRUST_LIST, true));
		assertFalse("origin-scheme=http", mismatch("http", launcherRequest("203.0.113.7", false, "https"), false, LOOPBACK_TRUSTED, true));
		assertFalse("origin-scheme=https", mismatch("https", launcherRequest("203.0.113.7", false, null), false, LOOPBACK_TRUSTED, false));
		assertFalse("another container decides both", mismatch("match", containerRequest("203.0.113.7", true, "https"), false, LOOPBACK_TRUSTED, false));
	}

	@Test
	public void aMismatchedRequestWritesNothing() {
		org.frontcache.core.RequestContext context = new org.frontcache.core.RequestContext();
		assertFalse(org.frontcache.core.FCUtils.isNoStore(context));
		context.setSchemeMismatch();
		assertTrue(org.frontcache.core.FCUtils.isNoStore(context));
		assertTrue("an include's context is a copy of its page's", org.frontcache.core.FCUtils.isNoStore(context.copy()));
	}

	private static boolean mismatch(String originScheme, HttpServletRequest request, boolean warm, ClientIpResolver resolver, boolean keySecure) {
		return FrontCacheEngine.isSchemeMismatch(originScheme, request, warm, resolver, keySecure);
	}

	@Test
	public void theConfigValue() {
		assertEquals("match", FrontCacheEngine.parseOriginScheme(null));
		assertEquals("match", FrontCacheEngine.parseOriginScheme(" "));
		assertEquals("match", FrontCacheEngine.parseOriginScheme("Match"));
		assertEquals("http", FrontCacheEngine.parseOriginScheme(" HTTP "));
		assertEquals("https", FrontCacheEngine.parseOriginScheme("https"));
		assertNull(FrontCacheEngine.parseOriginScheme("tls"));
	}
}
