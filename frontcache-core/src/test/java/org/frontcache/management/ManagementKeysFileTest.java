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

import static org.frontcache.management.TestKeys.CMS;
import static org.frontcache.management.TestKeys.CONSOLE;
import static org.frontcache.management.TestKeys.CONSOLE_OLD;
import static org.frontcache.management.TestKeys.PROMETHEUS;
import static org.frontcache.management.TestKeys.hash;
import static org.frontcache.management.TestKeys.hex;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.List;

import org.junit.Test;

/**
 * The keys file's grammar: whole or refused whole - a skipped line would be a key someone believes revoked or granted
 * - and no message quotes a hash or a secret.
 */
public class ManagementKeysFileTest {

	private static final String GOOD = String.join("\n",
			"# name     | scopes                                   | hash | options",
			"cms        | invalidate                               | " + hash(CMS),
			"prometheus | metrics                                  | " + hash(PROMETHEUS),
			"console    | read, invalidate, cache, config, plugins | " + hash(CONSOLE) + " | previous=" + hash(CONSOLE_OLD)
					+ " until=2027-01-05",
			"");

	private static ManagementKeysFile.Parsed parse(String content) {
		return ManagementKeysFile.parse(content, List.of());
	}

	/** Every refusal names the line and never a hash or a secret - both fed in, both looked for. */
	private static void assertRefusedSaying(String content, String expected, String... secrets) {
		ManagementKeysFile.Parsed parsed = parse(content);
		assertTrue("refused: " + content, parsed.refused());
		assertTrue("refused whole: no key survives", parsed.keys().isEmpty());
		String all = String.join(" / ", parsed.errors());
		assertTrue("'" + expected + "' in: " + all, all.contains(expected));
		for (String secret : secrets)
		{
			assertFalse("a message quotes a secret: " + all, all.contains(secret));
			assertFalse("a message quotes a hash: " + all, all.contains(hex(secret)));
		}
	}

	@Test
	public void aGoodFileReadsEveryKey() {
		ManagementKeysFile.Parsed parsed = parse(GOOD);

		assertFalse(parsed.errors().toString(), parsed.refused());
		assertEquals(3, parsed.keys().size());
		ManagementKey console = parsed.keys().get(2);
		assertEquals("console", console.name());
		assertEquals(EnumSet.of(ManagementScope.READ, ManagementScope.INVALIDATE, ManagementScope.CACHE,
				ManagementScope.CONFIG, ManagementScope.PLUGINS), console.scopes());
		assertEquals(LocalDate.parse("2027-01-05"), console.until());
		assertEquals(4, console.line());
		assertNull(parsed.keys().get(0).previous());
	}

	@Test
	public void theOptionsColumnMayBeLeftOutAndExpiresIsAnOption() {
		ManagementKeysFile.Parsed parsed = parse("contractor | read | " + hash(CMS) + " | expires=2027-02-01");

		assertFalse(parsed.refused());
		assertEquals(LocalDate.parse("2027-02-01"), parsed.keys().get(0).expires());
	}

	@Test
	public void allIsAScopeAndUpperCaseHexIsAHash() {
		ManagementKeysFile.Parsed parsed = parse("ops | all | sha256:" + hex(CMS).toUpperCase());

		assertFalse(parsed.errors().toString(), parsed.refused());
		assertTrue(parsed.keys().get(0).scopes().contains(ManagementScope.ALL));
	}

	@Test
	public void aByteOrderMarkCommentsAndBlankLinesAreNoKeys() {
		ManagementKeysFile.Parsed parsed = parse("\uFEFF# keys\n\n   \ncms | invalidate | " + hash(CMS) + "\r\n");

		assertFalse(parsed.errors().toString(), parsed.refused());
		assertEquals(1, parsed.keys().size());
	}

	@Test
	public void anUnknownScopeRefusesTheFile() {
		assertRefusedSaying(GOOD + "x | read, purge | " + hash(CMS) + "\n", "line 5: unknown scope 'purge'", CMS);
	}

	/** A secret pasted into the scopes column is not a scope's shape, so it is not quoted. */
	@Test
	public void aSecretInTheScopesColumnIsNotQuoted() {
		assertRefusedSaying("x | " + CONSOLE + " | " + hash(CMS), "unknown scope", CONSOLE, CMS);
	}

	/** The commonest mistake: the secret where its hash belongs. Refused, and not repeated back. */
	@Test
	public void theSecretInPlaceOfItsHashIsRefusedAndNotRepeated() {
		assertRefusedSaying("cms | invalidate | " + CMS, "line 1: the hash must be sha256:", CMS);
		assertRefusedSaying("cms | invalidate | sha256:" + CMS, "the hash must be sha256:", CMS);
		assertRefusedSaying("cms | invalidate | " + hex(CMS), "the hash must be sha256:", CMS);
	}

	@Test
	public void aShortHashIsMalformed() {
		assertRefusedSaying("cms | invalidate | sha256:" + hex(CMS).substring(2), "the hash must be", CMS);
	}

	@Test
	public void aDuplicateNameIsRefused() {
		assertRefusedSaying("cms | invalidate | " + hash(CMS) + "\ncms | read | " + hash(CONSOLE),
				"line 2: the name 'cms' is used twice", CMS, CONSOLE);
	}

