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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;

import org.frontcache.FCConfig;
import org.frontcache.core.FCHeaders;
import org.frontcache.core.RequestContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import jakarta.servlet.http.HttpServletRequest;

/**
 * The node's memory of its own recent guard answers and challenge results (2.17.0) - what
 * {@code guard-lookup} reads to answer "what happened to request {@code 8e1c…}" and "what did this node do to
 * {@code 203.0.113.7}" without a shell and a {@code grep}.
 *
 * <p><b>What is recorded</b>: every guard ANSWER - reject, redirect, challenge, at once or held
 * ({@code delay:<d> => ...}) - and every challenge result the node's evidence signer is told. Not a dry-run match (it
 * changed nothing for the visitor, and a dry-run rule over every page would flush the journal in seconds), not a
 * {@code delay:} alone (served, only slower - the request log has {@code <rule>:delayed}), not a served request.
 *
 * <p><b>Two rings, so a flood does not erase the person.</b> {@link #NAVIGATIONS_PROPERTY}: a top-level request whose
 * {@code Accept} names {@code text/html} - a browser's navigation, the request a person sees a block page for and the
 * only kind whose id reaches a support ticket - and challenge results. {@link #OTHER_PROPERTY}: everything else (API
 * clients, scanners, includes). A {@code curl} flood then cannot push a customer's entry out; a flood of browser-shaped
 * requests still can, and {@link #coverage()} says how far back each ring reaches - "not found" must never read as "not
 * refused".
 *
 * <p><b>Never part of the decision</b>: written after the answer is sent, never read on the request path, one
 * allocation and one store per answer, lock-free, and it never throws into the request (a failure is counted and
 * logged once). Process-scoped and in memory only: a restart empties it, which {@link #since()} tells the reader.
 * Static state is otherwise hostile to tests, so {@link #configure} and {@link #reset} exist for them.
 */
public final class GuardJournal {

	private static final Logger logger = LoggerFactory.getLogger(GuardJournal.class);

	public static final String NAVIGATIONS_PROPERTY = "front-cache.guard-rules.journal.navigations";
	public static final String OTHER_PROPERTY = "front-cache.guard-rules.journal.other";

	public static final int DEFAULT_SIZE = 4096;
	public static final int MAX_SIZE = 65536;

	/** The longest path an entry keeps. */
	public static final int MAX_PATH = 256;
	/** The longest user agent an entry keeps. */
	public static final int MAX_USER_AGENT = 200;

	public static final String RING_NAVIGATIONS = "navigations";
	public static final String RING_OTHER = "other";

	/**
	 * How far back one ring reaches - on the wire with every lookup, so "not found" is read against it.
	 *
	 * @param ring    {@link #RING_NAVIGATIONS} or {@link #RING_OTHER}
	 * @param size    the entries it holds at most; 0 - switched off
	 * @param written the entries written since {@code since}
	 * @param wrapped whether older entries have been overwritten - then {@code oldest} is how far back it reaches
	 * @param oldest  the oldest entry's time, millis; 0 when the ring is empty
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public record Coverage(String ring, int size, long written, boolean wrapped, long oldest) {
	}

	private static final class Ring {

		private final String name;
		private final int size;
		private final AtomicReferenceArray<GuardJournalEntry> slots;
		private final AtomicLong written = new AtomicLong();

		Ring(String name, int size) {
			this.name = name;
			this.size = size;
			this.slots = new AtomicReferenceArray<>(Math.max(1, size));
		}

		void add(GuardJournalEntry entry) {
			if (0 == size)
				return;
			long index = written.getAndIncrement();
			slots.set((int) (index % size), entry);
		}

		void collect(Predicate<GuardJournalEntry> wanted, List<GuardJournalEntry> into) {
			for (int i = 0; i < size; i++) {
				GuardJournalEntry entry = slots.get(i);
				if (null != entry && wanted.test(entry))
					into.add(entry);
			}
		}

		Coverage coverage() {
			long count = written.get();
			long oldest = 0;
			for (int i = 0; i < size; i++) {
				GuardJournalEntry entry = slots.get(i);
				if (null != entry && (0 == oldest || entry.time() < oldest))
					oldest = entry.time();
			}
			return new Coverage(name, size, count, count > size, oldest);
		}
	}

	private static volatile Ring navigations;
	private static volatile Ring other;
	private static volatile long since = processStart();

	private static final LongAdder failed = new LongAdder();
	private static volatile boolean failureLogged;

	private GuardJournal() {
	}

	/** The JVM's start - nothing before it can be in the journal, and it is what "the node restarted" means to a reader. */
	private static long processStart() {
		try {
			return java.lang.management.ManagementFactory.getRuntimeMXBean().getStartTime();
		} catch (RuntimeException | Error e) {
			return System.currentTimeMillis();
		}
	}

	/** The rings as the node's properties size them - read once, on first use, like the limiter's slots. */
	private static Ring navigations() {
		Ring ring = navigations;
		if (null == ring) {
			synchronized (GuardJournal.class) {
				if (null == navigations) {
					navigations = new Ring(RING_NAVIGATIONS, size(NAVIGATIONS_PROPERTY));
					other = new Ring(RING_OTHER, size(OTHER_PROPERTY));
				}
				ring = navigations;
			}
		}
		return ring;
	}

	private static Ring other() {
		navigations();
		return other;
	}

