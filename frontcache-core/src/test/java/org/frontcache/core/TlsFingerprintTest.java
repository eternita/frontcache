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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import jakarta.servlet.http.HttpServletRequest;

import org.frontcache.FCConfig;
import org.frontcache.core.TlsFingerprint.Resolved;
import org.frontcache.core.TlsFingerprint.State;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * How a request's TLS fingerprint is resolved: from the configured header, believed only from a trusted proxy, and
 * only when it is a JA4. Every way a value is dropped is pinned here, because each is silent when broken - a value
 * read from an untrusted peer is a client choosing its own fingerprint, and a prefix compared on a JA3 or a truncated
 * header is a rule matching what it was never written for.
 */
public class TlsFingerprintTest {

	static final String CHROME = "t13d1516h2_8daaf6152771_02713d6af862";

	private static final String PROXIES = "127.0.0.1/32,::1/128,10.0.0.0/8";

	private final ClientIpResolver trusting = new ClientIpResolver(PROXIES, "X-Forwarded-For");
	private final TlsFingerprint fingerprint = new TlsFingerprint("X-JA4");

	private final String originalHeader = FCConfig.getProperty(TlsFingerprint.HEADER_PROPERTY, "");
	private final String originalProxies = FCConfig.getProperty(ClientIpResolver.TRUSTED_PROXIES_PROPERTY, "");

	@Before
	public void setUp() {
		TlsFingerprint.resetCounts();
	}

	@After
	public void tearDown() {
		FCConfig.setProperty(TlsFingerprint.HEADER_PROPERTY, originalHeader);
		FCConfig.setProperty(ClientIpResolver.TRUSTED_PROXIES_PROPERTY, originalProxies);
		ClientIpResolver.reload();
		TlsFingerprint.install(null);
		TlsFingerprint.resetCounts();
	}

	private Resolved resolve(String peer, String... headerAndValues) {
		return fingerprint.resolve(request(peer, headerAndValues), trusting, true);
	}

	// ---- the states ---------------------------------------------------------------------------

	@Test
	public void aNodeWithNoHeaderReadsNoneAndCountsNothing() {
		TlsFingerprint none = new TlsFingerprint(null);

		Resolved resolved = none.resolve(request("127.0.0.1", "X-JA4", CHROME), trusting, true);

		assertEquals(State.UNCONFIGURED, resolved.state());
		assertNull(resolved.value());
		assertFalse(none.isConfigured());
		assertFalse("no header is anyone's to refuse", none.isHeader("X-JA4"));
		for (State state : State.values())
			assertEquals(state.label(), 0, TlsFingerprint.count(state));
	}

	@Test
	public void aRequestWithoutTheHeaderHasNone() {
		assertEquals(State.ABSENT, resolve("127.0.0.1").state());
		assertEquals("an empty value is none - nginx sends none for an empty variable", State.ABSENT,
				resolve("127.0.0.1", "X-JA4", "  ").state());
		assertEquals(2, TlsFingerprint.count(State.ABSENT));
	}

	@Test
	public void aTrustedProxysJa4IsPresentAndLowerCased() {
		Resolved resolved = resolve("127.0.0.1", "X-JA4", "  " + CHROME.toUpperCase() + " ");

		assertEquals(State.PRESENT, resolved.state());
		assertEquals(CHROME, resolved.value());
		assertEquals(1, TlsFingerprint.count(State.PRESENT));
	}

	@Test
	public void theHeaderNameIsCaseInsensitive() {
		assertEquals(CHROME, resolve("::1", "x-ja4", CHROME).value());
		assertTrue(fingerprint.isHeader("x-JA4"));
		assertTrue(fingerprint.isHeader(" X-JA4 "));
	}

	/** The whole point: a client that reaches the node directly does not choose its fingerprint. */
	@Test
	public void anUntrustedPeersValueIsDroppedAndCounted() {
		Resolved resolved = resolve("203.0.113.7", "X-JA4", CHROME);

		assertEquals(State.UNTRUSTED, resolved.state());
		assertNull("dropped - never read by anything", resolved.value());
		assertEquals(1, TlsFingerprint.count(State.UNTRUSTED));
	}

	/** The trust is the client address's: a peer in the trusted-proxies list, wherever it is. */
	@Test
	public void aPeerInTheTrustListIsBelieved() {
		assertEquals(State.PRESENT, resolve("10.1.2.3", "X-JA4", CHROME).state());
	}

	@Test
	public void withNoTrustedProxyEveryValueIsUntrusted() {
		ClientIpResolver none = new ClientIpResolver("", "X-Forwarded-For");

		assertEquals(State.UNTRUSTED, fingerprint.resolve(request("127.0.0.1", "X-JA4", CHROME), none, true).state());
	}

