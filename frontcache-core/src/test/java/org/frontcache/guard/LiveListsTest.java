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
package org.frontcache.guard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import org.frontcache.FCConfig;
import org.frontcache.core.RequestContext;
import org.frontcache.core.TlsFingerprint.Resolved;
import org.frontcache.core.TlsFingerprint.State;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The lists under {@code conf/lists/}, of two kinds as of 2.16.0: addresses ({@code client-ip:@lists/...}) and JA4
 * patterns ({@code ja4:@lists/...}), the kind decided by the content. What must hold: a list never becomes the other
 * kind - a mixed one is read as empty, and one read by the wrong kind of predicate matches nothing for it.
 */
public class LiveListsTest {

	private static final String PYTHON = "t13d1312h2_e8f1e7e78f70_b26ce05bbdd6";
	private static final String CHROME = "t13d1516h2_8daaf6152771_02713d6af862";

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private String previousHome;
	private File lists;

	@Before
	public void setUp() throws IOException {
		FCConfig.getProperty("front-cache.id");
		File home = folder.newFolder("home");
		lists = new File(home, "conf/lists");
		lists.mkdirs();
		previousHome = System.getProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY);
		System.setProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY, home.getAbsolutePath());
		LiveLists.clear();
	}

	@After
	public void tearDown() {
		LiveLists.clear();
		if (null == previousHome)
			System.clearProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY);
		else
			System.setProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY, previousHome);
	}

	private void write(String name, String... lines) throws IOException {
		File file = new File(lists, name);
		Files.writeString(file.toPath(), String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
		// a re-read is decided by size and modification time - make the second one differ within a test
		file.setLastModified(file.lastModified() + 1000 * (1 + (long) (Math.random() * 1000)));
	}

	private static RequestContext fingerprint(String ja4) {
		RequestContext context = GuardRuleEngine.probeContext("https://www.example-site.com/");
		context.setTlsFingerprint(new Resolved(State.PRESENT, ja4));
		return context;
	}

	@Test
	public void aFingerprintListIsReadLive() throws IOException {
		write("ja4-tools.txt", "# tools", PYTHON, "t12*");
		GuardPredicate tools = GuardPredicateFactory.parse("ja4:@lists/ja4-tools.txt");

		assertTrue(tools.test(fingerprint(PYTHON)));
		assertTrue(tools.test(fingerprint("t12d1209h2_d34a8e72043a_b39be8c56a14")));
		assertFalse(tools.test(fingerprint(CHROME)));

		LiveLists.LiveList list = LiveLists.fingerprints("lists/ja4-tools.txt", "test");
		assertEquals(LiveLists.Kind.FINGERPRINT, list.kind());
		assertEquals(2, list.size());

		// published as a plugin's writeList does - every rule holding the list sees it at once
		LiveLists.publish("lists/ja4-tools.txt", LiveLists.Content.fingerprints(List.of(Ja4Pattern.parse(CHROME))),
				new File(lists, "ja4-tools.txt"));
		assertTrue(tools.test(fingerprint(CHROME)));
		assertFalse(tools.test(fingerprint(PYTHON)));
	}

	@Test
	public void aMissingListIsEmptyAndTheRuleLoads() {
		GuardPredicate tools = GuardPredicateFactory.parse("ja4:@lists/not-yet.txt");
		assertFalse(tools.test(fingerprint(PYTHON)));
	}

	@Test
	public void aListOfBothKindsIsReadAsEmpty() throws IOException {
		write("mixed.txt", "203.0.113.7", PYTHON);

		GuardPredicate byAddress = GuardPredicateFactory.parse("client-ip:@lists/mixed.txt");
		GuardPredicate byFingerprint = GuardPredicateFactory.parse("ja4:@lists/mixed.txt");

		RequestContext context = new org.frontcache.plugin.host.ServletFakes.Request().from("203.0.113.7").context();
		context.setTlsFingerprint(new Resolved(State.PRESENT, PYTHON));
		assertFalse(byAddress.test(context));
		assertFalse(byFingerprint.test(context));
		assertEquals(LiveLists.Kind.REFUSED, LiveLists.addresses("lists/mixed.txt", "test").kind());
	}

	@Test
	public void aListReadByTheWrongKindOfPredicateMatchesNothing() throws IOException {
		write("banned.txt", "203.0.113.0/24");
		write("ja4-tools.txt", PYTHON);

		RequestContext context = new org.frontcache.plugin.host.ServletFakes.Request().from("203.0.113.7").context();
		context.setTlsFingerprint(new Resolved(State.PRESENT, PYTHON));

		assertTrue(GuardPredicateFactory.parse("client-ip:@lists/banned.txt").test(context));
		assertFalse("an address list read by ja4:", GuardPredicateFactory.parse("ja4:@lists/banned.txt").test(context));
		assertTrue(GuardPredicateFactory.parse("ja4:@lists/ja4-tools.txt").test(context));
		assertFalse("a fingerprint list read by client-ip:",
				GuardPredicateFactory.parse("client-ip:@lists/ja4-tools.txt").test(context));
	}

	@Test
	public void moreThanAThousandWildcardsIsReadAsEmpty() throws IOException {
		List<String> lines = new ArrayList<>();
		for (int i = 0; i <= Ja4Pattern.PatternSet.MAX_WILDCARDS; i++)
			lines.add(String.format("*_%012x_*", i));
		write("too-many.txt", lines.toArray(new String[0]));

		assertEquals(LiveLists.Kind.REFUSED, LiveLists.fingerprints("lists/too-many.txt", "test").kind());

		lines.remove(0);
		lines.add(PYTHON); // exact entries are not counted
		write("enough.txt", lines.toArray(new String[0]));
		LiveLists.LiveList list = LiveLists.fingerprints("lists/enough.txt", "test");
		assertEquals(LiveLists.Kind.FINGERPRINT, list.kind());
		assertTrue(list.matchesFingerprint(PYTHON));
	}

	@Test
	public void anAddressListIsWhatItWas() throws IOException {
		write("banned.txt", "# operator", "198.51.100.9", "2001:db8::/32", "not-an-address");
		LiveLists.LiveList list = LiveLists.addresses("lists/banned.txt", "test");

		assertEquals(LiveLists.Kind.ADDRESS, list.kind());
		assertEquals("an unparseable line is skipped with an ERROR, as before", 2, list.size());
		assertTrue(list.contains("198.51.100.9"));
		assertTrue(list.contains("2001:db8::7"));
		assertFalse(list.matchesFingerprint(PYTHON));
	}

	@Test
	public void anEntryIsAnAddressOrAPatternNeverBoth() {
		assertTrue(LiveLists.parseEntry("203.0.113.7") instanceof org.frontcache.core.Cidr);
		assertTrue(LiveLists.parseEntry("2001:db8::/32") instanceof org.frontcache.core.Cidr);
		assertTrue(LiveLists.parseEntry(PYTHON) instanceof Ja4Pattern);
		assertTrue(LiveLists.parseEntry("t12*") instanceof Ja4Pattern);
		assertTrue(LiveLists.parseEntry("d13d*") instanceof Ja4Pattern);
		assertEquals(null, LiveLists.parseEntry("example.com"));
	}
}
