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
package org.frontedge.mcp;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.frontcache.core.FCHeaders;

import com.sun.net.httpserver.HttpServer;

/** A management endpoint that answers each action with the body it was given for it, and any other with a ping. */
public final class FakeNode implements AutoCloseable {

	public static final String PING = "{\"action\":\"ping\",\"responseStatus\":\"OK\",\"errorDescription\":null}";

	public static final String STATS = "{\"action\":\"get-node-stats\",\"responseStatus\":\"OK\",\"version\":\"2.17.0\","
			+ "\"aFieldOfANewerNode\":1,\"plugins\":[{\"id\":\"alerts\",\"state\":\"started\"}]}";

	/** As the answer to an action: the node takes the call and the connection ends without one. */
	public static final String SILENCE = "";

	private final HttpServer server;
	private final List<Map<String, String>> requests = new CopyOnWriteArrayList<>();

	/** The sorted keys {@code get-cached-keys} pages over; without them it answers as any other action does. */
	private volatile List<String> keys;

	private volatile int scrapeStatus = 404;
	private volatile String scrape = "Not Found";

	public FakeNode(Map<String, String> answers) throws IOException {
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/frontcache-io", exchange -> {
			Map<String, String> params = params(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
			requests.add(params);
			// a node that knows the masked view has an answer of its own for it, "<action> redacted"
			String text = answers.getOrDefault(params.get("action") + ("true".equals(params.get("redacted")) ? " redacted" : ""),
					answers.getOrDefault(params.get("action"), PING));
			if (null != keys && "get-cached-keys".equals(params.get("action"))) {
				List<String> rest = keys.stream().filter(key -> null == params.get("after")
						|| 0 < key.compareTo(params.get("after"))).toList();
				List<String> page = rest.subList(0, Math.min(rest.size(), Integer.parseInt(params.get("limit"))));
				exchange.getResponseHeaders().add(FCHeaders.X_FRONTCACHE_KEYS_COUNT, String.valueOf(page.size()));
				exchange.getResponseHeaders().add(FCHeaders.X_FRONTCACHE_KEYS_MORE, String.valueOf(page.size() < rest.size()));
				text = String.join("\n", page) + "\n";
			}
			if (SILENCE.equals(text)) {
				exchange.close();
				return;
			}
			byte[] body = text.getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(200, body.length);
			exchange.getResponseBody().write(body);
			exchange.close();
		});
		server.createContext("/fc-metrics", exchange -> {
			byte[] body = scrape.getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(scrapeStatus, body.length);
			exchange.getResponseBody().write(body);
			exchange.close();
		});
		server.start();
	}

	/** What {@code /fc-metrics} answers; a 404 until this is called. */
	public FakeNode scraped(int status, String body) {
		scrapeStatus = status;
		scrape = body;
		return this;
	}

	/** A 2.17.0 node where this server's key is a named one with these scopes, answering these actions too. */
	public static FakeNode withKey(String scopes, Map<String, String> answers) throws IOException {
		Map<String, String> all = new LinkedHashMap<>(Map.of("get-node-stats", STATS, "get-key-info", key("mcp-ops", scopes)));
		all.putAll(answers);
		return new FakeNode(all);
	}

	/** The answer to {@code get-key-info}. */
	public static String key(String name, String scopes) {
		return "{\"action\":\"get-key-info\",\"responseStatus\":\"OK\",\"keyed\":true,\"name\":\"" + name
				+ "\",\"scopes\":[\"" + scopes.replace(",", "\",\"") + "\"]}";
	}

	public FakeNode holding(List<String> cachedKeys) {
		keys = cachedKeys.stream().sorted().toList();
		return this;
	}

	private static Map<String, String> params(String form) {
		Map<String, String> params = new LinkedHashMap<>();
		for (String pair : form.split("&")) {
			String[] nameAndValue = pair.split("=", 2);
			params.put(nameAndValue[0], URLDecoder.decode(nameAndValue[1], StandardCharsets.UTF_8));
		}
		return params;
	}

	/** What was asked of it, without what list-edges and the key check ask. */
	public List<Map<String, String>> requests() {
		return requests.stream().filter(request -> !List.of("get-key-info", "get-node-stats").contains(request.get("action")))
				.toList();
	}

	public List<Map<String, String>> everyRequest() {
		return List.copyOf(requests);
	}

	public String url() {
		return "http://127.0.0.1:" + server.getAddress().getPort();
	}

	@Override
	public void close() {
		server.stop(0);
	}
}
