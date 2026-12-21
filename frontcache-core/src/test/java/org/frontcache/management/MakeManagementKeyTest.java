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
package org.frontcache.management;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.List;

import org.junit.Test;

/** The key-making main: a generated secret and the line that carries its hash - one the node accepts. */
public class MakeManagementKeyTest {

	@Test
	public void itPrintsASecretAndTheLineWithItsHash() {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		int status = MakeManagementKey.run(new String[] { "cms", "invalidate" }, new PrintStream(out, true),
				new PrintStream(new ByteArrayOutputStream(), true), new SecureRandom());
		assertEquals(0, status);

		String[] lines = out.toString(StandardCharsets.UTF_8).split("\n");
		String secret = lines[1].trim();
		String line = lines[3].trim();
		assertTrue(secret.startsWith("fck_"));
		assertEquals(4 + 64, secret.length());
		assertEquals("cms | invalidate | " + TestKeys.hash(secret), line);
		assertFalse("the line carries the hash, not the secret", line.contains(secret));
		assertFalse(ManagementKeysFile.parse(line, List.of()).refused());
	}

	@Test
	public void aBadScopeIsSaidNow() {
		ByteArrayOutputStream err = new ByteArrayOutputStream();
		int status = MakeManagementKey.run(new String[] { "cms", "purge" }, new PrintStream(new ByteArrayOutputStream()),
				new PrintStream(err, true), new SecureRandom());

		assertEquals(2, status);
		assertTrue(err.toString(StandardCharsets.UTF_8).contains("unknown scope 'purge'"));
	}
}
