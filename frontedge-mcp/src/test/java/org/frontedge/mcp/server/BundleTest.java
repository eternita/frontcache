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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarFile;

import org.frontedge.mcp.edge.Settings;
import org.frontedge.mcp.edge.SettingsFile;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** What ships: the bundle's tree as {@code installDist} lays it out, and the jar that is published. */
public class BundleTest {

	private static final Path BUNDLE = Path.of(System.getProperty("frontedge.mcp.launcher")).getParent().getParent();

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	/**
	 * An application that has no config of its own refuses to start. With a {@code frontcache.properties} in a jar beside
	 * it, it would start with every default - and answer its management API to anyone.
	 */
	@Test
	public void thePublishedJarIsNoNodesConfig() throws Exception {
		File jar = BUNDLE.resolve("lib/frontedge-mcp-" + System.getProperty("frontedge.mcp.version") + ".jar").toFile();
		try (JarFile entries = new JarFile(jar)) {
			assertNull(entries.getEntry("frontcache.properties"));
		}
		assertTrue(Files.isRegularFile(BUNDLE.resolve("lib/launcher/frontcache.properties")));
	}

	@Test
	public void theSampleConfigIsReadAndChangesNothing() throws Exception {
		Path sample = folder.getRoot().toPath().resolve("frontedge-mcp.conf");
		Files.copy(BUNDLE.resolve("conf/frontedge-mcp.conf"), sample, StandardCopyOption.COPY_ATTRIBUTES);
		Settings settings = SettingsFile.read(sample, Map.of("FRONTCACHE_API_KEY", "k"), Set.of());
		assertEquals(2, settings.edges().size());
		assertEquals(Set.of(), settings.allow());
	}

	/** The JVM writes its own warnings to stdout unless told otherwise - where they end the session. */
	@Test
	public void aWarningOfTheJvmIsNotOnStdout() throws Exception {
		Path archive = Files.writeString(folder.newFile("damaged.jsa").toPath(), "not an archive");
		try (McpProcess server = new McpProcess(folder.newFile().toPath(), Map.of("FRONTCACHE_EDGES", "http://127.0.0.1:1",
				"JAVA_OPTS", "-Xshare:auto -XX:SharedArchiveFile=" + archive))) {
			server.handshake();
			assertEquals(0, server.endOfInput());
			assertTrue("the JVM warned: " + server.log(), server.log().contains("[warning]"));
			assertFalse(server.output(), server.output().contains("[warning]"));
		}
	}
}
