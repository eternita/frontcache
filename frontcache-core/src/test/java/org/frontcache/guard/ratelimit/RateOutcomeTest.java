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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.frontcache.guard.GuardConfigException;
import org.junit.Test;

/** {@code count-if=} as written (2.16.0): what parses, what it counts, and the spelling a bucket's identity uses. */
public class RateOutcomeTest {

	private static RateOutcome parse(String value) {
		return RateOutcome.parse(value, "rate:3/1m count-if=" + value);
	}

	@Test
	public void aStatusCountsThatStatusOnly() {
		RateOutcome outcome = parse("status:404");
		assertEquals(RateOutcome.STATUS, outcome.kind());
		assertEquals("status:404", outcome.id());
		assertTrue(outcome.matches(404, false));
		assertFalse(outcome.matches(200, false));
		assertFalse(outcome.matches(410, true));
		assertFalse("an unread status is nothing", outcome.matches(-1, false));
	}

	@Test
	public void aListAndAClassAreOneSpellingEach() {
		assertEquals("status:401,403", parse("status:403,401").id());
		assertEquals("status:400-499", parse("status:4xx").id());
		assertEquals("a class and its codes are one identity", parse("status:4xx").id(), parse("status:404,4XX").id());
		assertEquals("status:301-303,404", parse("status:301,302,303,404").id());

		RateOutcome clientErrors = parse("status:4xx");
		assertTrue(clientErrors.matches(400, false));
		assertTrue(clientErrors.matches(499, false));
		assertFalse(clientErrors.matches(399, false));
		assertTrue(parse("status:3xx").matches(302, false));
		assertTrue(parse("status:2xx").matches(204, false));
	}

	@Test
	public void aMissCountsMissesWhateverTheStatus() {
		RateOutcome miss = parse("miss");
		assertEquals(RateOutcome.MISS, miss.kind());
		assertEquals("miss", miss.id());
		assertTrue(miss.matches(200, true));
		assertTrue(miss.matches(-1, true));
		assertFalse(miss.matches(200, false));
	}

	@Test
	public void aServerErrorIsRefused() {
		// counting the origin's failures against its clients would refuse everyone during an outage
		for (String value : new String[] { "status:500", "status:503", "status:5xx", "status:404,502" })
			refused(value, "outage");
	}

	@Test
	public void whatIsNotAStatusOrAnOutcomeIsRefused() {
		refused("status:199", "out of range");
		refused("status:600", "out of range");
		refused("status:1xx", "out of range");
		refused("status:", "needs a status");
		refused("status:404,", "empty status");
		refused("status:abc", "not a status");
		refused("status:40x", "not a status");
		refused("hit", "unknown count-if");
		refused("", "unknown count-if");
	}

	private static void refused(String value, String because)
	{
		try {
			parse(value);
			fail("count-if=" + value + " was accepted");
		} catch (GuardConfigException e) {
			assertTrue("'" + e.getMessage() + "' says why (" + because + ")", e.getMessage().contains(because));
		}
	}

}
