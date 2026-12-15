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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import org.frontcache.FCConfig;
import org.frontcache.core.Cidr;
import org.frontcache.core.CidrSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The lists under {@code conf/lists/} - the ones that change while the node runs. A {@code client-ip:@lists/...} or
 * {@code ja4:@lists/...} predicate reads its list through here rather than copying it at load: a plugin's
 * {@code PluginContext.writeList} replaces the list in place, and every rule naming it - in guard-rules.conf and
 * bots.conf alike - sees the new content at once, with no reload. (Until 2.16.0 this was {@code IpLists}, addresses
 * only.)
 *
 * <p>Two things differ from any other {@code @file}, because a list here is somebody's moving output: a missing file is
 * an <b>empty list</b> (a WARN, not a refused rule - the plugin that writes it may not have run yet), and an empty list
 * is legal. A rule load re-reads a file whose size or modification time changed since it was read, so an operator's
 * own cron writing here is picked up by the next reload, as before.
 *
 * <p><b>A list is of one {@link Kind}, decided by its content</b>: every entry an address or CIDR block (an address
 * list), or every entry a JA4 pattern (a fingerprint list) - a pattern is never an address, a block never a pattern.
 * A list holding both is read as empty with an ERROR (a plugin's {@code writeList} refuses one whole). A list read by
 * the wrong kind of predicate is empty for that rule, with an ERROR naming both - never entries the other reader then
 * misreads.
 */
public final class LiveLists {

	private static final Logger logger = LoggerFactory.getLogger(LiveLists.class);

	/** The directory under {@code conf/}, with its slash: {@code @lists/banned.txt}. */
	public static final String DIRECTORY = "lists/";

	/** What a list holds - decided by its content. */
	public enum Kind {
		/** Nothing yet - either reader's. */
		EMPTY("empty"),
		/** Addresses and CIDR blocks, read by {@code client-ip:}. */
		ADDRESS("address"),
		/** JA4 patterns, read by {@code ja4:}. */
		FINGERPRINT("fingerprint"),
		/** Unusable as written - both kinds, or too many wildcard patterns: read as empty, with an ERROR. */
		REFUSED("refused");

		private final String label;

		Kind(String label) {
			this.label = label;
		}

		@Override
		public String toString() {
			return label;
		}
	}

	/** One list as the rules read it. */
	public static final class LiveList {

		private final String name;
		// indexed, so a list of tens of thousands of addresses (a plugin's ban list) costs a request a few lookups
		private volatile CidrSet blocks = CidrSet.EMPTY;
		private volatile Ja4Pattern.PatternSet fingerprints = Ja4Pattern.PatternSet.EMPTY;
		private volatile Kind kind = Kind.EMPTY;
		private volatile long modified = -1;
		private volatile long size = -1;

		LiveList(String name) {
			this.name = name;
		}

		/** Whether an address is in one of the list's blocks; false for null, and for a fingerprint list. */
		public boolean contains(String address) {
			return blocks.contains(address);
		}

		/** Whether a normalised JA4 matches one of the list's patterns; false for null, and for an address list. */
		public boolean matchesFingerprint(String ja4) {
			return fingerprints.matches(ja4);
		}

		/** The entries the list holds: blocks or patterns. */
		public int size() {
			return Kind.FINGERPRINT == kind ? fingerprints.size() : blocks.size();
		}

		public Kind kind() {
			return kind;
		}

		public String name() {
			return name;
		}

		private void set(Content content) {
			this.blocks = CidrSet.of(content.blocks);
			this.fingerprints = content.fingerprints;
			this.kind = content.kind;
		}
	}

	/** A list's parsed content, before it is published. */
	public static final class Content {

		final Kind kind;
		final List<Cidr> blocks;
		final Ja4Pattern.PatternSet fingerprints;

		private Content(Kind kind, List<Cidr> blocks, Ja4Pattern.PatternSet fingerprints) {
			this.kind = kind;
			this.blocks = blocks;
			this.fingerprints = fingerprints;
		}

		/** An address list. */
		public static Content addresses(List<Cidr> blocks) {
			return new Content(blocks.isEmpty() ? Kind.EMPTY : Kind.ADDRESS, List.copyOf(blocks), Ja4Pattern.PatternSet.EMPTY);
		}

		/** A fingerprint list. @throws IllegalArgumentException past {@link Ja4Pattern.PatternSet#MAX_WILDCARDS} */
		public static Content fingerprints(List<Ja4Pattern> patterns) {
			Ja4Pattern.PatternSet set = Ja4Pattern.PatternSet.of(patterns);
			return new Content(set.isEmpty() ? Kind.EMPTY : Kind.FINGERPRINT, List.of(), set);
		}

		static Content refused() {
			return new Content(Kind.REFUSED, List.of(), Ja4Pattern.PatternSet.EMPTY);
		}

		public Kind kind() {
			return kind;
		}

		/** The entries it holds - blocks or patterns. */
		public int size() {
			return Kind.FINGERPRINT == kind ? fingerprints.size() : blocks.size();
		}
	}

	/**
	 * Classifies one entry of a list: an address or block, else a JA4 pattern, else neither. Shared with
	 * {@code PluginLists}, so a plugin's list and an operator's are read by one rule.
	 *
	 * @return a {@link Cidr} or a {@link Ja4Pattern}; null when the entry is neither
	 */
	public static Object parseEntry(String entry) {
		Cidr block = Cidr.parse(entry);
		if (null != block)
			return block;
		try {
			return Ja4Pattern.parse(entry);
		} catch (IllegalArgumentException e) {
			return null;
		}
	}

	private static final ConcurrentHashMap<String, LiveList> LISTS = new ConcurrentHashMap<>();

	private LiveLists() {
	}

	/** Whether a {@code @file} name is a live list. */
	public static boolean isLive(String name) {
		return null != name && name.startsWith(DIRECTORY);
	}

	/**
	 * The list a {@code client-ip:} rule names, read from disk when it is new here or its file changed since it was
	 * read. A fingerprint list is empty for it, with an ERROR.
	 *
	 * @param name {@code lists/<file>}, already checked to be a plain path under conf/
	 */
	static LiveList addresses(String name, String expr) {
		return get(name, expr, Kind.ADDRESS);
	}

	/** The list a {@code ja4:} rule names - as {@link #addresses}, for a fingerprint list. */
	static LiveList fingerprints(String name, String expr) {
		return get(name, expr, Kind.FINGERPRINT);
	}

	private static LiveList get(String name, String expr, Kind reader) {
		LiveList list = LISTS.computeIfAbsent(name, LiveList::new);
		synchronized (list) {
			File file = FCConfig.getWritableConfigFile(name);
			if (null == file || !file.isFile()) {
				if (-1 != list.modified || Kind.EMPTY == list.kind)
					logger.warn("conf/{} named by '{}' does not exist - an empty list until it is written", name, expr);
				return list;
			}
			if (file.lastModified() != list.modified || file.length() != list.size) {
				try {
					list.set(read(file, name, expr));
					list.modified = file.lastModified();
					list.size = file.length();
					logger.info("conf/{} read: {} {} entr{}", name, list.size(), list.kind, 1 == list.size() ? "y" : "ies");
				} catch (IOException e) {
					logger.error("Can't read conf/" + name + " named by '" + expr + "' - the list keeps what it held ("
							+ list.size() + " entries)", e);
				}
			}
			checkKind(list, expr, reader);
			return list;
		}
	}

	/** The wrong reader: empty for this rule (the list holds nothing of its kind), and an ERROR. */
	private static void checkKind(LiveList list, String expr, Kind reader) {
		Kind kind = list.kind;
		if (Kind.EMPTY == kind || Kind.REFUSED == kind || reader == kind)
			return;
		logger.error("conf/{} is {} list and '{}' reads {} list - it matches nothing for this rule", list.name,
				article(kind), expr, article(reader));
	}

	private static String article(Kind kind) {
		return (Kind.ADDRESS == kind ? "an " : "a ") + kind;
	}

	/** {@code writeList}'s last step: the file was replaced, and this is what it now holds. */
	public static void publish(String name, Content content, File file) {
		LiveList list = LISTS.computeIfAbsent(name, LiveList::new);
		synchronized (list) {
			list.set(content);
			list.modified = file.lastModified();
			list.size = file.length();
		}
	}

	/** For tests: forgets every list. */
	static void clear() {
		LISTS.clear();
	}

	private static Content read(File file, String name, String expr) throws IOException {
		List<Cidr> blocks = new ArrayList<>();
		List<Ja4Pattern> patterns = new ArrayList<>();
		try (BufferedReader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
			String line;
			int number = 0;
			while (null != (line = reader.readLine())) {
				number++;
				String trimmed = line.trim();
				if (trimmed.isEmpty() || trimmed.startsWith("#"))
					continue;
				Object entry = parseEntry(trimmed);
				if (entry instanceof Cidr block)
					blocks.add(block);
				else if (entry instanceof Ja4Pattern pattern)
					patterns.add(pattern);
				else
					logger.error("Ignoring unparseable entry '" + trimmed + "' (conf/" + name + ":" + number + ") named by '"
							+ expr + "' - expected an address, an address/prefix or a JA4 pattern");
			}
		}
		if (!blocks.isEmpty() && !patterns.isEmpty()) {
			logger.error("conf/{} holds {} address block(s) AND {} JA4 pattern(s) - a list is of one kind, so it is read as"
					+ " empty; split it into two files", name, blocks.size(), patterns.size());
			return Content.refused();
		}
		if (!patterns.isEmpty()) {
			try {
				return Content.fingerprints(patterns);
			} catch (IllegalArgumentException e) {
				logger.error("conf/{} is read as empty: {}", name, e.getMessage());
				return Content.refused();
			}
		}
		return Content.addresses(blocks);
	}
}
