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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

import org.frontcache.FCConfig;
import org.frontcache.core.ApiKey;
import org.frontcache.management.ManagementGate;
import org.frontcache.management.ManagementKeys;
import org.frontcache.management.ManagementKeysFile;
import org.frontcache.management.ScopeTable;
import org.frontcache.plugin.event.FcEvent;
import org.frontcache.plugin.event.ManagementCalled;
import org.frontcache.plugin.event.ManagementDenied;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import jakarta.servlet.http.HttpServletRequest;

/** {@code management.called} and {@code management.denied}: the key's name, the action, the scope - never the key. */
public class ManagementEventsTest {

	private static final String CMS = "fck_" + "d".repeat(64);

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private final String originalKey = FCConfig.getProperty(ApiKey.API_KEY_PROPERTY, "");
	private final List<FcEvent> received = Collections.synchronizedList(new ArrayList<>());
	private final PluginCounters counters = new PluginCounters();

	@Before
	public void setUp() throws Exception {
		FCConfig.setProperty(ApiKey.API_KEY_PROPERTY, "");
		File file = new File(folder.getRoot(), ManagementKeysFile.FILE_NAME);
		Files.write(file.toPath(), ("cms | invalidate | sha256:" + HexFormat.of().formatHex(java.security.MessageDigest
				.getInstance("SHA-256").digest(CMS.getBytes(StandardCharsets.UTF_8)))).getBytes(StandardCharsets.UTF_8));
		ManagementKeys.install(ManagementKeys.reading(file, Clock.systemUTC()));
		FcEventBus.subscribe("mk", FcEventBusTest.listener(Set.of(ManagementCalled.class, ManagementDenied.class),
				received::addAll), 10, counters);
	}

	@After
	public void tearDown() {
		FcEventBus.stopAll();
		ManagementKeys.install(null);
		FCConfig.setProperty(ApiKey.API_KEY_PROPERTY, originalKey);
	}

	private static HttpServletRequest call(String secret) {
		HttpServletRequest request = mock(HttpServletRequest.class);
		when(request.getHeader("Authorization")).thenReturn("Bearer " + secret);
		when(request.getRemoteAddr()).thenReturn("10.0.0.8");
		return request;
	}

	@Test
	public void aRefusalAndACallAreEventsNamingTheKey() throws Exception {
		ManagementGate.Decision refused = ManagementGate.check(call(CMS),
				ScopeTable.required("set-config", null, false), true);
		ManagementGate.Decision allowed = ManagementGate.check(call(CMS),
				ScopeTable.required("invalidate", "/product/1", false), true);
		ManagementGate.called(allowed, "invalidate", "invalidate", "OK");
		ManagementGate.check(call("fck_wrong"), ScopeTable.required("get-cache-state", null, false), true);

		FcEventBusTest.waitFor(() -> 3 == counters.delivered.sum());
		assertFalse(refused.allowed());

		ManagementDenied scope = (ManagementDenied) received.get(0);
		assertEquals("set-config", scope.action());
		assertEquals("cms", scope.key());
		assertEquals("config", scope.scope());
		assertEquals(ManagementDenied.SCOPE, scope.reason());
		assertEquals("10.0.0.8", scope.peer());

		ManagementCalled called = (ManagementCalled) received.get(1);
		assertEquals("invalidate", called.action());
		assertEquals("cms", called.key());
		assertEquals("OK", called.outcome());

		ManagementDenied credential = (ManagementDenied) received.get(2);
		assertEquals("none", credential.key());
		assertEquals(ManagementDenied.CREDENTIAL, credential.reason());

		for (FcEvent event : received)
			assertFalse(event.toString().contains(CMS));
	}
}
