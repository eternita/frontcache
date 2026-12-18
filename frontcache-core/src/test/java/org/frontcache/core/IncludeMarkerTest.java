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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.frontcache.FCConfig;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Who may make a request an include (2.17.0): a client sending {@code x-frontcache-request-id} skipped every challenge,
 * default-scope rate limit, pace, delay, score, mark and trap. Each proof is pinned here, and that nothing else is one.
 */
public class IncludeMarkerTest {

	private static final String TOKEN = "chain-token-0123456789abcdef0123456789abcdef";
	private static final String PREVIOUS = "chain-token-previous-0123456789abcdef0123456";

	private final String originalToken = FCConfig.getProperty(EdgeToken.EDGE_TOKEN_PROPERTY, "");
	private final String originalPrevious = FCConfig.getProperty(EdgeToken.PREVIOUS_EDGE_TOKEN_PROPERTY, "");
	private final String originalMode = FCConfig.getProperty(IncludeMarker.MODE_PROPERTY, "");
	private final String originalOriginHost = FCConfig.getProperty("front-cache.origin-host", "");

	@Before
	public void setUp() {
		FCConfig.setProperty(EdgeToken.EDGE_TOKEN_PROPERTY, "");
		FCConfig.setProperty(EdgeToken.PREVIOUS_EDGE_TOKEN_PROPERTY, "");
		FCConfig.setProperty(IncludeMarker.MODE_PROPERTY, "");
		FCConfig.setProperty("front-cache.origin-host", "origin.example.com");
		ClientIpResolver.install(new ClientIpResolver("10.0.0.0/8", "X-Forwarded-For"));
	}

	@After
	public void tearDown() {
		FCConfig.setProperty(EdgeToken.EDGE_TOKEN_PROPERTY, originalToken);
		FCConfig.setProperty(EdgeToken.PREVIOUS_EDGE_TOKEN_PROPERTY, originalPrevious);
		FCConfig.setProperty(IncludeMarker.MODE_PROPERTY, originalMode);
		FCConfig.setProperty("front-cache.origin-host", originalOriginHost);
		ClientIpResolver.reload();
	}

	private static HttpServletRequest request(String peer, String self, String proof, String requestId) {
		HttpServletRequest request = mock(HttpServletRequest.class);
		when(request.getRemoteAddr()).thenReturn(peer);
		when(request.getHeader(FCHeaders.X_FRONTCACHE_SELF)).thenReturn(self);
		when(request.getHeader(FCHeaders.X_FRONTCACHE_INCLUDE_PROOF)).thenReturn(proof);
		when(request.getHeader(FCHeaders.X_FRONTCACHE_REQUEST_ID)).thenReturn(requestId);
		return request;
	}

	/** The process's token, as stamp puts it on a call to the origin host. */
	private static String selfToken() {
		HttpGet get = new HttpGet("http://origin.example.com/x");
		IncludeMarker.stamp(get, "origin.example.com");
		return get.getFirstHeader(FCHeaders.X_FRONTCACHE_SELF).getValue();
	}

	@Test
	public void aClientsMarkerIsNotBelievedByDefault() {
		assertEquals(IncludeMarker.Mode.VERIFIED, IncludeMarker.mode());
		assertFalse(IncludeMarker.isBelieved(request("203.0.113.7", null, null, "forged"), false));
		assertFalse("a trusted proxy forwards client headers", IncludeMarker.isBelieved(request("10.0.0.1", null, null, "forged"), false));
		assertFalse(IncludeMarker.isBelieved(request("203.0.113.7", "guess", "1.abc", "forged"), false));
		assertFalse(IncludeMarker.isBelieved(null, false));
	}

	@Test
	public void theEdgeTokenIsProof() {
		assertTrue(IncludeMarker.isBelieved(request("203.0.113.7", null, null, "id"), true));
	}

	@Test
	public void thisProcesssOwnTokenIsProofAndGoesToTheOriginHostOnly() {
		String self = selfToken();
		assertEquals("256 random bits", 64, self.length());
		assertTrue(IncludeMarker.isBelieved(request("127.0.0.1", self, null, "id"), false));
		assertTrue(IncludeMarker.isBelieved(request("127.0.0.1", " " + self + " ", null, "id"), false));
		assertFalse("another process's", IncludeMarker.isBelieved(request("127.0.0.1", self.replace(self.charAt(0), self.charAt(0) == 'a' ? 'b' : 'a'), null, "id"), false));

		HttpGet elsewhere = new HttpGet("https://other.example.com/x");
		IncludeMarker.stamp(elsewhere, "other.example.com");
		assertNull("a token that went wherever markup sent it would be in somebody else's log",
				elsewhere.getFirstHeader(FCHeaders.X_FRONTCACHE_SELF));

		HttpGet relayed = new HttpGet("http://origin.example.com/x");
		relayed.setHeader(FCHeaders.X_FRONTCACHE_SELF, "a client's");
		IncludeMarker.stamp(relayed, "ORIGIN.example.com");
		assertEquals("replaced, never added beside", 1, relayed.getHeaders(FCHeaders.X_FRONTCACHE_SELF).length);
		assertEquals(self, relayed.getFirstHeader(FCHeaders.X_FRONTCACHE_SELF).getValue());
	}

