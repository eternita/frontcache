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
package org.frontcache.agent;

import static org.junit.Assert.assertEquals;

import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.sun.net.httpserver.HttpServer;

/**
 * What {@link FrontCacheAgentCluster} sends a node, read off the wire. {@code removeFromCacheAll()} once sent no filter
 * value at all - a node reads that as an empty filter, which empties the in-memory tier and nothing on disk - where the
 * core's {@code FrontCacheCluster} sends {@code *}.
 */
public class FrontCacheAgentClusterTest {

	private HttpServer node;
	private final List<String> bodies = Collections.synchronizedList(new ArrayList<String>());
	private FrontCacheAgentCluster cluster;

	@Before
	public void setUp() throws Exception {
		node = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		node.createContext("/", exchange -> {
			// decoded as the node's servlet container decodes a form: %2A is *
			bodies.add(URLDecoder.decode(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8),
					StandardCharsets.UTF_8));
			byte[] answer = "{\"responseStatus\":\"OK\",\"action\":\"invalidate\"}".getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(200, answer.length);
			exchange.getResponseBody().write(answer);
			exchange.close();
		});
		node.start();
		cluster = new FrontCacheAgentCluster(new FrontCacheAgent("http://127.0.0.1:" + node.getAddress().getPort(), "KEY"));
	}

	@After
	public void tearDown() {
		cluster.close();
		node.stop(0);
	}

	@Test
	public void removeFromCacheAllAsksEachNodeToEmptyItself() {
		cluster.removeFromCacheAll();
		assertEquals(List.of("action=invalidate&filter=*"), bodies);
	}

	@Test
	public void removeFromCacheSendsTheFilterAsGiven() {
		cluster.removeFromCache("product-42");
		assertEquals(List.of("action=invalidate&filter=product-42"), bodies);
	}
}
