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
import static org.frontcache.management.TestKeys.CONTRACTOR;
import static org.frontcache.management.TestKeys.PROMETHEUS;
import static org.frontcache.management.TestKeys.hash;
import static org.frontcache.management.TestKeys.hex;
import static org.frontcache.management.TestKeys.write;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;

import org.frontcache.FCConfig;
import org.frontcache.core.ApiKey;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jakarta.servlet.http.HttpServletRequest;

/**
 * {@link ManagementKeys}: who a credential is, when the file is read, and that nothing it does opens a node.
 */
public class ManagementKeysTest {

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private final String originalKey = FCConfig.getProperty(ApiKey.API_KEY_PROPERTY, "");
	private final String originalPrevious = FCConfig.getProperty(ApiKey.PREVIOUS_API_KEY_PROPERTY, "");

	private File file;
	private TestKeys.MovingClock clock;
	private ManagementKeys keys;
	private ListAppender<ILoggingEvent> logged;

	@Before
	public void setUp() {
		FCConfig.setProperty(ApiKey.API_KEY_PROPERTY, "");
		FCConfig.setProperty(ApiKey.PREVIOUS_API_KEY_PROPERTY, "");
		file = new File(folder.getRoot(), ManagementKeysFile.FILE_NAME);
		clock = new TestKeys.MovingClock(Instant.parse("2027-01-05T12:00:00Z"));
		keys = ManagementKeys.reading(file, clock);
		ManagementKeys.install(keys);

		logged = new ListAppender<ILoggingEvent>();
		logged.start();
		((Logger) LoggerFactory.getLogger(ManagementKeys.class)).addAppender(logged);
	}

	@After
	public void tearDown() {
		((Logger) LoggerFactory.getLogger(ManagementKeys.class)).detachAppender(logged);
		ManagementKeys.install(null);
		ManagementKeys.equality = java.security.MessageDigest::isEqual;
		FCConfig.setProperty(ApiKey.API_KEY_PROPERTY, originalKey);
		FCConfig.setProperty(ApiKey.PREVIOUS_API_KEY_PROPERTY, originalPrevious);
	}

	private static final String FILE = String.join("\n",
			"cms        | invalidate      | " + hash(CMS),
			"prometheus | metrics         | " + hash(PROMETHEUS),
			"console    | read, config    | " + hash(CONSOLE) + " | previous=" + hash(CONSOLE_OLD) + " until=2027-01-05",
			"contractor | read            | " + hash(CONTRACTOR) + " | expires=2027-01-05");

	private KeyGrant who(String secret) {
		return keys.authenticate(secret, false, "10.0.0.9").grant();
	}

	private String allLogged() {
		StringBuilder all = new StringBuilder();
		for (ILoggingEvent event : logged.list)
			all.append(event.getFormattedMessage()).append('\n');
		return all.toString();
	}

	private void assertNothingSecretLogged() {
		String all = allLogged();
		for (String secret : List.of(CMS, PROMETHEUS, CONSOLE, CONSOLE_OLD, CONTRACTOR))
		{
			assertFalse("a secret was logged: " + all, all.contains(secret));
			assertFalse("a hash was logged: " + all, all.contains(hex(secret)));
		}
	}

	// ---- who a credential is -------------------------------------------------------------------------------

	@Test
	public void eachSecretIsItsKey() throws Exception {
		write(file, FILE);

		assertEquals("cms", who(CMS).name());
		assertEquals(java.util.Set.of(ManagementScope.INVALIDATE), who(CMS).scopes());
		assertEquals("prometheus", who(PROMETHEUS).name());
		assertFalse(who(CMS).master());
		assertNull(who("fck_" + "9".repeat(64)));
		assertNull(who(""));
		assertNull(who(null));
		assertNothingSecretLogged();
	}

	@Test
	public void theApiKeyIsMasterWithEveryScope() throws Exception {
		FCConfig.setProperty(ApiKey.API_KEY_PROPERTY, "the-master-secret");
		write(file, FILE);

		KeyGrant master = who("the-master-secret");
		assertTrue(master.master());
		assertEquals(KeyGrant.MASTER, master.name());
		for (ManagementScope scope : ManagementScope.values())
			assertTrue(master.has(scope));
	}

