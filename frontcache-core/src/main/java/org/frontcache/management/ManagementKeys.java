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

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;

import org.frontcache.FCConfig;
import org.frontcache.core.ApiKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The named management keys of {@code conf/management-keys.conf} (2.17.0), beside {@code front-cache.api-key} - the
 * {@code master} key, which this class compares too, so that one call answers "who is this caller".
 *
 * <h2>Existence closes the node</h2>
 *
 * {@link #present()} is whether the file exists, whatever it parses to: {@code ApiKey.isConfigured()} is "the
 * api-key is set, or this file exists". Were keyed-ness to depend on the file <i>parsing</i>, a typo on a node with no
 * master key would open it. An existing file that yields no key, on a node with no master key, refuses every
 * management call.
 *
 * <h2>Whole or refused whole; a refused reload keeps the keys loaded</h2>
 *
 * At the first read a refused file means no named key (ERROR; {@code master} still works); at any later read a refused
 * file keeps the keys already loaded (WARN once per content) - a typo mid-edit must not lock every caller out. Both
 * states are in {@code get-management-keys}.
 *
 * <h2>Re-read without anyone asking - on the management path only</h2>
 *
 * {@link #poll()} runs when a management call is authenticated: at most once every {@value #RECHECK_MILLIS} ms it
 * compares the file's size and modification time, and re-reads it when they changed (and applies it when its SHA-256
 * did). No thread, no timer, nothing on a visitor's request - and a revoked key is refused at its next use.
 *
 * <h2>Every comparison, always</h2>
 *
 * {@link #authenticate} compares the credential with {@code master}, its previous, and - hashed once - with every named
 * key's hash and previous (a placeholder where a key has none), each in constant time, and assembles the answer
 * afterwards. Returning on the first match would time which key it was.
 *
 * <p>Nothing here logs, reports or throws a hash or a credential.
 */
public final class ManagementKeys {

	/** How often, at most, a management call looks at the file. */
	public static final long RECHECK_MILLIS = 5_000L;

	/** How often, at most, the use of an expired key is logged, per key. */
	static final long EXPIRED_LOG_MILLIS = 60 * 60_000L;

	/** Published sample values of {@code front-cache.api-key}: a node keyed with one is keyed with a key in a README. */
	public static final Set<String> SAMPLE_KEYS = Set.of("CHANGE_ME", "your-key-1234-5678-90000", "default-api-key",
			"YOUR_API_KEY");

	private static final Logger logger = LoggerFactory.getLogger(ManagementKeys.class);

	/** Compared with when a key has no previous, so every key costs the same two comparisons. */
	private static final byte[] NO_PREVIOUS = new byte[32];

	/** The constant-time comparison; a test counts through it. */
	static volatile BiPredicate<byte[], byte[]> equality = MessageDigest::isEqual;

	/** Where the file is read from. */
	interface Source {

		/** Size and modification time (or another fingerprint of the bytes' identity); null when there is no file. */
		String stamp();

		byte[] read() throws IOException;
	}

	/** The file's state, as {@code get-management-keys} reports it. */
	public record FileState(boolean present, String state, long loadedAt, String sha256, List<String> errors,
			long refusedAt, String refusedSha256) {

		public static final String ABSENT = "absent";
		public static final String LOADED = "loaded";
		public static final String REFUSED = "refused";

		public FileState {
			errors = List.copyOf(errors);
		}

		static FileState absent() {
			return new FileState(false, ABSENT, 0L, null, List.of(), 0L, null);
		}
	}

	/** What an authentication concluded: a grant, or none and - when a known key was refused - its name. */
	public record Authentication(KeyGrant grant, String refusedKey, String refusal) {

		static final Authentication NONE = new Authentication(null, null, null);

		/** A named key matched but was past its {@code expires}. */
		public static final String EXPIRED = "expired";

		/** A named key's previous secret matched past its {@code until}. */
		public static final String PREVIOUS_ENDED = "previous-ended";
	}

	/** Per key, in memory since start: when it and its previous were last used, and from where. */
	public static final class Usage {
		private volatile long lastUsed;
		private volatile long previousLastUsed;
		private volatile String lastAddress;

		public long lastUsed() {
			return lastUsed;
		}

		public long previousLastUsed() {
			return previousLastUsed;
		}

		public String lastAddress() {
			return lastAddress;
		}
	}

	private record Snapshot(List<ManagementKey> keys, boolean present, FileState file) {
	}

	private static volatile ManagementKeys instance;

	private final Source source;
	private final Clock clock;

	private volatile Snapshot snapshot = new Snapshot(List.of(), false, FileState.absent());
	private volatile long lastCheck;
	private boolean loaded;
	private String lastStamp;
	private String lastWarnedSha;

	private final Map<String, Usage> usage = new ConcurrentHashMap<>();
	private final Set<String> warnedPrevious = ConcurrentHashMap.newKeySet();
	private final Map<String, Long> expiredLogged = new ConcurrentHashMap<>();

	ManagementKeys(Source source, Clock clock) {
		this.source = source;
		this.clock = clock;
	}

	/** The node's keys - read from {@code FRONTCACHE_HOME/conf}, then the class path, on first use. */
	public static ManagementKeys get() {
		ManagementKeys keys = instance;
		if (null != keys)
			return keys;
		synchronized (ManagementKeys.class) {
			if (null == instance)
				instance = new ManagementKeys(new ConfSource(), Clock.systemUTC());
			return instance;
		}
	}

	/** For tests: replaces the node's keys; null goes back to the file. */
	public static synchronized void install(ManagementKeys keys) {
		instance = keys;
	}

	/** For tests: keys read from a file at {@code path}, with this clock. */
	public static ManagementKeys reading(File file, Clock clock) {
		return new ManagementKeys(new FileSource(file), clock);
	}

	// ---- state -------------------------------------------------------------------------------------------------

	/** Whether the keys file exists - which makes the node keyed, whatever it parses to. */
	public boolean present() {
		poll();
		return snapshot.present();
	}

	/** The keys in force. */
	public List<ManagementKey> keys() {
		poll();
		return snapshot.keys();
	}

	public FileState fileState() {
		poll();
		return snapshot.file();
	}

	/** When a key (or {@code master}) was last used; null for one never used since start. */
	public Usage usageOf(String name) {
		return usage.get(name);
	}

	/** Looks at the file when {@value #RECHECK_MILLIS} ms passed since the last look, and applies a change. */
	public void poll() {
		long now = clock.millis();
		if (loaded && now - lastCheck < RECHECK_MILLIS)
			return;
		synchronized (this) {
			if (loaded && now - lastCheck < RECHECK_MILLIS)
				return;
			lastCheck = now;
			String stamp = stampOrNull();
			if (loaded && Objects.equals(stamp, lastStamp))
				return;
			lastStamp = stamp;
			load(!loaded, false);
			loaded = true;
		}
	}

	/**
	 * {@code reload-management-keys}: reads the file now, whatever its stamp says.
	 *
	 * @return the file's state afterwards - {@code refused} with the reasons when the read was refused (the keys
	 *         loaded before stay)
	 */
	public synchronized FileState reload() {
		lastCheck = clock.millis();
		lastStamp = stampOrNull();
		load(!loaded, true);
		loaded = true;
		return snapshot.file();
	}

	private String stampOrNull() {
		try {
			return source.stamp();
		} catch (RuntimeException e) {
			return null;
		}
	}

	/** Called under the monitor. */
	private void load(boolean first, boolean forced) {
		Snapshot before = snapshot;
		long now = clock.millis();

		if (null == lastStamp)
		{
			if (before.present())
				logger.warn("conf/" + ManagementKeysFile.FILE_NAME + " was removed - no named management key is accepted"
						+ (ApiKey.configured().isEmpty() ? ", and with no front-cache.api-key the management API is OPEN"
								: "; front-cache.api-key still is"));
			snapshot = new Snapshot(List.of(), false, FileState.absent());
			return;
		}

		byte[] bytes;
		try {
			bytes = source.read();
		} catch (IOException | RuntimeException e) {
			refuse(first, before, now, null, List.of("the file cannot be read (" + e.getClass().getSimpleName() + ")"));
			return;
		}

		String sha = HexFormat.of().formatHex(ManagementKey.sha256(bytes));
		if (!first && !forced && before.present() && FileState.LOADED.equals(before.file().state())
				&& sha.equals(before.file().sha256()))
			return; // touched, not changed

		ManagementKeysFile.Parsed parsed = ManagementKeysFile.parse(new String(bytes, StandardCharsets.UTF_8),
				masterHashes());
		if (parsed.refused())
		{
			refuse(first, before, now, sha, parsed.errors());
			return;
		}

		snapshot = new Snapshot(parsed.keys(), true, new FileState(true, FileState.LOADED, now, sha, List.of(), 0L, null));
		warnedPrevious.clear();
		lastWarnedSha = null;
		Set<String> names = new java.util.HashSet<>();
		for (ManagementKey key : parsed.keys())
			names.add(key.name());
		usage.keySet().removeIf(name -> !KeyGrant.MASTER.equals(name) && !names.contains(name));
		expiredLogged.keySet().removeIf(name -> !names.contains(name));

		List<String> described = new ArrayList<>();
		for (ManagementKey key : parsed.keys())
			described.add(key.name() + " " + key.scopes());
		logger.info("Management keys " + (first ? "loaded" : "reloaded") + " from conf/" + ManagementKeysFile.FILE_NAME
				+ ": " + (described.isEmpty() ? "none" : String.join(", ", described)));
		if (parsed.keys().isEmpty() && ApiKey.configured().isEmpty())
			logger.error("conf/" + ManagementKeysFile.FILE_NAME + " names no key and front-cache.api-key is not set -"
					+ " the file's existence keys the node, so every management call is refused");
	}

	private void refuse(boolean first, Snapshot before, long now, String sha, List<String> errors) {
		if (first)
		{
			snapshot = new Snapshot(List.of(), true,
					new FileState(true, FileState.REFUSED, 0L, null, errors, now, sha));
			logger.error("conf/" + ManagementKeysFile.FILE_NAME + " is refused - no named management key is accepted"
					+ (ApiKey.configured().isEmpty() ? " and, with no front-cache.api-key, every management call is"
							+ " refused" : "; front-cache.api-key still is") + ": " + String.join("; ", errors));
			return;
		}

		FileState kept = before.file();
		snapshot = new Snapshot(before.keys(), true, new FileState(true, FileState.REFUSED, kept.loadedAt(),
				kept.sha256(), errors, now, sha));
		if (null == sha || !sha.equals(lastWarnedSha))
		{
			lastWarnedSha = sha;
			logger.warn("conf/" + ManagementKeysFile.FILE_NAME + " is refused - the " + before.keys().size()
					+ " key(s) loaded before stay in force: " + String.join("; ", errors));
		}
	}

	/** {@code front-cache.api-key}'s hash and its previous's: no named key may have either. */
	private static List<byte[]> masterHashes() {
		List<byte[]> hashes = new ArrayList<>();
		String master = ApiKey.configured();
		if (!master.isEmpty())
		{
			hashes.add(ManagementKey.sha256(master.getBytes(StandardCharsets.UTF_8)));
			String previous = ApiKey.previous();
			if (!previous.isEmpty())
				hashes.add(ManagementKey.sha256(previous.getBytes(StandardCharsets.UTF_8)));
		}
		return hashes;
	}

	// ---- authentication ----------------------------------------------------------------------------------------

	/**
	 * Who the credential is.
	 *
	 * @param credential  what the caller sent; null for nothing
	 * @param legacyRoute whether it came on the deprecated {@code x-frontcache-site-key} header, which carries
	 *                    {@code master} and nothing else
	 * @param peer        the caller's address, for the usage report and the log
	 */
	public Authentication authenticate(String credential, boolean legacyRoute, String peer) {
		poll();
		if (null == credential || credential.isEmpty())
			return Authentication.NONE;

		byte[] presented = credential.getBytes(StandardCharsets.UTF_8);
		BiPredicate<byte[], byte[]> equal = equality;

		String master = ApiKey.configured();
		String masterPrevious = master.isEmpty() ? "" : ApiKey.previous();
		boolean isMaster = !master.isEmpty() && equal.test(master.getBytes(StandardCharsets.UTF_8), presented);
		boolean isMasterPrevious = !masterPrevious.isEmpty()
				&& equal.test(masterPrevious.getBytes(StandardCharsets.UTF_8), presented);

		ManagementKey matched = null;
		boolean matchedPrevious = false;
		if (!legacyRoute)
		{
			byte[] hash = ManagementKey.sha256(presented);
			for (ManagementKey key : snapshot.keys())
			{
				// both compared for every key, always - the answer is assembled after the loop
				boolean current = equal.test(key.hash(), hash);
				boolean previous = equal.test(null == key.previous() ? NO_PREVIOUS : key.previous(), hash)
						&& null != key.previous();
				if (current || previous)
				{
					matched = key;
					matchedPrevious = !current;
				}
			}
		}

		long now = clock.millis();
		if (isMaster || isMasterPrevious)
		{
			KeyGrant grant = KeyGrant.master(!isMaster);
			used(grant, now, peer);
			return new Authentication(grant, null, null);
		}

		if (null == matched)
			return Authentication.NONE;

		LocalDate today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
		if (!matched.isValidOn(today))
		{
			logExpired(matched.name(), "expired on " + matched.expires(), now, peer);
			return new Authentication(null, matched.name(), Authentication.EXPIRED);
		}
		if (matchedPrevious && !matched.isPreviousValidOn(today))
		{
			logExpired(matched.name(), "previous secret ended on " + matched.until(), now, peer);
			return new Authentication(null, matched.name(), Authentication.PREVIOUS_ENDED);
		}

		KeyGrant grant = new KeyGrant(matched.name(), matched.scopes(), false, matchedPrevious);
		used(grant, now, peer);
		return new Authentication(grant, null, null);
	}

	private void used(KeyGrant grant, long now, String peer) {
		Usage record = usage.computeIfAbsent(grant.name(), name -> new Usage());
		if (grant.viaPrevious())
			record.previousLastUsed = now;
		else
			record.lastUsed = now;
		record.lastAddress = peer;

		if (grant.viaPrevious() && warnedPrevious.add(grant.name()))
			logger.warn("Management key '" + grant.name() + "' authenticated with its PREVIOUS secret, from " + peer
					+ " - move that caller to the current secret before the previous one ends"
					+ (grant.master() ? " (front-cache.api-key.previous)" : ""));
	}

	private void logExpired(String name, String what, long now, String peer) {
		Long last = expiredLogged.get(name);
		if (null != last && now - last < EXPIRED_LOG_MILLIS)
			return;
		expiredLogged.put(name, now);
		logger.warn("Management key '" + name + "' was refused: its " + what + " (from " + peer + ")");
	}

	// ---- startup -----------------------------------------------------------------------------------------------

	/**
	 * Says once, at the engine's start, how the management API is guarded - and never with what.
	 *
	 * <ul>
	 * <li>no api-key and no keys file: a WARN that the management API is open</li>
	 * <li>an api-key that is a published sample: an ERROR</li>
	 * <li>{@code front-cache.api-key.previous} without a current key: a WARN that it is ignored</li>
	 * </ul>
	 */
	public static void logStartup(Logger log) {
		ManagementKeys keys = get();
		keys.poll();
		synchronized (keys) {
			keys.warnedPrevious.clear();
		}

		String master = ApiKey.configured();
		boolean present = keys.snapshot.present();
		if (master.isEmpty() && !present)
			log.warn("No front-cache.api-key and no conf/" + ManagementKeysFile.FILE_NAME + ": the management API"
					+ " (/frontcache-io) and /fc-metrics are OPEN to whoever reaches them - only set-config,"
					+ " put-to-cache and plugin writes are refused. Set front-cache.api-key, or add named keys");
		else if (!present)
			log.info("Management API keyed by front-cache.api-key; no conf/" + ManagementKeysFile.FILE_NAME
					+ " (named, scoped keys)");

		if (!master.isEmpty() && SAMPLE_KEYS.contains(master))
			log.error("front-cache.api-key is a PUBLISHED SAMPLE value - anyone who read the README holds this node's"
					+ " management key. Set a generated one (openssl rand -hex 32). A later release refuses it");

		if (master.isEmpty() && !ApiKey.previous().isEmpty())
			log.warn(ApiKey.PREVIOUS_API_KEY_PROPERTY + " is set but " + ApiKey.API_KEY_PROPERTY + " is not - the"
					+ " previous value is only ever accepted beside a current one, so it is ignored");
	}

	// ---- sources -----------------------------------------------------------------------------------------------

	/** {@code FRONTCACHE_HOME/conf/management-keys.conf}, else the class path's, as every conf file is found. */
	private static final class ConfSource implements Source {

		@Override
		public String stamp() {
			File file = homeFile();
			if (null != file)
				return FileSource.stampOf(file);
			URL url = classPath();
			if (null == url)
				return null;
			File local = asFile(url);
			return (null != local) ? FileSource.stampOf(local) : "classpath:" + url;
		}

		@Override
		public byte[] read() throws IOException {
			File file = homeFile();
			if (null != file)
				return Files.readAllBytes(file.toPath());
			URL url = classPath();
			if (null == url)
				throw new IOException("gone");
			try (InputStream in = url.openStream()) {
				return in.readAllBytes();
			}
		}

		private static File homeFile() {
			File file = FCConfig.getWritableConfigFile(ManagementKeysFile.FILE_NAME);
			return (null != file && file.isFile()) ? file : null;
		}

		private static URL classPath() {
			ClassLoader loader = FCConfig.class.getClassLoader();
			return (null == loader) ? null : loader.getResource(ManagementKeysFile.FILE_NAME);
		}

		private static File asFile(URL url) {
			if (!"file".equals(url.getProtocol()))
				return null;
			try {
				return new File(url.toURI());
			} catch (URISyntaxException | IllegalArgumentException e) {
				return null;
			}
		}
	}

	/** One file - what a test reads. */
	private static final class FileSource implements Source {

		private final File file;

		FileSource(File file) {
			this.file = file;
		}

		@Override
		public String stamp() {
			return file.isFile() ? stampOf(file) : null;
		}

		@Override
		public byte[] read() throws IOException {
			return Files.readAllBytes(file.toPath());
		}

		static String stampOf(File file) {
			return file.length() + ":" + file.lastModified();
		}
	}

	/** For the report: every key in force, in file order. */
	public Map<String, ManagementKey> byName() {
		Map<String, ManagementKey> byName = new LinkedHashMap<>();
		for (ManagementKey key : keys())
			byName.put(key.name(), key);
		return Collections.unmodifiableMap(byName);
	}
}
