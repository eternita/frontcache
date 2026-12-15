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
package org.frontcache.tests.filter;

import static org.frontcache.tests.standalone.SlowLaneE2e.HOLD_MILLIS;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.UUID;

import org.frontcache.tests.TestConfig;
import org.frontcache.tests.base.TestsBase;
import org.frontcache.tests.standalone.SlowLaneE2e;
import org.frontcache.tests.standalone.SlowLaneE2e.Answer;
import org.frontcache.tests.standalone.SlowLaneE2e.Line;
import org.junit.Test;

/**
 * The slow lane in filter mode (2.15.0, phase D2 of the guard slow-down). A held request comes back by an ASYNC
 * dispatch - the one way back into a filter chain the Servlet spec allows - so it is served only if FrontCacheFilter is
 * mapped for ASYNC (this webapp's web.xml) and the chain of that dispatch reaches the application: a page from the
 * application, a page from the cache, and a page whose include (a request of its own to this node, never held) is
 * resolved inside the dispatch.
 *
 * The rule is scoped to /common/slow-filter/ in FRONTCACHE_HOME_FILTER/conf/guard-rules.conf.
 */
public class FilterGuardSlowLaneTests extends TestsBase {

	private static final String BASE = TestConfig.FRONTCACHE_FILTER_TEST_BASE_URI_LOCALHOST;
	private static final String HOME = "FRONTCACHE_HOME_FILTER";

	@Test
	public void aHeldRequestComesBackThroughTheFilterAndIsServed() throws Exception
	{
		String marker = UUID.randomUUID().toString();
		Answer answer = SlowLaneE2e.get(BASE + "common/slow-filter/a.jsp?m=" + marker);

		assertEquals(200, answer.status);
		assertTrue("the application's page, got: " + answer.body, answer.body.contains("slow-filter"));
		assertTrue("served after " + answer.elapsedMillis + " ms - the rule holds " + HOLD_MILLIS,
				HOLD_MILLIS - 50 <= answer.elapsedMillis);

		List<Line> lines = SlowLaneE2e.toplevelLines(HOME, marker, 1);
		assertEquals("one request, one line: " + lines, 1, lines.size());
		assertTrue(lines.get(0).text, lines.get(0).text.endsWith(" \"slow-filter-e2e:delayed\" \"-\""));
		assertTrue(lines.get(0).text, HOLD_MILLIS - 50 <= lines.get(0).runtimeMillis);
	}

	@Test
	public void aHeldRequestIsServedFromTheCache() throws Exception
	{
		String marker = UUID.randomUUID().toString();
		Answer first = SlowLaneE2e.get(BASE + "common/slow-filter/cached.jsp?m=" + marker);
		Answer second = SlowLaneE2e.get(BASE + "common/slow-filter/cached.jsp?m=" + marker);

		for (Answer answer : new Answer[] { first, second })
		{
			assertEquals(200, answer.status);
			assertTrue("the page, got: " + answer.body, answer.body.contains("slow-filter-cached"));
			assertTrue("served after " + answer.elapsedMillis + " ms", HOLD_MILLIS - 50 <= answer.elapsedMillis);
		}

		List<Line> lines = SlowLaneE2e.toplevelLines(HOME, marker, 2);
		assertEquals("two requests, two lines: " + lines, 2, lines.size());
		assertEquals("the first from the application: " + lines, "dynamic", lines.get(0).isCached);
		assertEquals("the second from the cache: " + lines, "from-cache", lines.get(1).isCached);
	}

	@Test
	public void aHeldPageResolvesItsIncludeInTheDispatchWithoutHoldingIt() throws Exception
	{
		Answer page = SlowLaneE2e.get(BASE + "common/slow-filter/inc.jsp");

		assertEquals(200, page.status);
		assertTrue("the page and its include, got: " + page.body,
				page.body.contains("slow-filter-page") && page.body.contains("slow-filter-fragment"));
		assertTrue("the page is held: " + page, HOLD_MILLIS - 50 <= page.elapsedMillis);
		assertTrue("the include is not - held once, not twice: " + page, page.elapsedMillis < 2 * HOLD_MILLIS - 100);
	}
}
