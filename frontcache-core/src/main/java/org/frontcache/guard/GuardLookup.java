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

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.frontcache.bots.BotRule;
import org.frontcache.core.Cidr;
import org.frontcache.core.ClientIpResolver;
import org.frontcache.guard.ratelimit.PaceSchedule;
import org.frontcache.guard.ratelimit.PaceSpec;
import org.frontcache.guard.ratelimit.RateKey;
import org.frontcache.guard.ratelimit.RateLimitPredicate;
import org.frontcache.guard.ratelimit.RateLimitSpec;
import org.frontcache.guard.ratelimit.WindowLimiter;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * What this node holds against an address now (2.17.0) - the address half of {@code guard-lookup}: the live
 * lists that contain it and who wrote the entry, the rules whose {@code client-ip:} names it, how far it is into every
 * bucket an address alone keys, and whether it is a trusted proxy. The journal half is {@link GuardJournal}.
 *
 * <p>Management path only, and <b>read-only</b>: the limiter and the pace schedules are read without writing
 * ({@link WindowLimiter#count}, {@link PaceSchedule#waitOf}), so a lookup never takes a slot. The one file read is the
 * lists' - the {@code CidrSet} a rule reads keeps no comments, and the comment above an entry is the only place a list
 * says which feed, plugin or rule put it there - bounded per file and in number of files.
 *
 * <p>Every record here is the wire's, {@code @JsonIgnoreProperties(ignoreUnknown = true)}, so a newer node's field never
 * breaks an older reader.
 */
public final class GuardLookup {

	/** Entries a request id returns at most - a page, its includes and its challenge results. */
	public static final int MAX_BY_REQUEST_ID = 50;
	/** Entries an address returns at most, newest first. */
	public static final int MAX_BY_ADDRESS = 200;
	/** Distinct addresses a request id's entries are explained for. */
	public static final int MAX_ADDRESSES = 10;

	static final int MAX_LIST_FILES = 64;
	static final long MAX_LIST_BYTES = 16L * 1024 * 1024;
	static final int MAX_ENTRIES_PER_LIST = 20;

	/** The owner of a list without a plugin's marker line. */
	public static final String OWNER_OPERATOR = "operator";

	private static final String MARKER = "# managed by plugin ";

	/**
	 * One entry of a list holding the address.
	 *
	 * @param block   the entry as written (an address or a CIDR block)
	 * @param comment the comment line directly above it, or null - a plugin's {@code # until … - <rule>}, a feeder's source
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public record ListEntry(String block, String comment) {
	}

	/**
	 * A live list ({@code conf/lists/}) holding the address.
	 *
	 * @param list      the list's name, {@code lists/<file>}
	 * @param owner     {@code plugin:<id>} from the list's marker line, else {@link #OWNER_OPERATOR} - never assumed
	 * @param readBy    the guard and bots.conf rules naming the list - none: the list refuses nobody
	 * @param entries   the entries holding the address, at most {@value #MAX_ENTRIES_PER_LIST}
	 * @param truncated whether the file was larger than this read takes - then a missing entry proves nothing
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public record ListHit(String list, String owner, List<String> readBy, List<ListEntry> entries, boolean truncated) {
	}

	/**
	 * A rule whose {@code client-ip:} predicate names the address - <i>named by</i>, never <i>matches</i>: the rule may
	 * need its other predicates too.
	 *
	 * @param rule      the rule's name
	 * @param file      {@code guard-rules.conf} or {@code bots.conf}
	 * @param predicate the predicate as written, a {@code !} included
	 * @param dryRun    whether the rule only observes
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public record NamedBy(String rule, String file, String predicate, boolean dryRun) {
	}

	/**
	 * One bucket - a {@code rate:}, a {@code cost=score:} window or a {@code pace:} - as it stands for the address.
	 *
	 * @param bucket          the bucket's name
	 * @param type            {@code rate}, {@code score} or {@code pace}
	 * @param rules           the rules counting in it
	 * @param key             what it counts by, as written ({@code ip}, {@code prefix:22,56}, {@code cookie:sid}…)
	 * @param counts          what it counts ({@code requests}, {@code status}, {@code miss}, {@code origin-time},
	 *                        {@code score}); {@code pace} for a pace
	 * @param limit           the limit; a pace's {@code n}
	 * @param windowSeconds   the window
	 * @param readable        false when an address alone is no key ({@code ip-ua}) - then nothing below is read
	 * @param addressFallback true for a {@code header:} / {@code cookie:} / {@code ja4} key: the count read is of the
	 *                        requests WITHOUT that header, cookie or fingerprint
	 * @param count           this window's count (milliseconds for {@code origin-time}); for a pace, 0
	 * @param over            whether the address's next request is refused by it (a pace: would wait past max-wait)
	 * @param secondsLeft     while over, until the window rolls over (a pace: until its turn); else 0
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public record Bucket(String bucket, String type, List<String> rules, String key, String counts, int limit,
			long windowSeconds, boolean readable, boolean addressFallback, long count, boolean over, long secondsLeft) {
	}

	/**
	 * Everything this node holds against one address now.
	 *
	 * @param address      the canonical address
	 * @param trustedProxy whether it is a configured trusted proxy - an answer to it refused everyone behind it
	 * @param lists        the live lists holding it
	 * @param namedBy      the rules whose {@code client-ip:} names it
	 * @param buckets      every bucket of the node's rules, read for it
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public record AddressFacts(String address, boolean trustedProxy, List<ListHit> lists, List<NamedBy> namedBy,
			List<Bucket> buckets) {
	}

	private GuardLookup() {
	}

	/**
	 * @return the canonical form of an address literal - the resolver's, so it compares with the journal's addresses and
	 *         keys the limiter as a request does - or null when the text is not one (a CIDR block, a host name)
	 */
	public static String canonical(String text) {
		if (null == text || -1 < text.indexOf('/'))
			return null;
		InetAddress address = Cidr.parseAddress(text);
		return (null != address) ? address.getHostAddress() : null;
	}

	/** Whether a request id may be searched for - the shape a node makes ({@link GuardPage#SAFE_REQUEST_ID}). */
	public static boolean isRequestId(String text) {
		return null != text && GuardPage.SAFE_REQUEST_ID.matcher(text).matches();
	}

	/**
	 * @param address    a canonical address ({@link #canonical})
	 * @param guardRules the guard rules the node runs
	 * @param botRules   the bots.conf rules the node runs
	 * @param listsDir   {@code conf/lists/}, or null when the node has no conf directory
	 */
	public static AddressFacts facts(String address, List<GuardRule> guardRules, List<BotRule> botRules, File listsDir,
			ClientIpResolver resolver)
	{
		return new AddressFacts(address, null != resolver && resolver.isTrustedProxy(address),
				lists(address, guardRules, botRules, listsDir), namedBy(address, guardRules, botRules),
				buckets(address, guardRules));
	}

	// ---- lists ----------------------------------------------------------------------------------------------------

	static List<ListHit> lists(String address, List<GuardRule> guardRules, List<BotRule> botRules, File listsDir) {
		List<ListHit> hits = new ArrayList<>();
		if (null == listsDir || !listsDir.isDirectory())
			return hits;
		File[] files = listsDir.listFiles(file -> file.isFile() && file.getName().endsWith(".txt")
				&& !file.getName().startsWith("."));
		if (null == files)
			return hits;
		Arrays.sort(files);
		InetAddress parsed = Cidr.parseAddress(address);
		for (int i = 0; i < files.length && i < MAX_LIST_FILES; i++) {
			ListHit hit = read(files[i], parsed, guardRules, botRules);
			if (null != hit)
				hits.add(hit);
		}
		return hits;
	}

	private static ListHit read(File file, InetAddress address, List<GuardRule> guardRules, List<BotRule> botRules) {
		String name = LiveLists.DIRECTORY + file.getName();
		String owner = OWNER_OPERATOR;
		List<ListEntry> entries = new ArrayList<>();
		boolean truncated = false;
		long bytes = 0;
		try (BufferedReader reader = new BufferedReader(
				new InputStreamReader(Files.newInputStream(file.toPath()), StandardCharsets.UTF_8))) {
			String line;
			boolean first = true;
			String comment = null;
			while (null != (line = reader.readLine())) {
				bytes += line.length() + 1;
				if (bytes > MAX_LIST_BYTES) {
					truncated = true;
					break;
				}
				String trimmed = line.trim();
				if (trimmed.isEmpty())
					continue;
				if (first) {
					first = false;
					if (trimmed.startsWith(MARKER)) {
						owner = "plugin:" + trimmed.substring(MARKER.length()).trim();
						continue;
					}
				}
				if (trimmed.startsWith("#")) {
					comment = trimmed;
					continue;
				}
				Cidr block = Cidr.parse(trimmed);
				if (null != block && block.contains(address) && entries.size() < MAX_ENTRIES_PER_LIST)
					entries.add(new ListEntry(trimmed, comment));
				comment = null;
			}
		} catch (IOException | RuntimeException e) {
			return new ListHit(name, owner, readBy(name, guardRules, botRules), entries, true);
		}
		if (entries.isEmpty() && !truncated)
			return null;
		return new ListHit(name, owner, readBy(name, guardRules, botRules), entries, truncated);
	}

	private static List<String> readBy(String list, List<GuardRule> guardRules, List<BotRule> botRules) {
		List<String> rules = new ArrayList<>();
		String named = "@" + list;
		for (GuardRule rule : guardRules)
			if (names(rule.getPredicates(), named))
				rules.add(rule.getName());
		for (BotRule rule : botRules)
			if (names(rule.getPredicates(), named))
				rules.add(rule.getName());
		return rules;
	}

	private static boolean names(List<GuardPredicate> predicates, String named) {
		for (GuardPredicate predicate : predicates) {
			String described = predicate.describe();
			if (null != described && described.contains(named))
				return true;
		}
		return false;
	}

	// ---- rules naming the address ---------------------------------------------------------------------------------

	static List<NamedBy> namedBy(String address, List<GuardRule> guardRules, List<BotRule> botRules) {
		List<NamedBy> named = new ArrayList<>();
		for (GuardRule rule : guardRules)
			for (GuardPredicate predicate : rule.getPredicates())
				if (predicate.namesAddress(address))
					named.add(new NamedBy(rule.getName(), GuardRuleEngine.GUARD_RULES_CONFIG_FILE, predicate.describe(),
							rule.isDryRun()));
		for (BotRule rule : botRules)
			for (GuardPredicate predicate : rule.getPredicates())
				if (predicate.namesAddress(address))
					named.add(new NamedBy(rule.getName(), org.frontcache.bots.BotClassifier.BOTS_CONFIG_FILE,
							predicate.describe(), rule.isDryRun()));
		return named;
	}

	// ---- buckets --------------------------------------------------------------------------------------------------

	static List<Bucket> buckets(String address, List<GuardRule> guardRules) {
		Map<String, Bucket> buckets = new LinkedHashMap<>();
		long nowMillis = WindowLimiter.nowMillis();
		long nowMicros = PaceSchedule.nowMicros();
		for (GuardRule rule : guardRules) {
			for (GuardPredicate predicate : rule.getPredicates()) {
				if (!(predicate instanceof RateLimitPredicate rate))
					continue;
				WindowLimiter limiter = rate.getLimiter();
				if (null == limiter)
					continue;
				String id = "rate|" + rate.getBucket();
				Bucket known = buckets.get(id);
				buckets.put(id, (null != known) ? withRule(known, rule.getName())
						: rateBucket(address, rule.getName(), rate.getSpec(), limiter, nowMillis));
			}
			GuardAction action = rule.getAction();
			if (null != action && GuardAction.Type.PACE == action.getType() && null != action.getPaceSchedule()) {
				PaceSpec spec = action.getPace();
				String id = "pace|" + spec.getBucket();
				Bucket known = buckets.get(id);
				buckets.put(id, (null != known) ? withRule(known, rule.getName())
						: paceBucket(address, rule.getName(), spec, action.getPaceSchedule(), nowMicros));
			}
		}
		return new ArrayList<>(buckets.values());
	}

	private static Bucket withRule(Bucket bucket, String rule) {
		if (bucket.rules().contains(rule))
			return bucket;
		List<String> rules = new ArrayList<>(bucket.rules());
		rules.add(rule);
		return new Bucket(bucket.bucket(), bucket.type(), rules, bucket.key(), bucket.counts(), bucket.limit(),
				bucket.windowSeconds(), bucket.readable(), bucket.addressFallback(), bucket.count(), bucket.over(),
				bucket.secondsLeft());
	}

	private static Bucket rateBucket(String address, String rule, RateLimitSpec spec, WindowLimiter limiter,
			long nowMillis)
	{
		RateKey rateKey = spec.getKey();
		String type = (null != spec.getScore()) ? "score" : "rate";
		String key = rateKey.keyOfAddress(address);
		long windowSeconds = spec.getWindowMillis() / 1000;
		if (null == key)
			return new Bucket(spec.getBucket(), type, List.of(rule), rateKey.toString(), spec.countsKind(),
					spec.getLimit(), windowSeconds, false, false, 0, false, 0);
		long count = limiter.count(WindowLimiter.hash(spec.getBucket(), key), nowMillis);
		// whether the NEXT request is refused, by the predicate's own comparisons: a deferred rule peeks (refused at the
		// limit), an arrival rule counts it first (count + 1 above the limit - so refused at the limit too), and a score
		// window reads a request that scored nothing with WindowLimiter.over (refused only above it)
		boolean over = (null != spec.getScore()) ? count > spec.getLimit() : count >= spec.getLimit();
		long secondsLeft = over ? (limiter.millisLeft(nowMillis) + 999) / 1000 : 0;
		return new Bucket(spec.getBucket(), type, List.of(rule), rateKey.toString(), spec.countsKind(), spec.getLimit(),
				windowSeconds, true, rateKey.isAddressFallback(), count, over, secondsLeft);
	}

	private static Bucket paceBucket(String address, String rule, PaceSpec spec, PaceSchedule schedule, long nowMicros) {
		RateKey rateKey = spec.getKey();
		String key = rateKey.keyOfAddress(address);
		long windowSeconds = spec.getWindowMillis() / 1000;
		if (null == key)
			return new Bucket(spec.getBucket(), "pace", List.of(rule), rateKey.toString(), "pace", spec.getCount(),
					windowSeconds, false, false, 0, false, 0);
		long wait = schedule.waitOf(WindowLimiter.hash(spec.getBucket(), key), nowMicros, spec.getToleranceMicros());
		boolean over = wait > spec.getMaxWaitMillis() * 1000L;
		long secondsLeft = (0 < wait) ? (wait + 999_999) / 1_000_000 : 0;
		return new Bucket(spec.getBucket(), "pace", List.of(rule), rateKey.toString(), "pace", spec.getCount(),
				windowSeconds, true, rateKey.isAddressFallback(), 0, over, secondsLeft);
	}
}
