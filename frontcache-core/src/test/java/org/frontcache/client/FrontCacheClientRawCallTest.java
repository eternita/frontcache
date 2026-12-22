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
package org.frontcache.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.sun.net.httpserver.HttpServer;

/** {@link FrontCacheClient#callRaw}: the answer as it arrived, and silence as an exception. */
public class FrontCacheClientRawCallTest {

	private HttpServer server;
	private volatile int status = 200;
	private volatile String body = "";
	private volatile long delayMillis;
	private volatile String path;
	private volatile String form;
	private volatile String authorization;
	private FrontCacheClient client;

	@Before
	public void setUp() throws Exception {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/", exchange -> {
			path = exchange.getRequestURI().getPath();
			form = URLDecoder.decode(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8),
					StandardCharsets.UTF_8);
			authorization = exchange.getRequestHeaders().getFirst("Authorization");
			try {
				Thread.sleep(delayMillis);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(status, bytes.length);
			exchange.getResponseBody().write(bytes);
			exchange.close();
		});
		server.start();
		client = new FrontCacheClient("http://127.0.0.1:" + server.getAddress().getPort(), "KEY");
	}

	@After
	public void tearDown() {
		server.stop(0);
	}

	@Test
	public void theBodyIsUntouchedWhateverItIs() throws Exception {
		body = "{\"a\": 1,\n \"aFieldOfANewerNode\": \"\u017elu\u0165ou\u010dk\u00fd\"}\n";
		assertEquals(new FrontCacheClient.RawAnswer(200, body), client.callRaw(Map.of("action", "ping"), 1000, 100));
		assertEquals("action=ping", form);
		assertEquals("Bearer KEY", authorization);

		status = 502;
		body = "<html>Bad Gateway</html>";
		assertEquals(new FrontCacheClient.RawAnswer(502, body), client.callRaw(Map.of("action", "ping"), 1000, 100));
	}

	@Test
	public void aParameterIsSentAsUtf8() throws Exception {
		client.callRaw(Map.of("key", "/\u017e"), 1000, 100);
		assertEquals("key=/\u017e", form);
	}

	@Test
	public void silenceIsAnException() throws Exception {
		delayMillis = 1000;
		assertThrows(SocketTimeoutException.class, () -> client.callRaw(Map.of("action", "ping"), 100, 100));
		assertThrows(IOException.class, () -> new FrontCacheClient("http://127.0.0.1:1", "KEY")
				.callRaw(Map.of("action", "ping"), 100, 100));
	}

	@Test
	public void anAnswerOverTheLimitIsNotReadAsAShorterOne() throws Exception {
		body = "x".repeat(100);
		assertEquals(body, client.callRaw(Map.of("action", "ping"), 1000, 100).body());
		body = "x".repeat(5_000_000);
		assertThrows(FrontCacheClient.AnswerTooLargeException.class, () -> client.callRaw(Map.of("action", "ping"), 1000, 100));
		body = "after it";
		assertEquals(body, client.callRaw(Map.of("action", "ping"), 1000, 100).body());
	}

	@Test
	public void theScrapeIsReadWithTheKey() throws Exception {
		status = 404;
		body = "Prometheus export is not enabled";
		assertEquals(new FrontCacheClient.RawAnswer(404, body), client.metricsRaw(1000, 100));
		assertEquals("/fc-metrics", path);
		assertEquals("Bearer KEY", authorization);
	}
}