	/** The deprecated header carries master and nothing else - a route being removed gets no new credential. */
	@Test
	public void theLegacyHeaderCarriesMasterOnly() throws Exception {
		FCConfig.setProperty(ApiKey.API_KEY_PROPERTY, "the-master-secret");
		write(file, FILE);

		assertNull(keys.authenticate(CMS, true, "10.0.0.9").grant());
		assertTrue(keys.authenticate("the-master-secret", true, "10.0.0.9").grant().master());
	}

	@Test
	public void theApiKeysPreviousIsAcceptedBesideACurrentOne() {
		FCConfig.setProperty(ApiKey.API_KEY_PROPERTY, "new-master");
		FCConfig.setProperty(ApiKey.PREVIOUS_API_KEY_PROPERTY, "old-master");

		KeyGrant old = who("old-master");
		assertTrue(old.master());
		assertTrue(old.viaPrevious());
		assertFalse(who("new-master").viaPrevious());
	}

	@Test
	public void theApiKeysPreviousAloneIsIgnored() {
		FCConfig.setProperty(ApiKey.PREVIOUS_API_KEY_PROPERTY, "old-master");

		assertNull("a previous is only ever accepted beside a current one", who("old-master"));
	}

	// ---- ends ----------------------------------------------------------------------------------------------

	/** "Until the end of that day (UTC)": the last second of until is in, the first of the next day is out. */
	@Test
	public void aPreviousIsAcceptedToTheEndOfItsUntilDay() throws Exception {
		write(file, FILE);

		clock.set(Instant.parse("2027-01-05T23:59:59Z"));
		KeyGrant old = who(CONSOLE_OLD);
		assertNotNull(old);
		assertEquals("console", old.name());
		assertTrue(old.viaPrevious());

		clock.set(Instant.parse("2027-01-06T00:00:00Z"));
		ManagementKeys.Authentication ended = keys.authenticate(CONSOLE_OLD, false, "10.0.0.9");
		assertNull(ended.grant());
		assertEquals("console", ended.refusedKey());
		assertEquals(ManagementKeys.Authentication.PREVIOUS_ENDED, ended.refusal());
		assertNotNull("the current secret is unaffected", who(CONSOLE));
	}

	@Test
	public void anExpiredKeyIsAWrongKeyToTheCallerAndNamedInTheLog() throws Exception {
		write(file, FILE);

		clock.set(Instant.parse("2027-01-05T23:59:59Z"));
		assertNotNull(who(CONTRACTOR));

		clock.set(Instant.parse("2027-01-06T00:00:01Z"));
		ManagementKeys.Authentication expired = keys.authenticate(CONTRACTOR, false, "10.0.0.9");
		assertNull(expired.grant());
		assertEquals(ManagementKeys.Authentication.EXPIRED, expired.refusal());
		assertTrue(allLogged(), allLogged().contains("'contractor' was refused: its expired on 2027-01-05"));
	}

	@Test
	public void anExpiredKeyIsLoggedOnceAnHour() throws Exception {
		write(file, FILE);
		clock.set(Instant.parse("2027-01-07T00:00:00Z"));

		for (int i = 0; i < 5; i++)
			keys.authenticate(CONTRACTOR, false, "10.0.0.9");
		long lines = logged.list.stream().filter(e -> e.getFormattedMessage().contains("'contractor' was refused")).count();
		assertEquals(1, lines);

		clock.advance(ManagementKeys.EXPIRED_LOG_MILLIS + 1);
		keys.authenticate(CONTRACTOR, false, "10.0.0.9");
		lines = logged.list.stream().filter(e -> e.getFormattedMessage().contains("'contractor' was refused")).count();
		assertEquals(2, lines);
	}

	/** Once per start-or-reload, naming the key and the caller - what step 3 of a rotation watches. */
	@Test
	public void aPreviousSecretInUseIsWarnedOnceNamingKeyAndCaller() throws Exception {
		write(file, FILE);

		for (int i = 0; i < 3; i++)
			who(CONSOLE_OLD);

		List<ILoggingEvent> warnings = logged.list.stream()
				.filter(e -> e.getFormattedMessage().contains("PREVIOUS secret")).toList();
		assertEquals(1, warnings.size());
		assertTrue(warnings.get(0).getFormattedMessage().contains("'console'"));
		assertTrue(warnings.get(0).getFormattedMessage().contains("10.0.0.9"));
		assertNothingSecretLogged();
	}

