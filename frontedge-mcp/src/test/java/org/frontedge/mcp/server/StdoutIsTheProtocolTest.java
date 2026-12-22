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
package org.frontedge.mcp.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.frontedge.mcp.FakeNode;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The installed launcher as a process, driven as a client drives it. One stdout line that is not an MCP message ends a
 * client's session, and the first unreachable edge - which logs an ERROR - is what would write one.
 */
public class StdoutIsTheProtocolTest {

	private static final String KEY = "fck_0123456789-a-key-no-output-may-hold";

	private static final String INITIALIZE = """
			{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},\
			"clientInfo":{"name":"test","version":"0"}}}""";
	private static final String INITIALIZED = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}";
	private static final String LIST = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{}}";
	private static final String CALL = "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
			+ "\"params\":{\"name\":\"list-edges\",\"arguments\":{}}}";

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private final ObjectMapper json = new ObjectMapper();
	private FakeNode node;
	private Process process;
	private Path stderr;
	private BufferedReader stdout;
	private final List<String> lines = new ArrayList<>();

	@Before
	public void startNode() throws IOException {
		node = new FakeNode(Map.of());
	}

	@After
	public void stop() {
		node.close();
		if (null != process)
			process.destroyForcibly();
	}

	@Test
	public void aWholeSessionWithAnUnreachableEdge() throws Exception {
		launch(node.url() + " http://127.0.0.1:1");
		assertEquals("frontedge-mcp", ask(INITIALIZE).at("/result/serverInfo/name").asText());
		send(INITIALIZED);

		JsonNode tools = ask(LIST).at("/result/tools");
		assertEquals(1, tools.size());
		assertEquals("list-edges", tools.at("/0/name").asText());
		assertTrue(tools.at("/0/annotations/readOnlyHint").asBoolean());

		JsonNode result = ask(CALL).get("result");
		JsonNode structured = result.get("structuredContent");
		assertFalse(structured.get("complete").asBoolean(true));
		assertEquals("ok", structured.at("/edges/0/outcome").asText());
		assertEquals("unreachable", structured.at("/edges/1/outcome").asText());
		assertEquals("the text block is the same JSON", structured, json.readTree(result.at("/content/0/text").asText()));

		assertEquals(0, endOfInput());
		String log = Files.readString(stderr);
		assertTrue("the unreachable edge's ERROR is on stderr: " + log, log.contains("ERROR"));
		assertFalse("the key is in the log", log.contains(KEY));
		assertFalse("the key is in an answer", String.join("\n", lines).contains(KEY));
	}

	/** What a client that speaks both revisions asks first: any prompt error sends it to the handshake. */
	@Test
	public void theDiscoverProbeIsAnsweredWithAnError() throws Exception {
		launch(node.url());
		assertNotNull(ask("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"server/discover\",\"params\":{}}").get("error"));
		assertNotNull(ask(INITIALIZE).get("result"));
	}

	/** The SDK never answers a request sent before the handshake; the process must not wait for it. */
	@Test
	public void theProcessEndsWithItsInputWhateverIsPending() throws Exception {
		launch(node.url());
		assertNotNull(ask(INITIALIZE).get("result"));
		send(LIST);   // no notifications/initialized
		assertEquals(0, endOfInput());
	}

	@Test
	public void aRefusedStartSaysWhyOnStderrOnly() throws Exception {
		launch("ftp://example.com");
		assertEquals(2, endOfInput());
		assertTrue(Files.readString(stderr).contains("entry 1"));

		launch(node.url(), "--allow-write");
		assertEquals(2, endOfInput());
		assertTrue(Files.readString(stderr).contains("takes no arguments"));
	}

	private void launch(String edges, String... args) throws IOException {
		List<String> command = new ArrayList<>(List.of(System.getProperty("frontedge.mcp.launcher")));
		command.addAll(List.of(args));
		stderr = folder.newFile().toPath();
		ProcessBuilder builder = new ProcessBuilder(command).redirectError(stderr.toFile());
		builder.environment().put("JAVA_HOME", System.getProperty("java.home"));
		builder.environment().put("FRONTCACHE_EDGES", edges);
		builder.environment().put("FRONTCACHE_API_KEY", KEY);
		process = builder.start();
		stdout = process.inputReader(StandardCharsets.UTF_8);
	}

	private void send(String message) throws IOException {
		OutputStream in = process.getOutputStream();
		in.write((message + "\n").getBytes(StandardCharsets.UTF_8));
		in.flush();
	}

	private JsonNode ask(String request) throws Exception {
		send(request);
		String line = CompletableFuture.supplyAsync(this::readLine).get(20, TimeUnit.SECONDS);
		assertNotNull("the server ended: " + Files.readString(stderr), line);
		JsonNode answer = message(line);
		assertEquals(json.readTree(request).get("id"), answer.get("id"));
		return answer;
	}

	private String readLine() {
		try {
			return stdout.readLine();
		} catch (IOException e) {
			throw new java.io.UncheckedIOException(e);
		}
	}

	/** Closes stdin, checks what is left on stdout, and returns the exit status. */
	private int endOfInput() throws Exception {
		try {
			process.getOutputStream().close();
		} catch (IOException alreadyEnded) {
			// a refused start may be gone first
		}
		assertTrue("still running after its input ended", process.waitFor(10, TimeUnit.SECONDS));
		for (String line = readLine(); null != line; line = readLine())
			message(line);
		return process.exitValue();
	}

	private JsonNode message(String line) throws IOException {
		lines.add(line);
		JsonNode message = json.readTree(line);
		assertEquals("not a JSON-RPC message: " + line, "2.0", message.path("jsonrpc").asText());
		return message;
	}
}
