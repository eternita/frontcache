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
package org.frontcache.io;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Clock;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.frontcache.FCConfig;
import org.frontcache.core.ApiKey;
import org.frontcache.management.ManagementGate;
import org.frontcache.management.ManagementKeys;
import org.frontcache.management.ManagementKeysFile;
import org.frontcache.metrics.FcMetricsServlet;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * {@code /frontcache-io}, {@code /fc-metrics} and the stream with named keys: a scope refusal is an ERROR naming the
 * key and the scope (HTTP 200 on the management API, 403 on the other two), a wrong key is today's answer, and an
 * un-keyed node refuses put-to-cache.
 */
public class ManagementScopeServletTest {

	private static final String CMS = "fck_" + "a".repeat(64);
	private static final String PROMETHEUS = "fck_" + "b".repeat(64);
	private static final String CONSOLE = "fck_" + "c".repeat(64);

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private final String originalKey = FCConfig.getProperty(ApiKey.API_KEY_PROPERTY, "");
	private File file;
	private final ObjectMapper json = new ObjectMapper();

	private final ByteArrayOutputStream body = new ByteArrayOutputStream();
	private final int[] error = {0};
	private String errorMessage;
	private HttpServletResponse resp;

	@Before
	public void setUp() throws Exception {
		FCConfig.setProperty(ApiKey.API_KEY_PROPERTY, "");
		file = new File(folder.getRoot(), ManagementKeysFile.FILE_NAME);
		ManagementKeys.install(ManagementKeys.reading(file, Clock.systemUTC()));
		ManagementGate.reset();

		resp = mock(HttpServletResponse.class);
		ServletOutputStream out = new ServletOutputStream() {
			@Override public void write(int b) { body.write(b); }
			@Override public boolean isReady() { return true; }
			@Override public void setWriteListener(WriteListener listener) { }
		};
		when(resp.getOutputStream()).thenReturn(out);
		doAnswer(inv -> { error[0] = inv.getArgument(0); errorMessage = inv.getArgument(1); return null; })
				.when(resp).sendError(anyInt(), anyString());
	}

	@After
	public void tearDown() {
		ManagementKeys.install(null);
		FCConfig.setProperty(ApiKey.API_KEY_PROPERTY, originalKey);
	}

	private void keys(String content) throws Exception {
		Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
		ManagementKeys.get().reload();
	}