	@Test
	public void lastUseIsRecordedPerSecret() throws Exception {
		write(file, FILE);

		assertNull(keys.usageOf("console"));
		who(CONSOLE);
		long current = keys.usageOf("console").lastUsed();
		assertEquals(clock.millis(), current);
		assertEquals(0L, keys.usageOf("console").previousLastUsed());

		clock.advance(1_000);
		who(CONSOLE_OLD);
		assertEquals(current, keys.usageOf("console").lastUsed());
		assertEquals(clock.millis(), keys.usageOf("console").previousLastUsed());
		assertEquals("10.0.0.9", keys.usageOf("console").lastAddress());
	}

	// ---- every comparison, always --------------------------------------------------------------------------

	/** Returning on the first match would time which key it was: a first-key and a last-key match cost the same. */
	@Test
	public void aFirstKeyAndALastKeyMatchMakeTheSameComparisons() throws Exception {
		FCConfig.setProperty(ApiKey.API_KEY_PROPERTY, "the-master-secret");
		write(file, FILE);
		keys.keys(); // loaded before counting

		AtomicInteger count = new AtomicInteger();
		BiPredicate<byte[], byte[]> real = ManagementKeys.equality;
		ManagementKeys.equality = (a, b) -> {
			count.incrementAndGet();
			return real.test(a, b);
		};

		who(CMS);
		int first = count.getAndSet(0);
		who(CONTRACTOR);
		int last = count.getAndSet(0);
		who("the-master-secret");
		int master = count.getAndSet(0);
		who("fck_" + "9".repeat(64));
		int none = count.getAndSet(0);

		assertEquals("one for master (no previous set), two per key - current and previous", 1 + 2 * 4, first);
		assertEquals(first, last);
		assertEquals(first, master);
		assertEquals(first, none);
	}

	// ---- when the file is read -----------------------------------------------------------------------------

	@Test
	public void aChangeIsPickedUpWithinFiveSecondsWithoutAnyoneAsking() throws Exception {
		write(file, "cms | invalidate | " + hash(CMS));
		assertNotNull(who(CMS));

		write(file, "console | read | " + hash(CONSOLE)); // cms revoked
		clock.advance(ManagementKeys.RECHECK_MILLIS - 1);
		assertNotNull("not looked at again yet", who(CMS));

		clock.advance(1);
		assertNull("a revoked key is refused at its next use", who(CMS));
		assertNotNull(who(CONSOLE));
	}

	/** At startup a refused file means no named key; master still works. */
	@Test
	public void aFileRefusedAtStartGrantsNothing() throws Exception {
		FCConfig.setProperty(ApiKey.API_KEY_PROPERTY, "the-master-secret");
		write(file, FILE + "\nbroken line\n");

		assertNull(who(CMS));
		assertTrue(who("the-master-secret").master());
		assertEquals(ManagementKeys.FileState.REFUSED, keys.fileState().state());
		assertTrue(keys.fileState().errors().get(0).contains("line 5"));
		assertTrue(logged.list.stream().anyMatch(e -> "ERROR".equals(e.getLevel().toString())));
		assertNothingSecretLogged();
	}

	/** A typo mid-edit must not lock every caller out: a refused reload keeps the keys loaded, and says so once. */
	@Test
	public void aRefusedReloadKeepsTheLoadedKeys() throws Exception {
		write(file, FILE);
		assertNotNull(who(CMS));
		String loadedSha = keys.fileState().sha256();

		write(file, FILE + "\ncms | read | " + hash(PROMETHEUS) + "\n");
		clock.advance(ManagementKeys.RECHECK_MILLIS);
		assertNotNull("the keys loaded before stay", who(CMS));
		assertEquals(ManagementKeys.FileState.REFUSED, keys.fileState().state());
		assertEquals("loadedAt and sha256 are the keys in force", loadedSha, keys.fileState().sha256());
		assertTrue(keys.fileState().errors().toString(), keys.fileState().errors().get(0).contains("used twice"));

		file.setLastModified(file.lastModified() + 5_000);
		clock.advance(ManagementKeys.RECHECK_MILLIS);
		who(CMS);
		long warnings = logged.list.stream().filter(e -> e.getFormattedMessage().contains("is refused")).count();
		assertEquals("warned once per content", 1, warnings);
		assertNothingSecretLogged();
	}