	/** One secret is one key, or "which key" has two answers. */
	@Test
	public void aDuplicateHashIsRefusedWhereverItIs() {
		assertRefusedSaying("a | read | " + hash(CMS) + "\nb | config | " + hash(CMS),
				"line 2: the hash is another key's secret", CMS);
		assertRefusedSaying("a | read | " + hash(CMS) + "\nb | config | " + hash(CONSOLE) + " | previous=" + hash(CMS)
				+ " until=2027-01-01", "line 2: the previous is another key's secret", CMS, CONSOLE);
	}

	/** A scoped key whose secret is the api-key would be the master in disguise. */
	@Test
	public void theApiKeysHashIsRefused() {
		ManagementKeysFile.Parsed parsed = ManagementKeysFile.parse("cms | invalidate | " + hash(CMS),
				List.of(ManagementKey.sha256(CMS.getBytes(StandardCharsets.UTF_8))));

		assertTrue(parsed.refused());
		assertTrue(parsed.errors().toString(), parsed.errors().get(0).contains("front-cache.api-key's secret"));
	}

	@Test
	public void masterIsReserved() {
		assertRefusedSaying("master | all | " + hash(CMS), "the name 'master' is reserved", CMS);
	}

	@Test
	public void aBadNameIsRefusedAndNotQuoted() {
		assertRefusedSaying("CMS_Key | invalidate | " + hash(CMS), "line 1: the name must be", CMS);
		assertRefusedSaying(CONSOLE + " | invalidate | " + hash(CMS), "the name must be", CONSOLE, CMS);
	}

	@Test
	public void anUnknownOptionIsRefused() {
		assertRefusedSaying("cms | invalidate | " + hash(CMS) + " | from=10.0.0.0/8", "unknown option 'from'", CMS);
		assertRefusedSaying("cms | invalidate | " + hash(CMS) + " | " + CONSOLE, "unknown option", CMS, CONSOLE);
	}

	/** An overlap that never ends is two valid secrets for ever, one of them the one being replaced. */
	@Test
	public void previousWithoutUntilIsRefused() {
		assertRefusedSaying("console | read | " + hash(CONSOLE) + " | previous=" + hash(CONSOLE_OLD),
				"previous needs until=", CONSOLE, CONSOLE_OLD);
	}

	@Test
	public void untilWithoutPreviousIsRefused() {
		assertRefusedSaying("console | read | " + hash(CONSOLE) + " | until=2027-01-01", "until= without previous=",
				CONSOLE);
	}

	@Test
	public void aBadDateIsRefused() {
		assertRefusedSaying("cms | invalidate | " + hash(CMS) + " | expires=next-week", "expires must be a date", CMS);
	}

	@Test
	public void aKeyWithNoScopeIsRefused() {
		assertRefusedSaying("cms |  | " + hash(CMS), "a key needs one scope", CMS);
	}

	@Test
	public void theWrongNumberOfFieldsIsRefused() {
		assertRefusedSaying("cms | invalidate", "line 1: expected", CMS);
		assertRefusedSaying("cms | invalidate | " + hash(CMS) + " | expires=2027-01-01 | x", "line 1: expected", CMS);
	}

	@Test
	public void aThirtyThirdKeyIsRefused() {
		StringBuilder file = new StringBuilder();
		for (int i = 0; i <= ManagementKeysFile.MAX_KEYS; i++)
			file.append("k").append(i).append(" | read | ").append(hash("secret-" + i)).append('\n');

		ManagementKeysFile.Parsed parsed = parse(file.toString());
		assertTrue(parsed.refused());
		assertTrue(parsed.errors().toString(), parsed.errors().get(0).contains("at most 32"));

		assertFalse("32 is allowed", parse(file.substring(0, file.lastIndexOf("k32"))).refused());
	}

	/** One bad line among good ones still refuses them all. */
	@Test
	public void oneBadLineRefusesTheGoodOnes() {
		ManagementKeysFile.Parsed parsed = parse(GOOD + "broken\n");

		assertTrue(parsed.refused());
		assertTrue(parsed.keys().isEmpty());
	}

	/** A key's string form - what an exception or a careless log line would print - carries no hash. */
	@Test
	public void aKeysStringFormCarriesNoHash() {
		for (ManagementKey key : parse(GOOD).keys())
		{
			assertFalse(key.toString().contains(hex(CMS)));
			assertFalse(key.toString().contains(hex(CONSOLE)));
			assertFalse(key.toString().contains(hex(CONSOLE_OLD)));
		}
	}

	/** Eight hex digits, the same for the same hash, not a prefix of the hash. */
	@Test
	public void theFingerprintTellsKeysApartWithoutTheHash() {
		List<ManagementKey> keys = parse(GOOD).keys();

		assertEquals(8, keys.get(0).fingerprint().length());
		assertFalse(keys.get(0).fingerprint().equals(keys.get(1).fingerprint()));
		assertFalse(hex(CMS).startsWith(keys.get(0).fingerprint()));
		assertEquals(keys.get(0).fingerprint(), parse(GOOD).keys().get(0).fingerprint());
	}
}
