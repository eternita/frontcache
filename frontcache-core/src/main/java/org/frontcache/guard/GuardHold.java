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

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongConsumer;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.http.HttpServletRequest;

import org.frontcache.FCConfig;
import org.frontcache.core.RequestContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Where a guard rule's held answer waits ({@code delay:<d> => <answer>}, 2.15.0): the parking lot.
 *
 * <b>A held request never holds a thread.</b> The node's servlet is synchronous and its container has a fixed pool, so
 * a {@code Thread.sleep} here would hand the pool to the client being slowed down - forty requests a second from one
 * listed address would keep two hundred threads asleep. A held request is put into Servlet async instead: the request
 * thread returns, one timer thread ({@code fc-guard-hold}) releases it when its time is up, and the answer is written
 * on a container thread ({@link AsyncContext#start}), never on the timer's, so one slow client cannot stall every other
 * release. While parked a request costs an {@link AsyncContext}, a timer entry and its open connection.
 *
 * <b>Past a bound the answer is sent at once - a bound never turns into an allow.</b> The node holds at most
 * {@value #MAX_HELD_PROPERTY} requests ({@value #DEFAULT_MAX_HELD}), and at most {@value #MAX_HELD_PER_CLIENT_PROPERTY}
 * per resolved client address ({@value #DEFAULT_MAX_HELD_PER_CLIENT}, above a browser's six connections per host). A
 * container that cannot hold - the servlet or a filter in front of it is not {@code async-supported} - answers at once
 * too, WARNing once per rule. {@value #ENABLED_PROPERTY} {@code = false} holds nothing, read at startup.
 *
 * Process-wide, like the rate-limit registry: a reload does not touch a held request (it keeps the answer it was
 * decided with), and {@link #shutdown} - the engine's, at a node's stop - releases every one at once, so a stop never
 * leaves connections a proxy would turn into 502s.
 */
public final class GuardHold {

	public static final String MAX_HELD_PROPERTY = "front-cache.guard-rules.delay.max-held";
	public static final String MAX_HELD_PER_CLIENT_PROPERTY = "front-cache.guard-rules.delay.max-held-per-client";
	public static final String ENABLED_PROPERTY = "front-cache.guard-rules.delay.enabled";

	public static final int DEFAULT_MAX_HELD = 2000;
	public static final int DEFAULT_MAX_HELD_PER_CLIENT = 8;

	/** Added to the hold for the container's own timeout - a backstop that answers if the timer never fires. */
	static final long CONTAINER_BACKSTOP_MILLIS = 5000L;

	/** Why a request was answered without its hold - the {@code reason} label of {@code frontcache_guard_hold_skipped_total}. */
	public enum Skip {
		NODE_FULL("node-full"), CLIENT_FULL("client-full"), NO_ASYNC("no-async"), DISCONNECTED("disconnected");

		private final String reason;

		Skip(String reason) {
			this.reason = reason;
		}

		public String reason() {
			return reason;
		}
	}

	/** The clock that releases a held request - a scheduled executor, or a test's hand. */
	interface Timer {
		/** @return something that cancels the task, or null */
		Runnable schedule(Runnable task, long delayMillis);

		void shutdown();
	}

	private static final Logger logger = LoggerFactory.getLogger(GuardHold.class);

	private static volatile GuardHold instance;

	private final boolean enabled;
	private final int maxHeld;
	private final int maxHeldPerClient;
	private final Timer timer;

	private final AtomicInteger held = new AtomicInteger();
	private final ConcurrentHashMap<String, Integer> heldPerClient = new ConcurrentHashMap<String, Integer>();
	private final Set<Held> parked = ConcurrentHashMap.newKeySet();

	// per rule name: bounded by the names the config has ever had, which an operator writes
	private final ConcurrentHashMap<String, LongAdder> heldMillis = new ConcurrentHashMap<String, LongAdder>();
	private final ConcurrentHashMap<String, LongAdder> skipped = new ConcurrentHashMap<String, LongAdder>();
	private final Set<String> warnedNoAsync = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

	GuardHold(boolean enabled, int maxHeld, int maxHeldPerClient, Timer timer) {
		this.enabled = enabled;
		this.maxHeld = maxHeld;
		this.maxHeldPerClient = maxHeldPerClient;
		this.timer = timer;
	}

	/** The node's, built from frontcache.properties on first use. Read per held request, so no lock once built. */
	public static GuardHold getInstance()
	{
		GuardHold built = instance;
		if (null != built)
			return built;
		return build();
	}

	private static synchronized GuardHold build()
	{
		if (null == instance)
		{
			instance = new GuardHold(Boolean.parseBoolean(FCConfig.getProperty(ENABLED_PROPERTY, "true")),
					positive(MAX_HELD_PROPERTY, DEFAULT_MAX_HELD), positive(MAX_HELD_PER_CLIENT_PROPERTY, DEFAULT_MAX_HELD_PER_CLIENT),
					new ExecutorTimer());
			if (!instance.enabled)
				logger.info("Guard holds are off (" + ENABLED_PROPERTY + "=false): every delay: answers at once");
		}
		return instance;
	}

	/** @return the node's, or null before the first use - a metrics scrape must not be what builds it */
	public static GuardHold existingInstance() {
		return instance;
	}

	/**
	 * Releases every held request now and stops the timer - the node is stopping. The next use builds a new one.
	 */
	public static void shutdown()
	{
		GuardHold stopping;
		synchronized (GuardHold.class) {
			stopping = instance;
			instance = null;
		}
		if (null != stopping)
			stopping.releaseAll();
	}

	private static int positive(String property, int defaultValue)
	{
		String value = FCConfig.getProperty(property);
		if (null == value || 0 == value.trim().length())
			return defaultValue;
		try {
			int parsed = Integer.parseInt(value.trim());
			if (0 < parsed)
				return parsed;
		} catch (NumberFormatException e) { }
		logger.warn(property + "=" + value + " is not a positive whole number - using " + defaultValue);
		return defaultValue;
	}

	/**
	 * Holds a request for {@code holdMillis}, then runs {@code answer} on a container thread and completes it.
	 *
	 * @param rule   the rule's name, for the metrics and the log
	 * @param answer writes the answer and its log line; given how long the request was actually held, in milliseconds
	 * @return true when the request is parked (the caller's thread returns at once); false when it was not - past a
	 *         bound, with holds off, or in a container that cannot hold - and the caller answers now
	 */
	public boolean park(RequestContext context, String rule, long holdMillis, LongConsumer answer)
	{
		if (!enabled || 0 >= holdMillis)
			return false;

		HttpServletRequest request = context.getRequest();
		if (null == request)
			return false;

		if (!request.isAsyncSupported())
		{
			skip(rule, Skip.NO_ASYNC);
			if (warnedNoAsync.add(rule))
				logger.warn("Guard rule '" + rule + "' holds its answer, but this container cannot hold a request without a"
						+ " thread - it is answered at once. Declare FrontCacheServlet or FrontCacheFilter, and every filter"
						+ " in front of it, <async-supported>true</async-supported> in web.xml");
			return false;
		}

		String client = context.getRateLimitKey();
		if (null == client)
			client = "-";

		Skip full = acquire(client);
		if (null != full)
		{
			skip(rule, full);
			return false;
		}

		AsyncContext async;
		try {
			async = request.startAsync();
			async.setTimeout(holdMillis + CONTAINER_BACKSTOP_MILLIS);
		} catch (RuntimeException e) {
			// a container that said it could and then could not - IllegalStateException, typically
			releaseSlots(client);
			skip(rule, Skip.NO_ASYNC);
			logger.debug("Guard rule '" + rule + "': could not hold the request - answering at once: " + e);
			return false;
		}

		Held parkedRequest = new Held(async, client, rule, answer);
		parked.add(parkedRequest);
		async.addListener(parkedRequest);
		parkedRequest.cancel = timer.schedule(parkedRequest::release, holdMillis);
		return true;
	}

	/** @return the full bound, or null with a slot taken on both */
	private Skip acquire(String client)
	{
		if (maxHeld < held.incrementAndGet())
		{
			held.decrementAndGet();
			return Skip.NODE_FULL;
		}

		boolean[] over = { false };
		heldPerClient.compute(client, (key, count) -> {
			int now = (null == count) ? 0 : count;
			if (maxHeldPerClient <= now)
			{
				over[0] = true;
				return count;
			}
			return now + 1;
		});

		if (over[0])
		{
			held.decrementAndGet();
			return Skip.CLIENT_FULL;
		}
		return null;
	}

	private void releaseSlots(String client)
	{
		heldPerClient.computeIfPresent(client, (key, count) -> (1 >= count) ? null : count - 1);
		held.decrementAndGet();
	}

	private void skip(String rule, Skip reason) {
		skipped.computeIfAbsent(rule + '\u0000' + reason.reason(), k -> new LongAdder()).increment();
	}

	/** Every held request, answered now. */
	void releaseAll()
	{
		for (Held parkedRequest : parked)
			parkedRequest.release();
		timer.shutdown();
	}

	/** @return requests parked now */
	public int getHeld() {
		return held.get();
	}

	/** @return requests parked now for this client address */
	int getHeld(String client) {
		Integer count = heldPerClient.get(client);
		return (null == count) ? 0 : count;
	}

	/** @return seconds the rule's requests were held, since the node started */
	public double getHeldSeconds(String rule) {
		LongAdder millis = heldMillis.get(rule);
		return (null == millis) ? 0 : millis.sum() / 1000.0;
	}

	/** @return the rule's requests answered without their hold for this reason, since the node started */
	public long getSkipped(String rule, Skip reason) {
		LongAdder count = skipped.get(rule + '\u0000' + reason.reason());
		return (null == count) ? 0 : count.sum();
	}

	/** One held request. Exactly one of release, the container's timeout, its error or its completion ends it. */
	private final class Held implements AsyncListener {

		private final AsyncContext async;
		private final String client;
		private final String rule;
		private final LongConsumer answer;
		private final long parkedAt = System.nanoTime();
		private final AtomicBoolean done = new AtomicBoolean();
		volatile Runnable cancel;

		Held(AsyncContext async, String client, String rule, LongConsumer answer) {
			this.async = async;
			this.client = client;
			this.rule = rule;
			this.answer = answer;
		}

		/** The timer's, or the shutdown's: the answer, on a container thread. */
		void release()
		{
			if (!end())
				return;
			try {
				async.start(this::answer);
			} catch (RuntimeException e) {
				// the container would not dispatch (stopping) - write it from here, the response is a few bytes
				answer();
			}
		}

		/** Writes the answer and its log line, then completes the request. */
		private void answer()
		{
			try {
				answer.accept(heldMillis());
			} catch (RuntimeException e) {
				logger.debug("Guard rule '" + rule + "': error answering a held request: " + e);
			} finally {
				try {
					async.complete();
				} catch (RuntimeException e) { } // already completed by the container
			}
		}

		/** @return true for the one caller that ends this request; it gives back the slots and counts the time */
		private boolean end()
		{
			if (!done.compareAndSet(false, true))
				return false;
			parked.remove(this);
			releaseSlots(client);
			heldMillis.computeIfAbsent(rule, k -> new LongAdder()).add(heldMillis());
			Runnable c = cancel;
			if (null != c)
				c.run();
			return true;
		}

		private long heldMillis() {
			return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - parkedAt);
		}

		@Override
		public void onTimeout(AsyncEvent event)
		{
			// the backstop: the timer never fired - answer now, on this container thread
			if (end())
				answer();
		}

		@Override
		public void onError(AsyncEvent event)
		{
			// the client went away while held: the answer is still logged - its writes fail quietly
			if (end())
			{
				skip(rule, Skip.DISCONNECTED);
				answer();
			}
		}

		@Override
		public void onComplete(AsyncEvent event) {
			end();
		}

		@Override
		public void onStartAsync(AsyncEvent event) { }
	}

	/** One daemon thread, created on the first hold - a node with no delay: rule runs none. */
	private static final class ExecutorTimer implements Timer {

		private ScheduledThreadPoolExecutor executor;

		@Override
		public synchronized Runnable schedule(Runnable task, long delayMillis)
		{
			if (null == executor)
			{
				executor = new ScheduledThreadPoolExecutor(1, r -> {
					Thread thread = new Thread(r, "fc-guard-hold");
					thread.setDaemon(true);
					return thread;
				});
				executor.setRemoveOnCancelPolicy(true);
			}
			ScheduledFuture<?> future = executor.schedule(task, delayMillis, TimeUnit.MILLISECONDS);
			return () -> future.cancel(false);
		}

		@Override
		public synchronized void shutdown()
		{
			if (null != executor)
				executor.shutdownNow();
			executor = null;
		}
	}
}
