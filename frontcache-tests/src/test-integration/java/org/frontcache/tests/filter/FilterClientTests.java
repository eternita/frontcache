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

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;

import org.frontcache.io.ActionResponse;
import org.frontcache.io.GetGuardConfigActionResponse;
import org.frontcache.tests.TestConfig;
import org.frontcache.tests.base.ClientTests;
import org.junit.Assert;
import org.junit.Test;

public class FilterClientTests extends ClientTests {


	@Override
	public String getFrontCacheBaseURLLocalhost() {
		return getFilterBaseURLLocalhost();
	}

	@Override
	public String getFrontCacheBaseURLLoopback() {
		return getFilterBaseURLLoopback();
	}

	/** the filter node carries the slow-lane rule FilterGuardSlowLaneTests exercises (2.15.0) */
	@Override
	protected boolean nodeShipsGuardRules() {
		return true;
	}

	@Override
	protected String expectedGuardConfigMarker() {
		return "slow-filter-e2e";
	}

	/**
	 * conf/guard-rules.conf is optional, and a node without one must answer get-guard-config with a
	 * clean ERROR, not a blown-up action: FCConfig signals a missing file by throwing a
	 * RuntimeException, which a handler catching only IOException let through.
	 *
	 * Neither e2e node runs without the file any more (this one needs the slow-lane rule), so the
	 * file is moved aside for the one call. Reading the raw file is not a reload, so the rules the
	 * node is running are untouched; the restore is in a finally because the file is checked in.
	 */
	@Test
	public void guardConfigActionAnswersAMissingFileWithACleanError() throws Exception {
		Path conf = Paths.get(System.getProperty(TestConfig.FRONTCACHE_TEST_PROJECT_DIR_KEY),
				"FRONTCACHE_HOME_FILTER", "conf");
		Path file = conf.resolve("guard-rules.conf");
		Path aside = conf.resolve("guard-rules.conf.e2e-aside");

		Assert.assertTrue("expected the checked-in file at " + file, Files.isRegularFile(file));

		Files.move(file, aside, StandardCopyOption.ATOMIC_MOVE);
		try {
			GetGuardConfigActionResponse response = frontcacheClient.getGuardConfigActionResponse();

			Assert.assertNotNull("the action must answer either way", response);
			Assert.assertEquals("no guard-rules.conf on this node, so: a clean error",
					ActionResponse.RESPONSE_STATUS_ERROR, response.getResponseStatus());
			Assert.assertEquals("guard-rules.conf not found", response.getErrorDescription());
			Assert.assertNull(response.getGuardConfig());
		} finally {
			Files.move(aside, file, StandardCopyOption.ATOMIC_MOVE);
		}
	}

	/** this node's bots.conf is deliberately left bare-keyword-only */
	@Override
	protected String expectedBotsConfigMarker() {
		return "bare-keyword-only format";
	}

}
