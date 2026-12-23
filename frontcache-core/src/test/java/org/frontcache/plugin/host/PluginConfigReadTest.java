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
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import org.frontcache.FCConfig;
import org.frontcache.core.ApiKey;
import org.frontcache.io.FrontCacheIOServlet;
import org.frontcache.management.ManagementKeys;
import org.frontcache.management.ManagementKeysFile;
import org.frontcache.plugin.PluginManifest;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Who is shown what by {@code get-plugin-config} and the five core reads: the caller's scope decides a plugin's file,
 * the parameter a core one.
 */
public class PluginConfigReadTest {

	private static final String READ = "fck_" + "a".repeat(64);
	private static final String CONFIG = "fck_" + "c".repeat(64);
	private static final String MASTER = "the-master-secret";

	private static final String RAW = "declares { key = \"s3cr3t-value\" } # ours\n";
	private static final String MASKED = "declares { key = \"<fc-redacted>\" } # ours\n";

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private final String originalKey = FCConfig.getProperty(ApiKey.API_KEY_PROPERTY, "");
	private final String originalHome = System.getProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY);
	private final ByteArrayOutputStream body = new ByteArrayOutputStream();
	private File conf;

	@Before
	public void setUp() throws Exception {
		conf = folder.newFolder("home", "conf");
		write("frontcache.properties", "front-cache.default-domain=test.example.com\n");
		System.setProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY, conf.getParent());
		File keys = new File(folder.getRoot(), ManagementKeysFile.FILE_NAME);
		Files.writeString(keys.toPath(), "mcp | read | " + hash(READ) + "\nops | read, config | " + hash(CONFIG) + "\n");
		ManagementKeys.install(ManagementKeys.reading(keys, Clock.systemUTC()));
		ManagementKeys.get().reload();
		FCConfig.setProperty(ApiKey.API_KEY_PROPERTY, MASTER);

		List<URL> roots = new ArrayList<>();
		for (String[] plugin : new String[][] { { "declares", "secrets = declares.key\n" }, { "has-none", "secrets =\n" },
				{ "says-nothing", "" } })
		{
			File manifest = new File(folder.newFolder(plugin[0]), PluginManifest.RESOURCE);
			manifest.getParentFile().mkdirs();
			Files.writeString(manifest.toPath(), "id = " + plugin[0] + "\nclass = " + PluginConfigTest.Lenient.class.getName()
					+ "\nversion = 1.0.0\nplugin-api = 1\nkinds = manage\nconfig = " + plugin[0] + ".conf\n" + plugin[1]);
			roots.add(new File(folder.getRoot(), plugin[0]).toURI().toURL());
			write(plugin[0] + ".conf", RAW);
		}
		FrontcachePlugins.install(FrontcachePlugins.load(new URLClassLoader(roots.toArray(URL[]::new), getClass().getClassLoader())));
	}

	@After
	public void tearDown() {
		FrontcachePlugins.install(List.of());
		ManagementKeys.install(null);
		FCConfig.setProperty(ApiKey.API_KEY_PROPERTY, originalKey);
		if (null == originalHome)
			System.clearProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY);
		else
			System.setProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY, originalHome);
	}

	@Test
	public void aKeyThatMayWriteTheFileIsShownItUnlessItAsksForTheView() throws Exception {
		for (String key : List.of(MASTER, CONFIG))
		{
			for (String asked : new String[] { null, "false" })
			{
				JsonNode raw = plugin(key, "declares", asked);
				assertEquals(RAW, raw.get("pluginConfig").asText());
				assertFalse(raw.get("redacted").asBoolean());
				assertFalse("no view, nothing masked", raw.has("masked"));
			}
			for (String asked : new String[] { "true", "TRUE", "", "yes" })
				assertMasked(plugin(key, "declares", asked));
			assertEquals("raw is what it may have", RAW, plugin(key, "says-nothing", null).get("pluginConfig").asText());
		}
	}

	@Test
	public void aReadKeyIsShownTheViewWhateverItAsks() throws Exception {
		for (String asked : new String[] { null, "true", "false" })
			assertMasked(plugin(READ, "declares", asked));
	}

	@Test
	public void aNodeWithoutAKeyShowsNobodyTheFile() throws Exception {
		FCConfig.setProperty(ApiKey.API_KEY_PROPERTY, "");
		ManagementKeys.install(ManagementKeys.reading(new File(folder.getRoot(), "none"), Clock.systemUTC()));
		assertFalse(ApiKey.isConfigured());
		for (String asked : new String[] { null, "true", "false" })
			assertMasked(plugin(null, "declares", asked));
	}

	@Test
	public void unknownIsNotNone() throws Exception {
		JsonNode none = plugin(READ, "has-none", null);
		assertEquals("none", none.get("secrets").asText());
		assertEquals(RAW, none.get("pluginConfig").asText());
		assertTrue("the view of a file with no secrets is the file", none.get("redacted").asBoolean());

		for (String key : List.of(READ, MASTER))
		{
			JsonNode unknown = plugin(key, "says-nothing", "true");
			assertEquals("ERROR", unknown.get("responseStatus").asText());
			assertEquals("unknown", unknown.get("secrets").asText());
			assertEquals("says-nothing.conf", unknown.get("file").asText());
			assertTrue(unknown.get("pluginConfig").isNull());
			assertTrue(unknown.get("errorDescription").asText(), unknown.get("errorDescription").asText().contains("does not say which"));
			assertFalse(body.toString(StandardCharsets.UTF_8).contains("s3cr3t"));
		}
	}

	@Test
	public void aFileThatCannotBeMaskedAndOneThatIsNotThere() throws Exception {
		write("declares.conf", "declares { key = \"s3cr3t-value\"\n");
		JsonNode broken = plugin(READ, "declares", null);
		assertEquals("ERROR", broken.get("responseStatus").asText());
		assertTrue(broken.get("pluginConfig").isNull());
		assertFalse(body.toString(StandardCharsets.UTF_8).contains("s3cr3t"));
		assertTrue("the file is repaired by who may write it", plugin(CONFIG, "declares", null).get("pluginConfig").asText().contains("s3cr3t"));

		Files.delete(new File(conf, "declares.conf").toPath());
		JsonNode absent = plugin(READ, "declares", null);
		assertEquals("OK", absent.get("responseStatus").asText());
		assertTrue(absent.get("pluginConfig").isNull());
		assertTrue(absent.get("redacted").asBoolean());
	}

	@Test
	public void commentsAreDroppedWhenAsked() throws Exception {
		assertEquals("declares { key = \"<fc-redacted>\" } #\n", answer(READ, "action", "get-plugin-config", "plugin", "declares",
				"comments", "drop").get("pluginConfig").asText());
	}

	@Test
	public void aCoreFileIsMaskedForWhoeverAsksAndForNobodyElse() throws Exception {
		String rules = "# ours\ndirect | !header:X-Origin-Auth~s3cr3t | reject:403\n";
		String fallbacks = "/a a.html https://user:s3cr3t@o.example/a\n";
		write("guard-rules.conf", rules);
		write("bots.conf", "ours | header:X-Token~s3cr3t | bot\n");
		write("fallbacks.conf", fallbacks);
		write("dynamic-urls.conf", "# https://user:s3cr3t@h/\n^/x$\n");
		write("resilience.properties", "# https://user:s3cr3t@h/\na=1\n");
		for (String[] read : new String[][] { { "get-guard-config", "guardConfig" }, { "get-bots-config", "botsConfig" },
				{ "get-fallbacks-config", "fallbacksConfig" }, { "get-dynamic-urls-config", "dynamicURLsConfig" },
				{ "get-resilience-configs", "resilienceConfig" } })
		{
			for (String key : List.of(READ, MASTER))
			{
				JsonNode raw = answer(key, "action", read[0]);
				assertTrue(read[0], raw.get(read[1]).asText().contains("s3cr3t"));
				assertFalse(raw.has("redacted"));

				JsonNode view = answer(key, "action", read[0], "redacted", "true");
				assertTrue(view.get("redacted").asBoolean());
				assertTrue(read[0], view.get(read[1]).asText().contains("<fc-redacted>"));
				assertEquals(1, view.get("masked").size() + view.get("commentsMasked").asInt());
				assertFalse(read[0], body.toString(StandardCharsets.UTF_8).contains("s3cr3t"));
			}
		}
		assertEquals("# ours\ndirect | !header:X-Origin-Auth~<fc-redacted> | reject:403\n",
				answer(READ, "action", "get-guard-config", "redacted", "true").get("guardConfig").asText());
	}

	private void assertMasked(JsonNode answer) {
		assertEquals("OK", answer.get("responseStatus").asText());
		assertEquals(MASKED, answer.get("pluginConfig").asText());
		assertTrue(answer.get("redacted").asBoolean());
		assertEquals("declared", answer.get("secrets").asText());
		assertEquals("[\"declares.key\"]", answer.get("masked").toString());
		assertEquals(0, answer.get("commentsMasked").asInt());
		assertFalse(body.toString(StandardCharsets.UTF_8).contains("s3cr3t"));
	}

	private JsonNode plugin(String key, String plugin, String redacted) throws Exception {
		return null == redacted ? answer(key, "action", "get-plugin-config", "plugin", plugin)
				: answer(key, "action", "get-plugin-config", "plugin", plugin, "redacted", redacted);
	}

	private JsonNode answer(String key, String... parameters) throws Exception {
		HttpServletRequest request = mock(HttpServletRequest.class);
		if (null != key)
			when(request.getHeader("Authorization")).thenReturn("Bearer " + key);
		when(request.getMethod()).thenReturn("GET");
		when(request.getRemoteAddr()).thenReturn("10.0.0.7");
		for (int i = 0; i < parameters.length; i += 2)
			when(request.getParameter(parameters[i])).thenReturn(parameters[i + 1]);
		HttpServletResponse response = mock(HttpServletResponse.class);
		when(response.getOutputStream()).thenReturn(new ServletOutputStream() {
			@Override public void write(int b) { body.write(b); }
			@Override public boolean isReady() { return true; }
			@Override public void setWriteListener(WriteListener listener) { }
		});
		body.reset();
		new FrontCacheIOServlet() {
			private static final long serialVersionUID = 1L;

			void get() throws Exception {
				doGet(request, response);
			}
		}.get();
		return new ObjectMapper().readTree(body.toByteArray());
	}

	private void write(String file, String content) throws Exception {
		Files.writeString(new File(conf, file).toPath(), content);
	}

	private static String hash(String secret) throws Exception {
		return "sha256:" + HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
				.digest(secret.getBytes(StandardCharsets.UTF_8)));
	}
}
