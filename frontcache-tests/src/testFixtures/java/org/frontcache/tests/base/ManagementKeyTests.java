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
package org.frontcache.tests.base;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Map;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.frontcache.client.FrontCacheClient;
import org.frontcache.io.ActionResponse;
import org.frontcache.io.GetGuardConfigActionResponse;
import org.frontcache.io.GetKeyInfoActionResponse;
import org.frontcache.io.GetManagementKeysActionResponse;
import org.frontcache.io.PutToCacheActionResponse;
import org.frontcache.io.ReloadManagementKeysActionResponse;
import org.frontcache.io.SetConfigActionResponse;
import org.frontcache.tests.TestConfig;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

/**
 * Named, scoped management keys (2.17.0) on a running node - ApiKeyTests' twin. The node's home gets a
 * {@code conf/management-keys.conf} for the test and loses it after; the master key ({@code test-api-key-localhost})
 * works throughout.
 *
 * <ul>
 * <li>a {@code cms} key ({@code invalidate}) invalidates a tag and is refused {@code filter=*}, {@code set-config} and
 * {@code put-to-cache} - each an ERROR naming the key and the scope;</li>
 * <li>a {@code metrics} key scrapes {@code /fc-metrics} and is refused the dashboard stream (403);</li>
 * <li>a key rotates by rewriting the file under the running node - no call, no restart.</li>
 * </ul>
 */
public abstract class ManagementKeyTests extends TestsBase {

	static final String CMS = "fck_e2e_cms_0123456789abcdef0123456789abcdef0123456789abcdef";
	static final String CMS_NEXT = "fck_e2e_cms_next_0123456789abcdef0123456789abcdef0123456789ab";
	static final String METRICS = "fck_e2e_metrics_0123456789abcdef0123456789abcdef0123456789abc";

	static final String VIEWER = "fck_e2e_viewer_0123456789abcdef0123456789abcdef0123456789abcd";

	/** The node's {@code ManagementKeys.RECHECK_MILLIS}, and some. */
	private static final long RECHECK_WAIT_MILLIS = 5_000L + 1_500L;

	public abstract String getFrontCacheBaseURLLocalhost();

	/** The node's FRONTCACHE_HOME directory name under frontcache-tests. */
	protected abstract String homeName();

	/** Whether the node serves /fc-metrics and the dashboard stream - the standalone node does, the filter webapp not. */
	protected boolean servesMetricsAndStream() {
		return true;
	}

	private File keysFile;

	private FrontCacheClient master;

	@Before
	public void setUp() throws Exception {
		super.setUp();
		keysFile = new File(System.getProperty(TestConfig.FRONTCACHE_TEST_PROJECT_DIR_KEY) + "/" + homeName()
				+ "/conf/management-keys.conf");
		master = new FrontCacheClient(getFrontCacheBaseURLLocalhost(), ApiKeys.TEST_API_KEY_LOCALHOST);
		writeKeys("cms     | invalidate | " + hash(CMS) + "\n"
				+ "metrics | metrics    | " + hash(METRICS) + "\n"
				+ "viewer  | read       | " + hash(VIEWER) + "\n");
	}

	@After
	public void tearDown() throws Exception {
		Files.deleteIfExists(keysFile.toPath());
		ReloadManagementKeysActionResponse back = master.reloadManagementKeys();
		Assert.assertEquals("the node is back to its api-key alone", "absent", back.getFileState());
		super.tearDown();
	}

	private void writeKeys(String content) throws Exception {
		Files.write(keysFile.toPath(), content.getBytes(StandardCharsets.UTF_8));
		ReloadManagementKeysActionResponse loaded = master.reloadManagementKeys();
		Assert.assertTrue("keys file refused: " + loaded.getErrors(), loaded.isApplied());
	}