	@Test
	public void theReloadActionReadsNowWhateverTheStamp() throws Exception {
		write(file, "cms | invalidate | " + hash(CMS));
		assertNotNull(who(CMS));

		write(file, "console | read | " + hash(CONSOLE));
		ManagementKeys.FileState state = keys.reload();
		assertEquals(ManagementKeys.FileState.LOADED, state.state());
		assertNull(who(CMS));
	}

	// ---- existence closes the node -------------------------------------------------------------------------

	/** If keyed-ness depended on parsing, a typo on a node with no master would open it. */
	@Test
	public void aFileThatExistsKeysTheNodeWhateverItParsesTo() throws Exception {
		assertFalse(ApiKey.isConfigured());

		write(file, "this is not a keys file");
		clock.advance(ManagementKeys.RECHECK_MILLIS);

		assertTrue("existence, not parse success, closes the node", ApiKey.isConfigured());
		assertFalse("and nothing authorizes", ApiKey.isAuthorized(bearer(CMS)));
		assertFalse(ApiKey.isAuthorized(bare()));
	}

	@Test
	public void anEmptyFileKeysTheNodeToo() throws Exception {
		write(file, "# nothing yet\n");

		assertTrue(ApiKey.isConfigured());
		assertFalse(ApiKey.isAuthorized(bare()));
		assertTrue(allLogged(), allLogged().contains("every management call is refused"));
	}

	@Test
	public void removingTheFileReturnsTheNodeToItsApiKey() throws Exception {
		FCConfig.setProperty(ApiKey.API_KEY_PROPERTY, "the-master-secret");
		write(file, FILE);
		assertNotNull(who(CMS));

		assertTrue(file.delete());
		clock.advance(ManagementKeys.RECHECK_MILLIS);
		assertNull(who(CMS));
		assertFalse(keys.present());
		assertTrue(who("the-master-secret").master());
	}

	/** The upgrade test: with no file the three rules keep their three answers - ApiKeyTest, unedited, is the rest. */
	@Test
	public void noFileIsTodaysNode() {
		assertFalse(ApiKey.isConfigured());
		assertTrue(ApiKey.isAuthorized(bare()));
		assertFalse(ApiKey.isAuthorizedToWrite(bare()));

		FCConfig.setProperty(ApiKey.API_KEY_PROPERTY, "s3cret");
		assertTrue(ApiKey.isAuthorized(bearer("s3cret")));
		assertTrue(ApiKey.isAuthorizedToWrite(bearer("s3cret")));
		assertFalse(ApiKey.isAuthorized(bearer("wrong")));
	}

	/** The three rules on a node with a keys file: any valid key authenticates; which call it may make is the gate's. */
	@Test
	public void withAKeysFileANamedKeyPassesTheThreeRules() throws Exception {
		write(file, FILE);

		assertTrue(ApiKey.isConfigured());
		assertTrue(ApiKey.isAuthorized(bearer(CMS)));
		assertTrue(ApiKey.isAuthorizedToWrite(bearer(CMS)));
		assertFalse(ApiKey.isAuthorized(bearer("wrong")));
		assertFalse(ApiKey.isAuthorizedToWrite(bare()));
	}

	@Test
	public void theApiKeysOwnHashInTheFileRefusesIt() throws Exception {
		FCConfig.setProperty(ApiKey.API_KEY_PROPERTY, CMS);
		write(file, "cms | invalidate | " + hash(CMS));

		assertEquals(ManagementKeys.FileState.REFUSED, keys.fileState().state());
		assertTrue(who(CMS).master());
	}

	static HttpServletRequest bearer(String secret) {
		HttpServletRequest request = mock(HttpServletRequest.class);
		when(request.getHeader("Authorization")).thenReturn("Bearer " + secret);
		when(request.getRemoteAddr()).thenReturn("10.0.0.9");
		return request;
	}

	static HttpServletRequest bare() {
		HttpServletRequest request = mock(HttpServletRequest.class);
		when(request.getRemoteAddr()).thenReturn("10.0.0.9");
		return request;
	}
}
