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
package org.frontcache.console;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;
import java.util.Map;

import org.eclipse.jetty.ee10.webapp.WebAppContext;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Named management keys on the console's screens (2.17.0), rendered over stub nodes: one edge's key is {@code read}
 * only ({@code viewer-console}), the other's is {@code master}. The Edges page names each key and its scopes; the
 * read-only edge's write actions are off with the reason, and a write aimed at it never reaches it; a scope refusal
 * the node makes anyway is shown as what it is.
 */
public class ManagementKeyScreensTest {

	private static final String USER = "admin";
	private static final String PASSWORD = "pw-of-the-key-screens";

	@ClassRule
	public static TemporaryFolder folder = new TemporaryFolder();

	private static PluginsScreenTest.Node readOnly;
	private static PluginsScreenTest.Node full;
	private static Server jetty;
	private static String console;
	private static String previousConfig;

	private static final HttpClient HTTP = HttpClient.newHttpClient();

	private static final String NODE_STATS = """
			{"action":"get-node-stats","responseStatus":"OK","modules":["alerts"],"plugins":[
			 {"id":"alerts","name":"Alerts","pluginApi":1,"kinds":["observe","manage"],"state":"started",
			  "source":"bundled","config":"alerts.conf","configStatus":"ok"}]}""";

	@BeforeClass
	public static void startConsole() throws Exception {
		assumeTrue("FRONTCACHE_CONFIG is set in this environment and would win", null == System.getenv("FRONTCACHE_CONFIG"));

		readOnly = new PluginsScreenTest.Node(Map.of(
				"get-key-info", """
						{"action":"get-key-info","responseStatus":"OK","keyed":true,"name":"viewer-console","scopes":["read"]}""",
				"get-node-stats", NODE_STATS,
				"set-config", """
						{"action":"set-config","responseStatus":"ERROR","denied":"scope","keyName":"viewer-console",
						 "requiredScope":"config","errorDescription":"Management key 'viewer-console' does not have the 'config' scope this call needs."}"""));
		full = new PluginsScreenTest.Node(Map.of(
				"get-key-info", """
						{"action":"get-key-info","responseStatus":"OK","keyed":true,"name":"master","scopes":["all"]}""",
				"get-node-stats", NODE_STATS,
				"invalidate", "{\"action\":\"invalidate\",\"responseStatus\":\"OK\"}"));

		File conf = folder.newFile("frontcache-console.conf");
		Files.writeString(conf.toPath(), """
				frontcache.console {
				  urls = ["%s", "%s"]
				  apiKey = "key-of-the-key-screens"
				  user = %s
				  password = "%s"
				  config-editing = true
				  edge-editing = false
				}
				""".formatted(readOnly.url(), full.url(), USER, PASSWORD), StandardCharsets.UTF_8);
		previousConfig = System.getProperty("org.frontcache.console.config");
		System.setProperty("org.frontcache.console.config", conf.getAbsolutePath());

		jetty = new Server();
		ServerConnector connector = new ServerConnector(jetty);
		connector.setHost("127.0.0.1");
		connector.setPort(0);
		jetty.addConnector(connector);
		WebAppContext webapp = ConsoleJettyServer.webApp(new File("src/main/webapp").getAbsolutePath(), "/", "");
		webapp.setTempDirectory(folder.newFolder("jetty"));
		jetty.setHandler(webapp);
		jetty.start();
		console = "http://127.0.0.1:" + connector.getLocalPort();
	}

	@AfterClass
	public static void stopConsole() throws Exception {
		if (null != jetty)
			jetty.stop();
		for (PluginsScreenTest.Node node : new PluginsScreenTest.Node[] { readOnly, full })
			if (null != node)
				node.server.stop(0);
		if (null == previousConfig)
			System.clearProperty("org.frontcache.console.config");
		else
			System.setProperty("org.frontcache.console.config", previousConfig);
	}

	@Before
	public void forgetCalls() {
		readOnly.calls.clear();
		full.calls.clear();
	}

	private static String basic() {
		return "Basic " + Base64.getEncoder().encodeToString((USER + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
	}

	private static String get(String path) throws Exception {
		HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(console + path))
				.header("Authorization", basic()).GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
		assertEquals(response.body(), 200, response.statusCode());
		return response.body();
	}

	private static String post(String path, Map<String, String> params) throws Exception {
		StringBuilder body = new StringBuilder();
		params.forEach((name, value) -> body.append(body.isEmpty() ? "" : "&")
				.append(URLEncoder.encode(name, StandardCharsets.UTF_8)).append('=')
				.append(URLEncoder.encode(value, StandardCharsets.UTF_8)));
		HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(console + path))
				.header("Authorization", basic()).header("Origin", console)
				.header("Content-Type", "application/x-www-form-urlencoded")
				.POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(),
				HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
		return response.body();
	}

	private static String label(PluginsScreenTest.Node node) {
		return node.url().replace("http://", "").replace("/", "");
	}

	@Test
	public void theEdgesPageNamesEachKeyAndItsScopes() throws Exception {
		String page = get("/edges");

		assertTrue(page, page.contains("key &#039;viewer-console&#039;: read"));
		assertTrue(page.contains("key &#039;master&#039; (front-cache.api-key): every scope"));
		assertFalse("never the key", page.contains("key-of-the-key-screens"));
	}

	@Test
	public void aReadKeysEdgeHasNoReloadAndSaysWhy() throws Exception {
		String page = get("/plugins");

		assertEquals("Reload config is offered on the full key's edge only", 1,
				page.split("action=\"plugins-reload\"", -1).length - 1);
		assertTrue(page.contains("Reload config is off - this console&#039;s key &#039;viewer-console&#039; has no"
				+ " &#039;config&#039; scope on " + label(readOnly)));
	}

	@Test
	public void aWriteToAReadKeysEdgeNeverReachesIt() throws Exception {
		String page = post("/cache-invalidation", Map.of("invalidate", "", "filter", "/product/1", "edge", readOnly.url()));

		assertTrue(page, page.contains("this console&#039;s key &#039;viewer-console&#039; has no &#039;invalidate&#039;"));
		assertTrue("refused by the console, the node is not asked", readOnly.callsOf("invalidate").isEmpty());

		post("/cache-invalidation", Map.of("invalidate", "", "filter", "/product/1", "edge", full.url()));
		assertEquals(1, full.callsOf("invalidate").size());
	}

	@Test
	public void theConfigEditorHasNoSaveOnAReadKeysEdge() throws Exception {
		String page = get("/guard-configs");

		assertTrue(page.contains("Saving to this node is off - this console&#039;s key &#039;viewer-console&#039; has no"
				+ " &#039;config&#039; scope"));
		assertEquals("Save is offered on the full key's edge only", 1, page.split("fc-config-save\"", -1).length - 1);
	}
}