	private static String hash(String secret) throws Exception {
		return "sha256:" + HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
				.digest(secret.getBytes(StandardCharsets.UTF_8)));
	}

	private static HttpServletRequest call(String secret, Map<String, String> parameters) {
		HttpServletRequest request = mock(HttpServletRequest.class);
		if (null != secret)
			when(request.getHeader("Authorization")).thenReturn("Bearer " + secret);
		when(request.getRemoteAddr()).thenReturn("10.0.0.7");
		for (Map.Entry<String, String> parameter : parameters.entrySet())
			when(request.getParameter(parameter.getKey())).thenReturn(parameter.getValue());
		return request;
	}

	private Map<?, ?> answer(String secret, String... parameters) throws Exception {
		Map<String, String> map = new HashMap<>();
		for (int i = 0; i < parameters.length; i += 2)
			map.put(parameters[i], parameters[i + 1]);
		body.reset();
		new FrontCacheIOServlet().doGet(call(secret, map), resp);
		return json.readValue(body.toByteArray(), Map.class);
	}

	@Test
	public void aKeyWithoutTheScopeIsRefusedNamingKeyAndScope() throws Exception {
		keys("cms | invalidate | " + hash(CMS));

		Map<?, ?> refused = answer(CMS, "action", "set-config", "file", "guard-rules", "content", "x");
		assertEquals("ERROR", refused.get("responseStatus"));
		assertEquals("scope", refused.get("denied"));
		assertEquals("cms", refused.get("keyName"));
		assertEquals("config", refused.get("requiredScope"));
		assertTrue(String.valueOf(refused.get("errorDescription")).contains("'cms'"));
		assertTrue(String.valueOf(refused.get("errorDescription")).contains("'config'"));
		assertFalse(body.toString(StandardCharsets.UTF_8).contains(CMS));
	}

	@Test
	public void anInvalidateKeyCannotEmptyTheNodeOrStoreIntoIt() throws Exception {
		keys("cms | invalidate | " + hash(CMS));

		assertEquals("cache", answer(CMS, "action", "invalidate", "filter", "*").get("requiredScope"));
		assertEquals("cache", answer(CMS, "action", "purge").get("requiredScope"));
		assertEquals("cache", answer(CMS, "action", "put-to-cache", "key", "/x", "webResponse", "{}").get("requiredScope"));
	}

	@Test
	public void aWrongKeyIsTodaysAccessDeniedUnchanged() throws Exception {
		keys("cms | invalidate | " + hash(CMS));

		Map<?, ?> refused = answer("fck_wrong", "action", "get-cache-state");
		assertEquals("ERROR", refused.get("responseStatus"));
		assertEquals(new AccessDeniedActionResponse().getErrorDescription(), refused.get("errorDescription"));
		assertNull("a wrong key is told nothing about keys", refused.get("denied"));
		assertNull(refused.get("keyName"));
	}

	/** An older console parses this into the answer it expected, and reads an error - never a success. */
	@Test
	public void aScopeRefusalParsesIntoAnyAnswerAsAnError() throws Exception {
		keys("cms | invalidate | " + hash(CMS));
		answer(CMS, "action", "reload-guard-rules");

		ReloadGuardRulesActionResponse typed = json.readValue(body.toByteArray(), ReloadGuardRulesActionResponse.class);
		assertEquals(ActionResponse.RESPONSE_STATUS_ERROR, typed.getResponseStatus());
		assertTrue(typed.isScopeDenied());
		assertEquals("cms", typed.getKeyName());
	}

	@Test
	public void getKeyInfoNamesTheCallersKey() throws Exception {
		keys("console | read, config | " + hash(CONSOLE) + "\ncms | invalidate | " + hash(CMS));

		Map<?, ?> info = answer(CONSOLE, "action", "get-key-info");
		assertEquals("OK", info.get("responseStatus"));
		assertEquals("console", info.get("name"));
		assertEquals(List.of("read", "config"), info.get("scopes"));
		assertEquals(Boolean.TRUE, info.get("keyed"));

		assertEquals("cms", answer(CMS, "action", "get-key-info").get("name"));
	}

	@Test
	public void getManagementKeysNeedsReadAndQuotesNoHash() throws Exception {
		FCConfig.setProperty(ApiKey.API_KEY_PROPERTY, "the-master-secret");
		keys("console | read | " + hash(CONSOLE) + "\ncms | invalidate | " + hash(CMS));

		assertEquals("read", answer(CMS, "action", "get-management-keys").get("requiredScope"));

		Map<?, ?> report = answer(CONSOLE, "action", "get-management-keys");
		assertEquals("OK", report.get("responseStatus"));
		assertEquals("loaded", report.get("fileState"));
		List<?> keys = (List<?>) report.get("keys");
		assertEquals(3, keys.size());
		assertEquals("master", ((Map<?, ?>) keys.get(0)).get("name"));
		String text = body.toString(StandardCharsets.UTF_8);
		for (String secret : List.of(CMS, CONSOLE, "the-master-secret"))
		{
			assertFalse(text.contains(secret));
			assertFalse(text.contains(hash(secret).substring(7)));
		}
	}

	@Test
	public void reloadManagementKeysSaysWhyItRefused() throws Exception {
		FCConfig.setProperty(ApiKey.API_KEY_PROPERTY, "the-master-secret");
		keys("cms | invalidate | " + hash(CMS));
		Files.write(file.toPath(), "cms | invalidate, purge | x".getBytes(StandardCharsets.UTF_8));

		Map<?, ?> refused = answer("the-master-secret", "action", "reload-management-keys");
		assertEquals("ERROR", refused.get("responseStatus"));
		assertEquals(Boolean.FALSE, refused.get("applied"));
		assertEquals(1, refused.get("keys"));
		assertTrue(String.valueOf(refused.get("errors")).contains("line 1"));
	}

	/** put-to-cache stores what visitors are served: an un-keyed node - usually one by accident - refuses it. */
	@Test
	public void anUnkeyedNodeRefusesPutToCache() throws Exception {
		assertFalse(ApiKey.isConfigured());

		Map<?, ?> refused = answer(null, "action", "put-to-cache", "key", "/x", "webResponse", "{}");
		assertEquals("ERROR", refused.get("responseStatus"));
		assertTrue(String.valueOf(refused.get("errorDescription")).contains("requires a configured API key"));
	}

	/** Every other call stays open on an un-keyed node, as it always was. */
	@Test
	public void anUnkeyedNodeIsStillOpenForTheRest() throws Exception {
		Map<?, ?> info = answer(null, "action", "get-key-info");
		assertEquals("OK", info.get("responseStatus"));
		assertEquals(Boolean.FALSE, info.get("keyed"));
		assertEquals("ping", answer(null, "action", "no-such-action").get("action"));
	}

	@Test
	public void theMasterKeyReachesEverything() throws Exception {
		FCConfig.setProperty(ApiKey.API_KEY_PROPERTY, "the-master-secret");
		keys("cms | invalidate | " + hash(CMS));

		Map<?, ?> info = answer("the-master-secret", "action", "get-key-info");
		assertEquals("master", info.get("name"));
		assertEquals(List.of("all"), info.get("scopes"));
	}

	@Test
	public void theMeterCountsByKeyAndResult() throws Exception {
		keys("cms | invalidate | " + hash(CMS));

		answer(CMS, "action", "get-key-info");
		answer(CMS, "action", "set-config");
		answer("wrong", "action", "ping");

		assertEquals(1, ManagementGate.count("cms\u0000allowed"));
		assertEquals(1, ManagementGate.count("cms\u0000denied-scope"));
		assertEquals(1, ManagementGate.count("none\u0000denied-credential"));
	}

	// ---- /fc-metrics and the stream ------------------------------------------------------------------------

	@Test
	public void aMetricsKeyScrapesAndAnInvalidateKeyIsForbidden() throws Exception {
		keys("prometheus | metrics | " + hash(PROMETHEUS) + "\ncms | invalidate | " + hash(CMS));

		new FcMetricsServlet() {
			private static final long serialVersionUID = 1L;
			{
				doGet(call(CMS, Map.of()), resp);
			}
		};
		assertEquals(403, error[0]);
		assertTrue(errorMessage.contains("'cms'"));

		error[0] = 0;
		new FcMetricsServlet() {
			private static final long serialVersionUID = 1L;
			{
				doGet(call("wrong", Map.of()), resp);
			}
		};
		assertEquals("a wrong key is still the 401", 401, error[0]);
	}

	@Test
	public void aMetricsKeyIsRefusedTheStream() throws Exception {
		keys("prometheus | metrics | " + hash(PROMETHEUS) + "\nconsole | read | " + hash(CONSOLE));

		assertFalse(org.frontcache.core.FCUtils.isAuthorizedApiKeyHeader(call(PROMETHEUS, Map.of())));
		assertTrue(org.frontcache.core.FCUtils.isAuthorizedApiKeyHeader(call(CONSOLE, Map.of())));
	}

	@Test
	public void anUnkeyedNodeStillRefusesTheStream() {
		assertFalse(org.frontcache.core.FCUtils.isAuthorizedApiKeyHeader(call(null, Map.of())));
	}
}
