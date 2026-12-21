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
package org.frontcache.console.model;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.frontcache.io.ActionResponse;
import org.frontcache.io.GetKeyInfoActionResponse;
import org.frontcache.io.ScopeDeniedActionResponse;
import org.junit.Test;

/**
 * What the console makes of an edge's {@code get-key-info}: only a named key that lists its scopes disables anything;
 * an older node's ping is "scopes unknown", never "every scope confirmed".
 */
public class EdgeKeyTest {

	private static GetKeyInfoActionResponse named(String name, String... scopes) {
		GetKeyInfoActionResponse answer = new GetKeyInfoActionResponse();
		answer.setKeyed(true);
		answer.setName(name);
		answer.setScopes(List.of(scopes));
		return answer;
	}

	@Test
	public void aNamedKeyLacksWhatItDoesNotList() {
		EdgeKey key = EdgeKey.of("http://fc-us-1:443/", "fc-us-1:443", named("viewer-console", "read"));

		assertEquals(EdgeKey.NAMED, key.getState());
		assertFalse(key.lacks("read"));
		assertTrue(key.lacks("config"));
		assertEquals("this console's key 'viewer-console' has no 'config' scope on fc-us-1:443", key.reasonFor("config"));
		assertNull(key.reasonFor("read"));
	}

	@Test
	public void allLacksNothing() {
		EdgeKey key = EdgeKey.of("u", "e", named("ops", "all"));
		for (String scope : EdgeKey.SCOPES)
			assertFalse(scope, key.lacks(scope));
	}

	@Test
	public void masterLacksNothing() {
		EdgeKey key = EdgeKey.of("u", "e", named("master", "all"));
		assertEquals(EdgeKey.MASTER, key.getState());
		assertTrue(key.getLacks().isEmpty());
	}

	/** A ping from an older node: one key, scopes unknown - nothing disabled, nothing confirmed. */
	@Test
	public void anOlderNodeIsLegacyAndDisablesNothing() {
		GetKeyInfoActionResponse legacy = new GetKeyInfoActionResponse();
		legacy.setKeyed(true);
		legacy.setLegacy(true);
		EdgeKey key = EdgeKey.of("u", "e", legacy);

		assertEquals(EdgeKey.LEGACY, key.getState());
		assertTrue(key.getLacks().isEmpty());
		assertTrue(key.getSummary().contains("scopes unknown"));
		assertTrue(key.getScopes().isEmpty());
	}

	@Test
	public void unreachableRefusedAndOpenDisableNothing() {
		GetKeyInfoActionResponse refused = new GetKeyInfoActionResponse();
		refused.setResponseStatus(ActionResponse.RESPONSE_STATUS_ERROR);
		GetKeyInfoActionResponse open = new GetKeyInfoActionResponse();

		assertEquals(EdgeKey.UNREACHABLE, EdgeKey.of("u", "e", null).getState());
		assertEquals(EdgeKey.REFUSED, EdgeKey.of("u", "e", refused).getState());
		assertEquals(EdgeKey.OPEN, EdgeKey.of("u", "e", open).getState());
		for (EdgeKey key : List.of(EdgeKey.of("u", "e", null), EdgeKey.of("u", "e", refused), EdgeKey.of("u", "e", open)))
			assertTrue(key.getLacks().isEmpty());
	}

	/** A refusal the node made anyway is said as what it is - never as a failed save. */
	@Test
	public void aNodesScopeRefusalIsReworded() {
		assertEquals("this console's key 'cms' has no 'config' scope on fc-us-1:443",
				EdgeKey.scopeRefusal(new ScopeDeniedActionResponse("set-config", "cms", "config"), "fc-us-1:443"));
		assertTrue(EdgeKey.scopeRefusal(new ScopeDeniedActionResponse("x", "cms", "master"), "e")
				.contains("only that node's front-cache.api-key"));

		ActionResponse other = new ActionResponse();
		other.setResponseStatus(ActionResponse.RESPONSE_STATUS_ERROR);
		assertNull(EdgeKey.scopeRefusal(other, "e"));
	}
}
