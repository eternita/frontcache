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
package org.frontcache.console.auth;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.junit.After;
import org.junit.Test;

/** An audit event records, beside each edge's outcome, the NAME of the key sent it - never the key (2.17.0). */
public class EdgeKeyNamesTest {

	@After
	public void tearDown() {
		EdgeKeyNames.clear();
	}

	@Test
	public void anEventCarriesTheKeyNamePerEdge() {
		EdgeKeyNames.record("http://fc-us-1:9080", "console");

		ConsoleAuditEvent event = ConsoleAuditEvent.of("cache.invalidate")
				.edge("http://fc-us-1:9080/", ConsoleAuditor.OK)
				.edge("http://fc-us-2:9080/", ConsoleAuditor.REFUSED)
				.build();

		assertEquals("console", event.edgeKeys().get("http://fc-us-1:9080/"));
		assertFalse("an edge whose key name is not known yet is left out",
				event.edgeKeys().containsKey("http://fc-us-2:9080/"));
	}
}