	@Test
	public void anEdgeModeProofIsBoundToItsRequestIdAndAMinute() {
		long now = 1_800_000_000L;
		assertNull("no token, no proof", IncludeMarker.proof("id-1", now));

		FCConfig.setProperty(EdgeToken.EDGE_TOKEN_PROPERTY, TOKEN);
		String proof = IncludeMarker.proof("id-1", now);
		assertNotNull(proof);
		assertTrue(proof, proof.startsWith((now + IncludeMarker.PROOF_TTL_SECONDS) + "."));
		assertFalse("the token never travels", proof.contains(TOKEN));

		assertTrue(IncludeMarker.isValidProof(proof, "id-1", now));
		assertTrue(IncludeMarker.isValidProof(proof, "id-1", now + IncludeMarker.PROOF_TTL_SECONDS));
		assertFalse("expired", IncludeMarker.isValidProof(proof, "id-1", now + IncludeMarker.PROOF_TTL_SECONDS + 1));
		assertFalse("another request's", IncludeMarker.isValidProof(proof, "id-2", now));
		String later = (now + 3600) + proof.substring(proof.indexOf('.'));
		assertFalse("an expiry moved forward is a forgery", IncludeMarker.isValidProof(later, "id-1", now));
		assertFalse("too far ahead", IncludeMarker.isValidProof(IncludeMarker.proof("id-1", now + 3600), "id-1", now));
		assertFalse(IncludeMarker.isValidProof("garbage", "id-1", now));
		assertFalse(IncludeMarker.isValidProof("x.y", "id-1", now));
		assertFalse(IncludeMarker.isValidProof(proof, null, now));

		// the rotation's overlap: a node already on the new token believes a sibling still on the old one
		FCConfig.setProperty(EdgeToken.EDGE_TOKEN_PROPERTY, PREVIOUS);
		String old = IncludeMarker.proof("id-1", now);
		FCConfig.setProperty(EdgeToken.EDGE_TOKEN_PROPERTY, TOKEN);
		FCConfig.setProperty(EdgeToken.PREVIOUS_EDGE_TOKEN_PROPERTY, PREVIOUS);
		assertTrue(IncludeMarker.isValidProof(old, "id-1", now));

		long wallClock = System.currentTimeMillis() / 1000;
		assertTrue(IncludeMarker.isBelieved(request("203.0.113.7", null, IncludeMarker.proof("id-9", wallClock), "id-9"), false));
		assertFalse(IncludeMarker.isBelieved(request("203.0.113.7", null, IncludeMarker.proof("id-9", wallClock), "id-8"), false));
	}

	@Test
	public void trustedPeerAndAnyAreTheTransitionSettings() {
		FCConfig.setProperty(IncludeMarker.MODE_PROPERTY, "trusted-peer");
		assertEquals(IncludeMarker.Mode.TRUSTED_PEER, IncludeMarker.mode());
		assertTrue(IncludeMarker.isBelieved(request("10.1.2.3", null, null, "id"), false));
		assertFalse(IncludeMarker.isBelieved(request("203.0.113.7", null, null, "id"), false));

		FCConfig.setProperty(IncludeMarker.MODE_PROPERTY, " ANY ");
		assertTrue(IncludeMarker.isBelieved(request("203.0.113.7", null, null, "id"), false));

		FCConfig.setProperty(IncludeMarker.MODE_PROPERTY, "sometimes");
		assertEquals("an unknown value is the safe one", IncludeMarker.Mode.VERIFIED, IncludeMarker.mode());
		assertFalse(IncludeMarker.isBelieved(request("10.1.2.3", null, null, "id"), false));
	}

	@Test
	public void theProofsAreNeverRelayed() {
		assertFalse(FCUtils.isIncludedHeader(FCHeaders.X_FRONTCACHE_SELF));
		assertFalse(FCUtils.isIncludedHeader(FCHeaders.X_FRONTCACHE_INCLUDE_PROOF));
	}

	@Test
	public void aClientsMarkerIsNeverRelayedInAnySpelling() {
		// the node puts its own under the lower-case name; a client's, kept in its own spelling, would ride beside it
		for (String name : new String[] { FCHeaders.X_FRONTCACHE_REQUEST_ID, "X-Frontcache-Request-Id",
				FCHeaders.X_FRONTCACHE_INCLUDE_LEVEL, "X-FRONTCACHE-INCLUDE-LEVEL" })
			assertFalse(name, FCUtils.isIncludedHeader(name));
	}

	@Test
	public void aForgeryIsCounted() {
		long before = IncludeMarker.forgedCount();
		IncludeMarker.forged();
		assertEquals(before + 1, IncludeMarker.forgedCount());
	}
}
