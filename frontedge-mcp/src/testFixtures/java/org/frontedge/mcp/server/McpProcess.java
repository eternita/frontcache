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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** The installed launcher as a process, driven as a client drives it. Every stdout line must be a JSON-RPC message. */
public final class McpProcess implements AutoCloseable {

	public static final String INITIALIZE = """
			{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},\
			"clientInfo":{"name":"test","version":"0"}}}""";
	public static final String INITIALIZED = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}";
	public static final String LIST = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{}}";

	private static final ObjectMapper JSON = new ObjectMapper();

	private final Process process;
	private final Path stderr;
	private final BufferedReader stdout;
	private final List<String> lines = new ArrayList<>();

	public McpProcess(Path stderr, Map<String, String> environment, String... args) throws IOException {
		this.stderr = stderr;
		List<String> command = new ArrayList<>(List.of(System.getProperty("frontedge.mcp.launcher")));
		command.addAll(List.of(args));
		ProcessBuilder builder = new ProcessBuilder(command).redirectError(stderr.toFile());
		builder.environment().put("JAVA_HOME", System.getProperty("java.home"));
		builder.environment().putAll(environment);
		process = builder.start();
		stdout = process.inputReader(StandardCharsets.UTF_8);
	}

	public void handshake() throws Exception {
		assertEquals("frontedge-mcp", ask(INITIALIZE).at("/result/serverInfo/name").asText());
		send(INITIALIZED);
	}

	public void send(String message) throws IOException {
		OutputStream in = process.getOutputStream();
		in.write((message + "\n").getBytes(StandardCharsets.UTF_8));
		in.flush();
	}

	public JsonNode ask(String request) throws Exception {
		send(request);
		String line = CompletableFuture.supplyAsync(this::readLine).get(20, TimeUnit.SECONDS);
		assertNotNull("the server ended: " + log(), line);
		JsonNode answer = message(line);
		assertEquals(JSON.readTree(request).get("id"), answer.get("id"));
		return answer;
	}

	/** The {@code result} of a tool call; its text block is checked to be the same JSON as the structured one. */
	public JsonNode call(String tool, Map<String, Object> arguments) throws Exception {
		JsonNode result = ask(JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", 3, "method", "tools/call",
				"params", Map.of("name", tool, "arguments", arguments)))).get("result");
		if (result.has("structuredContent"))
			assertEquals(result.get("structuredContent"), JSON.readTree(result.at("/content/0/text").asText()));
		return result;
	}

	private String readLine() {
		try {
			return stdout.readLine();
		} catch (IOException e) {
			throw new java.io.UncheckedIOException(e);
		}
	}

	/** Closes stdin, checks what is left on stdout, and returns the exit status. */
	public int endOfInput() throws Exception {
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
		JsonNode message = JSON.readTree(line);
		assertEquals("not a JSON-RPC message: " + line, "2.0", message.path("jsonrpc").asText());
		return message;
	}

	/** Everything it wrote to stdout so far. */
	public String output() {
		return String.join("\n", lines);
	}

	public String log() throws IOException {
		return Files.readString(stderr);
	}

	@Override
	public void close() {
		process.destroyForcibly();
	}
}