	static String hash(String secret) throws Exception {
		return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
				.digest(secret.getBytes(StandardCharsets.UTF_8)));
	}

	private static void assertScopeRefusal(ActionResponse response, String key, String scope) {
		Assert.assertNotNull(response);
		Assert.assertEquals(ActionResponse.RESPONSE_STATUS_ERROR, response.getResponseStatus());
		Assert.assertTrue("denied=scope: " + response.getErrorDescription(), response.isScopeDenied());
		Assert.assertEquals(key, response.getKeyName());
		Assert.assertEquals(scope, response.getRequiredScope());
	}

	@Test
	public void aCmsKeyInvalidatesATagAndNothingMore() throws Exception {
		FrontCacheClient cms = new FrontCacheClient(getFrontCacheBaseURLLocalhost(), CMS);

		// read as the base answer: InvalidateActionResponse has no no-argument constructor to parse into
		ActionResponse tag = cms.call(Map.of("action", "invalidate", "filter", "e2e-tag"), ActionResponse.class);
		Assert.assertEquals("OK", tag.getResponseStatus());

		assertScopeRefusal(cms.call(Map.of("action", "invalidate", "filter", "*"), ActionResponse.class),
				"cms", "cache");
		assertScopeRefusal(cms.call(Map.of("action", "set-config", "file", "dynamic-urls", "content", "x"),
				SetConfigActionResponse.class), "cms", "config");
		assertScopeRefusal(cms.call(Map.of("action", "put-to-cache", "key", "/e2e-planted", "webResponse", "{}"),
				PutToCacheActionResponse.class), "cms", "cache");
		assertScopeRefusal(cms.call(Map.of("action", "get-cache-state"), ActionResponse.class), "cms", "read");

		GetKeyInfoActionResponse info = cms.getKeyInfo();
		Assert.assertEquals("cms", info.getName());
		Assert.assertEquals(java.util.List.of("invalidate"), info.getScopes());

		Assert.assertEquals("the master key is unaffected", "OK", master.getCacheStateActionResponse().getResponseStatus());
	}

	/** A rule file is masked for whoever asks (2.17.0), and a masked view is never written - by the master key either. */
	@Test
	public void aRuleFileIsMaskedWhenAskedAndTheViewIsNotWritten() throws Exception {
		FrontCacheClient viewer = new FrontCacheClient(getFrontCacheBaseURLLocalhost(), VIEWER);
		for (String action : java.util.List.of("get-guard-config", "get-bots-config", "get-dynamic-urls-config",
				"get-fallbacks-config", "get-resilience-configs"))
		{
			// the fields a view adds are the same on each: read as one of the five
			GetGuardConfigActionResponse view = viewer.call(Map.of("action", action, "redacted", "true"),
					GetGuardConfigActionResponse.class);
			Assert.assertEquals(action, "OK", view.getResponseStatus());
			Assert.assertEquals(action, Boolean.TRUE, view.getRedacted());
			Assert.assertNotNull(action, view.getMasked());
			Assert.assertNotNull(action, view.getCommentsMasked());
			Assert.assertNull(action, viewer.call(Map.of("action", action), GetGuardConfigActionResponse.class).getRedacted());
		}

		String before = master.getGuardConfig();
		SetConfigActionResponse refused = master.call(Map.of("action", "set-config", "file", "guard-rules", "content",
				before + "\ne2e-view | header:X-Auth~<fc-redacted> | allow\n"), SetConfigActionResponse.class);
		Assert.assertEquals("ERROR", refused.getResponseStatus());
		Assert.assertTrue(refused.getValidationErrors().toString(), refused.getValidationErrors().get(0).contains("redaction marker"));
		Assert.assertEquals(before, master.getGuardConfig());
	}

	@Test
	public void aMetricsKeyScrapesAndIsRefusedTheStream() throws Exception {
		org.junit.Assume.assumeTrue("this node maps neither /fc-metrics nor the stream", servesMetricsAndStream());
		try (CloseableHttpClient http = HttpClients.createDefault())
		{
			HttpGet scrape = new HttpGet(getFrontCacheBaseURLLocalhost() + "fc-metrics");
			scrape.addHeader("Authorization", "Bearer " + METRICS);
			Assert.assertEquals("a metrics key scrapes", 200, (int) http.execute(scrape, ClassicHttpResponse::getCode));

			HttpGet stream = new HttpGet(getFrontCacheBaseURLLocalhost() + "fc-dashboard.stream");
			stream.addHeader("Authorization", "Bearer " + METRICS);
			Assert.assertEquals("a metrics key is refused the stream", 403,
					(int) http.execute(stream, ClassicHttpResponse::getCode));

			HttpGet wrong = new HttpGet(getFrontCacheBaseURLLocalhost() + "fc-metrics");
			wrong.addHeader("Authorization", "Bearer not-a-key");
			Assert.assertEquals(401, (int) http.execute(wrong, ClassicHttpResponse::getCode));
		}
	}

	/** Rotation: the file rewritten under the running node, picked up without a call or a restart. */
	@Test
	public void aKeyRotatesByRewritingTheFile() throws Exception {
		String until = LocalDate.now(ZoneOffset.UTC).plusDays(7).toString();
		Files.write(keysFile.toPath(), ("cms | invalidate | " + hash(CMS_NEXT) + " | previous=" + hash(CMS)
				+ " until=" + until + "\n").getBytes(StandardCharsets.UTF_8));
		Thread.sleep(RECHECK_WAIT_MILLIS);

		FrontCacheClient next = new FrontCacheClient(getFrontCacheBaseURLLocalhost(), CMS_NEXT);
		FrontCacheClient old = new FrontCacheClient(getFrontCacheBaseURLLocalhost(), CMS);
		Assert.assertEquals("the new secret works, unasked", "cms", next.getKeyInfo().getName());
		GetKeyInfoActionResponse viaOld = old.getKeyInfo();
		Assert.assertEquals("the old one too, until its day", "cms", viaOld.getName());
		Assert.assertTrue(viaOld.isViaPrevious());

		GetManagementKeysActionResponse report = master.getManagementKeys();
		Assert.assertEquals("loaded", report.getFileState());
		org.frontcache.io.ManagementKeyEntry cms = report.getKeys().stream().filter(k -> "cms".equals(k.getName()))
				.findFirst().orElseThrow();
		Assert.assertTrue("what step 3 of a rotation watches", cms.getPreviousLastUsed() > 0);
		Assert.assertEquals(until, cms.getPreviousUntil());

		Files.write(keysFile.toPath(), ("cms | invalidate | " + hash(CMS_NEXT) + "\n").getBytes(StandardCharsets.UTF_8));
		Thread.sleep(RECHECK_WAIT_MILLIS);
		GetKeyInfoActionResponse refused = old.getKeyInfo();
		Assert.assertEquals("the old secret is refused at its next use", ActionResponse.RESPONSE_STATUS_ERROR,
				refused.getResponseStatus());
		Assert.assertEquals("cms", next.getKeyInfo().getName());
		Assert.assertEquals("master", master.getKeyInfo().getName());
	}
}
