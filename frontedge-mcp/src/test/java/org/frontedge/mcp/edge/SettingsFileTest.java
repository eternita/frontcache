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
package org.frontedge.mcp.edge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.frontcache.client.FrontCacheClient;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SettingsFileTest {

	private static final String SECRET = "s3cret";
	private static final String EDGE = "edges = [ { url = \"http://a:9080\" } ]\n";

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	@Test
	public void eachEdgeHasItsOwnKeyOrTheSharedOne() throws IOException {
		Settings settings = read("""
				edges = [
				  { label = "us-1", url = "http://10.0.1.5:9080", apiKey = ${?FC_MCP_KEY_US1} }
				  { url = "http://10.0.2.5:9080/" }
				]
				apiKey           = ${?FRONTCACHE_API_KEY}
				allow            = [ ]
				require-read-key = true
				""", Map.of("FC_MCP_KEY_US1", "one", "FRONTCACHE_API_KEY", "shared", "npm_config_//x/:_y", "not a path"));
		assertTrue(settings.requireReadKey());
		assertEquals(List.of("us-1", "10.0.2.5:9080"), settings.edges().stream().map(Edge::label).toList());
		assertEquals(List.of(fingerprint("one"), fingerprint("shared")),
				settings.edges().stream().map(edge -> edge.client().keyFingerprint()).toList());
	}

	@Test
	public void theFileIsRefusedWholeAndTheLineIsNamed() throws IOException {
		refused("edges = [ { url = \"http://a:9080\" } ]\nrequire-read-kye = true", "line 2: unknown key 'require-read-kye'");
		refused("edges = [\n{ url = \"http://a:9080\", key = \"" + SECRET + "\" }\n]", "line 2: unknown key 'key'");
		refused("edges = [\n{ url = \"http://a:9080\" }\n{ url = \"http://A:9080/\" }\n]", "line 3: the edge is listed a second time");
		refused("edges = [\n{ label = x, url = \"http://a:9080\" }\n{ label = x, url = \"http://b:9080\" }\n]", "line 3: the label x");
		refused("edges = [ { label = all, url = \"http://a:9080\" } ]", "names every edge");
		refused("edges = [ { label = \"a b\", url = \"http://a:9080\" } ]", "a label is");
		refused("edges = [ { label = x } ]", "no url");
		refused("edges = [ { url = \"http://user:" + SECRET + "@a:9080\" } ]", "carries credentials");
		refused("edges = [ { url = \"http://a:9080\", apiKey = \"\" } ]", "apiKey must be");
		refused("edges = [ { url = \"http://a:9080\", apiKey = ${NOT_SET} } ]", "is not set");
		refused("edges = [ ]", "at least one");
		refused("apiKey = \"" + SECRET + "\"", "has no edges");
		refused("edges = [ { url = \"http://a:9080\", apiKey = \"" + SECRET + "\" ]", "is not HOCON");
		refused("edges = [ { url = \"http://a:9080\" } ]\nrequire-read-key = maybe", "line 2: require-read-key must be");
	}

	/** One accepted in silence is one its operator believes is on. */
	@Test
	public void onlyASwitchThereIsIsAccepted() throws IOException {
		assertTrue(read(EDGE + "allow = [ content ]", Map.of()).allowsContent());
		assertFalse(read(EDGE, Map.of()).allowsContent());
		refused(EDGE + "allow = [ write ]", "line 2: what may be allowed is");
		assertEquals(List.of("invalidate", "config"), read(EDGE + "allow = [ content, config, invalidate ]", Map.of()).changes());
		assertEquals(List.of(), read(EDGE + "allow = [ content ]", Map.of()).changes());
		refused(EDGE + "allow = [ all ]", "line 2: what may be allowed is");
	}

	/** It would leave no edge to change, and an operator who believes either is on. */
	@Test
	public void aRequiredReadKeyAndAChangeAreNotAllowedTogether() throws IOException {
		refused(EDGE + "allow = [ config ]\nrequire-read-key = true", "line 3: require-read-key");
		assertTrue(read(EDGE + "allow = [ content ]\nrequire-read-key = true", Map.of()).requireReadKey());
	}

	@Test
	public void theCommandLineNeverWidensWhatTheFileDecided() throws IOException {
		assertTrue(SettingsFile.read(file(EDGE), Map.of(), Set.of("content")).allowsContent());
		Path decided = file(EDGE + "allow = [ ]");
		String message = assertThrows(IllegalArgumentException.class,
				() -> SettingsFile.read(decided, Map.of(), Set.of("content"))).getMessage();
		assertTrue(message, message.contains("line 2: the file sets allow"));
	}

	@Test
	public void aFileEveryUserCanReadIsRefused() throws IOException {
		Path file = file("edges = [ { url = \"http://a:9080\" } ]");
		Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
		String message = assertThrows(IllegalArgumentException.class, () -> SettingsFile.read(file, Map.of(), Set.of())).getMessage();
		assertTrue(message, message.contains("chmod 600"));
	}

	private void refused(String content, String reason) throws IOException {
		String message = assertThrows(content, IllegalArgumentException.class, () -> read(content, Map.of())).getMessage();
		assertTrue(message, message.contains(reason));
		assertFalse(message, message.contains(SECRET));
	}

	private Settings read(String content, Map<String, String> environment) throws IOException {
		return SettingsFile.read(file(content), environment, Set.of());
	}

	private Path file(String content) throws IOException {
		Path file = Files.writeString(folder.newFile().toPath(), content);
		return Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
	}

	private static String fingerprint(String key) {
		return new FrontCacheClient("http://a", key).keyFingerprint();
	}
}
