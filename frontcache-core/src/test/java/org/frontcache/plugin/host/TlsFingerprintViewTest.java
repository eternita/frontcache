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
package org.frontcache.plugin.host;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Set;

import org.frontcache.core.RequestContext;
import org.frontcache.core.TlsFingerprint;
import org.frontcache.core.TlsFingerprint.Resolved;
import org.frontcache.core.TlsFingerprint.State;
import org.frontcache.plugin.decide.RequestView;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * What a plugin sees of the TLS fingerprint (2.16.0): the resolved value through {@code tlsFingerprint()}, never the
 * raw header - which, from a peer the node does not trust, is whatever a client chose. Both views: an {@code ext:}
 * predicate's ({@link CoreRequestView}) and a serving plugin's ({@link CorePluginRequest}).
 */
public class TlsFingerprintViewTest {

	private static final String CHROME = "t13d1516h2_8daaf6152771_02713d6af862";

	@Before
	public void setUp() {
		TlsFingerprint.install(new TlsFingerprint("X-JA4"));
	}

	@After
	public void tearDown() {
		TlsFingerprint.install(null);
	}

	private static RequestContext context(Resolved resolved) {
		RequestContext context = new ServletFakes.Request().uri("/search").header("X-JA4", "t12d0000h1_000000000000_000000000000")
				.header("Accept", "text/html").context();
		context.setTlsFingerprint(resolved);
		return context;
	}

	@Test
	public void theDecideViewHidesTheHeaderAndAnswersTheResolvedValue() {
		RequestView view = CoreRequestView.of(context(new Resolved(State.PRESENT, CHROME)));

		assertNull(view.header("X-JA4"));
		assertNull(view.header("x-ja4"));
		assertEquals("text/html", view.header("Accept"));
		assertEquals(CHROME, view.tlsFingerprint());
	}

	@Test
	public void aDroppedValueIsNoneToAPlugin() {
		for (State state : new State[] { State.UNTRUSTED, State.MALFORMED, State.ABSENT })
		{
			RequestContext context = context(new Resolved(state, null));
			assertNull(state.label(), CoreRequestView.of(context).tlsFingerprint());
			assertNull(state.label(), CoreRequestView.of(context).header("X-JA4"));
		}
	}

	@Test
	public void theServeViewHidesItToo() {
		CorePluginRequest request = new CorePluginRequest(context(new Resolved(State.PRESENT, CHROME)), "debug", "/",
				Set.of(), 1024);

		assertNull(request.header("X-JA4"));
		assertFalse(request.headerNames().stream().anyMatch(n -> "x-ja4".equalsIgnoreCase(n)));
		assertTrue(request.headerNames().contains("Accept"));
		assertEquals(CHROME, request.tlsFingerprint());
	}

	@Test
	public void withNoHeaderConfiguredNothingIsHidden() {
		TlsFingerprint.install(new TlsFingerprint(null));

		assertEquals("t12d0000h1_000000000000_000000000000",
				CoreRequestView.of(context(new Resolved(State.UNCONFIGURED, null))).header("X-JA4"));
	}

	/** A view a plugin's own test built before 2.16.0 answers null - the API's default. */
	@Test
	public void aViewWithoutTheMethodAnswersNull() {
		RequestView older = new RequestView() {
			public String method() { return "GET"; }
			public String uri() { return "/"; }
			public String query() { return null; }
			public String host() { return null; }
			public String header(String name) { return null; }
			public Set<String> cookieNames() { return Set.of(); }
			public String clientAddress() { return null; }
			public String clientType() { return null; }
			public String requestType() { return null; }
		};
		assertNull(older.tlsFingerprint());
	}
}