	private static int size(String property) {
		String value = FCConfig.getProperty(property, Integer.toString(DEFAULT_SIZE));
		try {
			int size = Integer.parseInt(value.trim());
			if (0 > size || size > MAX_SIZE) {
				logger.warn("{} = {} is outside 0-{} - using {}", property, value, MAX_SIZE, DEFAULT_SIZE);
				return DEFAULT_SIZE;
			}
			return size;
		} catch (NumberFormatException e) {
			logger.warn("{} = {} is not a number - using {}", property, value, DEFAULT_SIZE);
			return DEFAULT_SIZE;
		}
	}

	/** For tests: rings of these sizes, emptied. */
	static synchronized void configure(int navigationsSize, int otherSize) {
		navigations = new Ring(RING_NAVIGATIONS, navigationsSize);
		other = new Ring(RING_OTHER, otherSize);
		since = System.currentTimeMillis();
		failed.reset();
	}

	/** For tests: the rings are read from the properties again at their next use. */
	static synchronized void reset() {
		navigations = null;
		other = null;
		since = processStart();
		failed.reset();
	}

	/**
	 * A guard answer was sent - {@code FrontCacheEngine.applyGuardAction}, after the response was written.
	 *
	 * @param page whether the answer was the rule's block page
	 */
	public static void answer(RequestContext context, GuardRule rule, GuardAction action, int status, long heldMillis,
			boolean page)
	{
		try {
			GuardJournalEntry entry = new GuardJournalEntry(System.currentTimeMillis(), GuardJournalEntry.ANSWER,
					context.getRequestId(), context.getRequestType(), context.getResolvedClientIP(), method(context),
					context.getFrontCacheHost(), cap(context.getRequestURI(), MAX_PATH), rule.getLogName(),
					action.getDisposition(), status, heldMillis,
					(GuardAction.Type.CHALLENGE == action.getType()) ? action.getProvider() : null, null,
					context.getGuardSummary(), context.getClientType(), context.getClientTypeRule(),
					context.getVisitorType(), cap(context.getUserAgent(), MAX_USER_AGENT), context.getTlsFingerprint(),
					page);
			(isNavigation(context) ? navigations() : other()).add(entry);
		} catch (RuntimeException e) {
			failed(e);
		}
	}

	/** A challenge plugin told the node's evidence signer how a challenge was answered - a person's, so a navigation. */
	public static void challengeResult(RequestContext context, String provider, String outcome)
	{
		try {
			navigations().add(new GuardJournalEntry(System.currentTimeMillis(), GuardJournalEntry.CHALLENGE_RESULT,
					context.getRequestId(), context.getRequestType(), context.getResolvedClientIP(), method(context),
					context.getFrontCacheHost(), cap(context.getRequestURI(), MAX_PATH), null, null, 0, 0, provider,
					outcome, context.getGuardSummary(), context.getClientType(), context.getClientTypeRule(),
					context.getVisitorType(), cap(context.getUserAgent(), MAX_USER_AGENT), context.getTlsFingerprint(),
					false));
		} catch (RuntimeException e) {
			failed(e);
		}
	}

	private static void failed(RuntimeException e) {
		failed.increment();
		if (!failureLogged) {
			failureLogged = true;
			logger.warn("A guard answer could not be journaled (counted in guard-lookup's 'failed'; logged once): " + e, e);
		}
	}

	/**
	 * A browser's navigation: top-level, not {@code HEAD}, {@code Accept} naming {@code text/html} - {@link GuardPage}'s
	 * test for who gets an HTML page. A recycled request is not one.
	 */
	static boolean isNavigation(RequestContext context)
	{
		if (!FCHeaders.COMPONENT_TOPLEVEL.equals(context.getRequestType()))
			return false;
		HttpServletRequest request = context.getRequest();
		if (null == request)
			return false;
		try {
			if ("HEAD".equalsIgnoreCase(request.getMethod()))
				return false;
			String accept = request.getHeader("Accept");
			return null != accept && -1 < accept.toLowerCase(Locale.ROOT).indexOf("text/html");
		} catch (Exception e) {
			return false;
		}
	}

	private static String method(RequestContext context) {
		HttpServletRequest request = context.getRequest();
		if (null == request)
			return null;
		try {
			return request.getMethod();
		} catch (Exception e) {
			return null;
		}
	}

	private static String cap(String value, int max) {
		return (null == value || value.length() <= max) ? value : value.substring(0, max);
	}

	/** @return the entries of a request id - a page's answer and its includes', its challenge results - newest first */
	public static List<GuardJournalEntry> byRequestId(String requestId, int max) {
		return find(entry -> requestId.equals(entry.requestId()), max);
	}

	/** @return the entries of a canonical address, newest first */
	public static List<GuardJournalEntry> byAddress(String address, int max) {
		return find(entry -> address.equals(entry.address()), max);
	}

	private static List<GuardJournalEntry> find(Predicate<GuardJournalEntry> wanted, int max) {
		List<GuardJournalEntry> found = new ArrayList<>();
		navigations().collect(wanted, found);
		other().collect(wanted, found);
		found.sort(Comparator.comparingLong(GuardJournalEntry::time).reversed());
		return (found.size() > max) ? new ArrayList<>(found.subList(0, max)) : found;
	}

	/** @return how far back each ring reaches */
	public static List<Coverage> coverage() {
		return List.of(navigations().coverage(), other().coverage());
	}

	/** @return the JVM's start (or a test's {@link #configure}) - the journal holds nothing older */
	public static long since() {
		return since;
	}

	/** @return the answers that could not be journaled since {@link #since()} */
	public static long failed() {
		return failed.sum();
	}
}