	@Test
	public void aValueThatIsNotAJa4IsMalformedAndDropped() {
		String[] notJa4 = {
				"1d8f1a3e1d8f1a3e1d8f1a3e1d8f1a3e",                     // a JA3: 32 hex
				"t13d1516h2_002f,0035,009c_0005,000a,000b",            // JA4_r: the raw form
				CHROME + "0",                                          // 37 characters
				CHROME.substring(0, 35),                               // truncated
				"x13d1516h2_8daaf6152771_02713d6af862",                // not t / q / d
				"t13x1516h2_8daaf6152771_02713d6af862",                // SNI neither d nor i
				"t13d15a6h2_8daaf6152771_02713d6af862",                // a count that is not digits
				"t13d1516h2_8daaf615277g_02713d6af862",                // not hex
				"t13d1516h2-8daaf6152771-02713d6af862",                // not underscores
				"t13d1516h2_8daaf6152771_02713d6af\u000162",           // a control character
				CHROME + " " + CHROME,                                 // two values in one
				"a".repeat(4096) };                                    // 4 KiB
		for (String value : notJa4) {
			Resolved resolved = resolve("127.0.0.1", "X-JA4", value);
			assertEquals(value.length() > 64 ? value.substring(0, 64) : value, State.MALFORMED, resolved.state());
			assertNull(resolved.value());
		}
		assertEquals(notJa4.length, TlsFingerprint.count(State.MALFORMED));
	}

	@Test
	public void theVersionAndAlpnTakeAnyCharacterOfTheClass() {
		// a future TLS version, an ALPN rendered as its first and last hex digits, QUIC, DTLS, no SNI
		for (String value : new String[] { "t14d1516h2_8daaf6152771_02713d6af862", "t13d151600_8daaf6152771_02713d6af862",
				"q13d0312h3_55b375c5d22e_06cda9e17597", "d12i0505c9_8daaf6152771_02713d6af862" })
			assertEquals(value, value, resolve("127.0.0.1", "X-JA4", value).value());
	}

	@Test
	public void twoHeadersAreMalformed() {
		assertEquals(State.MALFORMED, resolve("127.0.0.1", "X-JA4", CHROME, "X-JA4", CHROME).state());
	}

	/** A warm request is the node's own loopback; an include's headers are the page's node's. Neither is counted. */
	@Test
	public void onlyAVisitorsRequestHasOne() {
		Resolved resolved = fingerprint.resolve(request("127.0.0.1", "X-JA4", CHROME), trusting, false);

		assertEquals(State.ABSENT, resolved.state());
		assertNull(resolved.value());
		for (State state : State.values())
			assertEquals(state.label(), 0, TlsFingerprint.count(state));
	}

	@Test
	public void aNullRequestHasNone() {
		assertEquals(State.ABSENT, fingerprint.resolve(null, trusting, true).state());
	}

	// ---- configuration -----------------------------------------------------------------------

	@Test
	public void theHeaderIsReReadAtARuleLoad() {
		FCConfig.setProperty(TlsFingerprint.HEADER_PROPERTY, "");
		TlsFingerprint.reload();
		assertFalse(TlsFingerprint.getInstance().isConfigured());

		FCConfig.setProperty(TlsFingerprint.HEADER_PROPERTY, "CloudFront-Viewer-JA4-Fingerprint");
		TlsFingerprint.reload();
		assertTrue(TlsFingerprint.isFingerprintHeader("cloudfront-viewer-ja4-fingerprint"));
		assertEquals("CloudFront-Viewer-JA4-Fingerprint", TlsFingerprint.getInstance().headerName());
	}

	@Test
	public void aHeaderNameThatIsNoTokenOrTheNodesOwnIsNoHeader() {
		for (String name : new String[] { "X JA4", "X-JA4:", "x-frontcache-ja4" }) {
			FCConfig.setProperty(TlsFingerprint.HEADER_PROPERTY, name);
			TlsFingerprint.reload();
			assertFalse(name, TlsFingerprint.getInstance().isConfigured());
		}
	}

	/** Resolved into the context: only a present value is ever read back. */
	@Test
	public void theContextAnswersAValueOnlyWhenPresent() {
		RequestContext context = new RequestContext();
		assertEquals(State.ABSENT, context.getTlsFingerprintState());

		context.setTlsFingerprint(resolve("203.0.113.7", "X-JA4", CHROME));
		assertEquals(State.UNTRUSTED, context.getTlsFingerprintState());
		assertNull(context.getTlsFingerprint());

		context.setTlsFingerprint(resolve("127.0.0.1", "X-JA4", CHROME));
		assertEquals(CHROME, context.getTlsFingerprint());
		assertNull("an include logged on a copy of its page's context has none",
				context.forInclude(FCHeaders.COMPONENT_INCLUDE).getTlsFingerprint());
	}

	@Test
	public void aLoggedValueIsPrintableAndShort() {
		assertEquals("ab?c", TlsFingerprint.printable("ab\u0007c"));
		assertEquals(64 + 3, TlsFingerprint.printable("x".repeat(500)).length());
	}

	/** A request with the given peer and headers (name, value, name, value, ...; a name may repeat). */
	public static HttpServletRequest request(String peer, String... headerAndValues) {
		Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
		for (int i = 0; i + 1 < headerAndValues.length; i += 2)
			headers.computeIfAbsent(headerAndValues[i], k -> new java.util.ArrayList<>()).add(headerAndValues[i + 1]);
		return (HttpServletRequest) Proxy.newProxyInstance(TlsFingerprintTest.class.getClassLoader(),
				new Class[] { HttpServletRequest.class }, (proxy, method, args) -> {
					switch (method.getName()) {
					case "getRemoteAddr":
						return peer;
					case "getHeader": {
						List<String> values = headers.get((String) args[0]);
						return (null == values) ? null : values.get(0);
					}
					case "getHeaders": {
						List<String> values = headers.get((String) args[0]);
						return Collections.enumeration((null == values) ? List.<String>of() : values);
					}
					default:
						return null;
					}
				});
	}
}
