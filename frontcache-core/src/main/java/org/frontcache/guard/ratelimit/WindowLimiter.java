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
package org.frontcache.guard.ratelimit;

import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;

/**
 * Fixed-window request counter: how many requests one key sent inside the current measurement slot.
 *
 * The window is a slot on a fixed grid - slot {@code w} covers
 * {@code [w * windowMillis, (w+1) * windowMillis)} - so a key's count resets when the slot rolls
 * over. There is no per-key timer, no sweeper and no expiry list: a slot id that no longer matches
 * IS the reset, which is what keeps per-key state down to two numbers.
 *
 * <h3>Storage</h3>
 *
 * The key space is attacker-chosen and unbounded, so a map keyed by client address is a
 * memory-exhaustion primitive that then needs a cap, an eviction policy and a sweeper thread. This
 * is instead one fixed {@link AtomicLongArray}, allocated once, with each key's state packed into a
 * single long:
 *
 * <pre>
 *   value = (tag &lt;&lt; 44) | (windowId &lt;&lt; 20) | count
 *           20 bits          24 bits            20 bits
 * </pre>
 *
 * so an update is a single CAS and tag, window and count can never be torn apart. {@code windowId}
 * is compared for equality only, never ordered, so its wrap after 2^24 windows (5.3 years at a 10s
 * window) is harmless. {@code count} saturates rather than overflowing into {@code windowId} - a
 * key at a million requests in one window is long since limited.
 *
 * <h3>Collisions</h3>
 *
 * Two keys landing in the same array slot with different tags: the arriving one takes the slot over
 * and starts a fresh count. This is the failure direction that matters - a takeover never lets a
 * visitor inherit a foreign, exhausted count, so no attacker can get a chosen victim limited by
 * brute-forcing keys that collide with them. The cost of undersizing is therefore under-counting,
 * visible as a rising takeover rate, and never a false rejection.
 *
 * Never throws, and fails open: CAS contention beyond a couple of retries returns "allowed".
 */
public class WindowLimiter {

	static final int COUNT_BITS = 20;
	static final int WINDOW_BITS = 24;
	static final int TAG_BITS = 20;

	private static final int WINDOW_SHIFT = COUNT_BITS;
	private static final int TAG_SHIFT = COUNT_BITS + WINDOW_BITS;

	static final long COUNT_MASK = (1L << COUNT_BITS) - 1;
	private static final long WINDOW_MASK = (1L << WINDOW_BITS) - 1;
	private static final long TAG_MASK = (1L << TAG_BITS) - 1;

	/** highest limit the packed count can still distinguish from saturation */
	public static final int MAX_LIMIT = (int) COUNT_MASK - 1;

	private static final int MAX_CAS_RETRIES = 2;

	/**
	 * Monotonic time base. Deliberately not currentTimeMillis(): an NTP step backwards on a
	 * wall-clock window id would reset - or refuse - every client at once, silently and fleet-wide.
	 */
	private static final long NANO_BASE = System.nanoTime();

	private final String bucket;
	private final String key; // what the bucket counts by, as its rule writes it (RateKey) - part of its identity
	private final String counts; // what it counts: arrivals, or a count-if outcome (RateLimitSpec.countsId) - likewise
	private final int limit;
	private final long windowMillis;
	private final AtomicLongArray slots;
	private final int indexMask;
	private final LongAdder takeovers = new LongAdder();

	// clients that went over the limit - each once per window: the guard summary's over-limit count
	private final LongAdder overLimit = new LongAdder();

	/**
	 * Set in {@link #checkAndCountFlagged}'s answer on the request that took a key over the limit - the first
	 * refused one of its window. Far above any window's millis, so masking it off leaves the Retry-After.
	 */
	public static final long FIRST_OVER_LIMIT = 1L << 62;

	/**
	 * @param slotCount number of array slots; rounded up to a power of two by the caller
	 */
	public WindowLimiter(String bucket, int limit, long windowMillis, int slotCount) {
		this(bucket, RateKey.IP, limit, windowMillis, slotCount);
	}

	/**
	 * @param key what the bucket counts by ({@link RateKey#toString()}) - a registry rebuilds a bucket whose key changed
	 */
	public WindowLimiter(String bucket, String key, int limit, long windowMillis, int slotCount) {
		this(bucket, key, RateLimitSpec.COUNTS_REQUESTS, limit, windowMillis, slotCount);
	}

	/**
	 * @param counts what the bucket counts ({@link RateLimitSpec#countsId()}) - a registry rebuilds a bucket whose
	 *               counting changed (2.16.0)
	 */
	public WindowLimiter(String bucket, String key, String counts, int limit, long windowMillis, int slotCount) {
		this.bucket = bucket;
		this.key = key;
		this.counts = counts;
		this.limit = limit;
		this.windowMillis = windowMillis;
		this.slots = new AtomicLongArray(slotCount);
		this.indexMask = slotCount - 1;
	}

	public static long nowMillis() {
		return (System.nanoTime() - NANO_BASE) / 1000000L;
	}

	/**
	 * Counts one request for {@code keyHash} and says whether it is over the limit.
	 *
	 * @param keyHash  64-bit mix of bucket name and key (see {@link #hash})
	 * @param nowMillis monotonic millis, from {@link #nowMillis()}
	 * @return 0 when the request is within the limit, otherwise the millis remaining until the
	 *         current window rolls over (i.e. the Retry-After the client should be told)
	 */
	public long checkAndCount(long keyHash, long nowMillis)
	{
		return checkAndCountFlagged(keyHash, nowMillis) & ~FIRST_OVER_LIMIT;
	}

	/**
	 * {@link #checkAndCount}, with {@link #FIRST_OVER_LIMIT} set on the one request per key and window that crossed
	 * the limit - what makes "a client went over" an event that happens once, not once per refused request.
	 */
	public long checkAndCountFlagged(long keyHash, long nowMillis)
	{
		return checkAndAddFlagged(keyHash, nowMillis, 1);
	}

	/**
	 * {@link #checkAndCountFlagged} with an amount - a {@code cost=score:<name>} rule adds the request's score (2.16.0,
	 * ideas O3). The comparison is the arrival one: over when the new count is ABOVE the limit, and
	 * {@link #FIRST_OVER_LIMIT} on the add that took it from at or below the limit to above it - so with an amount of 1
	 * this is exactly the count of arrivals it always was.
	 *
	 * @param amount at least 1 - a request that adds nothing is {@link #over}'s, which writes nothing
	 */
	public long checkAndAddFlagged(long keyHash, long nowMillis, long amount)
	{
		if (1 > amount)
			throw new IllegalArgumentException("an amount is at least 1, got " + amount + " - read with over()");

		long window = (nowMillis / windowMillis) & WINDOW_MASK;
		int index = (int) (keyHash & indexMask);
		long tag = tagOf(keyHash);

		for (int attempt = 0; attempt <= MAX_CAS_RETRIES; attempt++)
		{
			long current = slots.get(index);

			long count;
			boolean takeover = false;

			if (0 == current || ((current >>> TAG_SHIFT) & TAG_MASK) != tag)
			{
				count = 0;                     // empty slot, or another key's - start fresh
				takeover = (0 != current);
			}
			else if (((current >>> WINDOW_SHIFT) & WINDOW_MASK) != window)
			{
				count = 0;                     // same key, new window - the reset
			}
			else
			{
				count = current & COUNT_MASK;
			}

			long next = Math.min(COUNT_MASK, count + amount); // saturate rather than overflow into windowId

			long updated = (tag << TAG_SHIFT) | (window << WINDOW_SHIFT) | next;

			if (slots.compareAndSet(index, current, updated))
			{
				if (takeover)
					takeovers.increment();

				if (next <= limit)
					return 0L;
				if (count <= limit) // the crossing - never from a saturated count, which is above the limit already
				{
					overLimit.increment();
					return millisToWindowEnd(nowMillis) | FIRST_OVER_LIMIT;
				}
				return millisToWindowEnd(nowMillis);
			}
		}

		// Contention beyond the retries: under-count rather than refuse. A rate limiter that fails
		// closed converts its own bug into the outage it exists to prevent.
		return 0L;
	}

	/**
	 * Reads {@code keyHash}'s count with the arrival comparison - a {@code cost=score:<name>} rule's check of a request
	 * that scored nothing (2.16.0): it is refused while its client is over, as any request of a client over a
	 * {@code rate:} limit is, and it writes nothing, so it never takes another client's slot. Not {@link #peek}, whose
	 * "at or above" is a deferred rule's.
	 *
	 * @return 0 while the key's count in this window is at or below the limit; above it, the millis remaining until the
	 *         window rolls over (the Retry-After)
	 */
	public long over(long keyHash, long nowMillis)
	{
		long window = (nowMillis / windowMillis) & WINDOW_MASK;
		long current = slots.get((int) (keyHash & indexMask));
		if (0 == current)
			return 0L;

		if (((current >>> TAG_SHIFT) & TAG_MASK) != tagOf(keyHash) || ((current >>> WINDOW_SHIFT) & WINDOW_MASK) != window)
			return 0L;

		return ((current & COUNT_MASK) > limit) ? millisToWindowEnd(nowMillis) : 0L;
	}

	/**
	 * Reads {@code keyHash}'s count without counting - a deferred ({@code count-if=}) rule's check on arrival (2.16.0).
	 * Never writes, so never takes a slot over: another key's slot, or this key's from an older window, reads as 0.
	 *
	 * @return 0 while the key's count in this window is below the limit; at or above it, the millis remaining until the
	 *         window rolls over (the Retry-After)
	 */
	public long peek(long keyHash, long nowMillis)
	{
		long window = (nowMillis / windowMillis) & WINDOW_MASK;
		long current = slots.get((int) (keyHash & indexMask));
		if (0 == current)
			return 0L;

		if (((current >>> TAG_SHIFT) & TAG_MASK) != tagOf(keyHash) || ((current >>> WINDOW_SHIFT) & WINDOW_MASK) != window)
			return 0L;

		return ((current & COUNT_MASK) >= limit) ? millisToWindowEnd(nowMillis) : 0L;
	}

	/**
	 * Reads {@code keyHash}'s count in the current window without counting - the {@code guard-lookup} management action's
	 * answer to "how far is this address into the bucket" (2.17.0). Tag- and window-checked like {@link #peek}
	 * and, like it, <b>never writes</b>: a lookup that took a slot would reset another client's count by looking at it.
	 *
	 * @return the count this window (saturated at {@link #MAX_LIMIT} + 1); 0 for an empty slot, another key's slot or an
	 *         older window
	 */
	public long count(long keyHash, long nowMillis)
	{
		long window = (nowMillis / windowMillis) & WINDOW_MASK;
		long current = slots.get((int) (keyHash & indexMask));
		if (0 == current)
			return 0L;

		if (((current >>> TAG_SHIFT) & TAG_MASK) != tagOf(keyHash) || ((current >>> WINDOW_SHIFT) & WINDOW_MASK) != window)
			return 0L;

		return current & COUNT_MASK;
	}

	/** @return the millis until the current window rolls over - a count read by {@link #count} lasts that long */
	public long millisLeft(long nowMillis) {
		return millisToWindowEnd(nowMillis);
	}

	/**
	 * Adds {@code amount} to {@code keyHash}'s count - a deferred rule's count of a served request's answer (2.16.0). The
	 * same slot, takeover and saturation rules as {@link #checkAndCountFlagged}; under contention past the retries the
	 * amount is dropped (under-counting, never refusing).
	 *
	 * @return true on the add that took the count from below the limit to at or above it - once per key and window: the
	 *         crossing, counted in {@link #getOverLimitCount()} and announced as an event by the caller
	 */
	public boolean add(long keyHash, long nowMillis, long amount)
	{
		if (0 >= amount)
			return false;

		long window = (nowMillis / windowMillis) & WINDOW_MASK;
		int index = (int) (keyHash & indexMask);
		long tag = tagOf(keyHash);

		for (int attempt = 0; attempt <= MAX_CAS_RETRIES; attempt++)
		{
			long current = slots.get(index);

			long count;
			boolean takeover = false;

			if (0 == current || ((current >>> TAG_SHIFT) & TAG_MASK) != tag)
			{
				count = 0;
				takeover = (0 != current);
			}
			else if (((current >>> WINDOW_SHIFT) & WINDOW_MASK) != window)
				count = 0;
			else
				count = current & COUNT_MASK;

			long next = Math.min(COUNT_MASK, count + amount);
			long updated = (tag << TAG_SHIFT) | (window << WINDOW_SHIFT) | next;

			if (slots.compareAndSet(index, current, updated))
			{
				if (takeover)
					takeovers.increment();

				if (count < limit && next >= limit)
				{
					overLimit.increment();
					return true;
				}
				return false;
			}
		}

		return false;
	}

	private static long tagOf(long keyHash)
	{
		long tag = (keyHash >>> TAG_SHIFT) & TAG_MASK;
		return (0 == tag) ? 1 : tag; // 0 is reserved so that an empty slot is a zero long
	}

	private long millisToWindowEnd(long nowMillis) {
		return windowMillis - (nowMillis % windowMillis);
	}

	/**
	 * 64-bit mix of bucket name and key. FNV-1a for the bytes, then a murmur3 finalizer so that the
	 * array index (low bits) and the collision tag (high bits) are independent of each other - a tag
	 * taken from bits that also drive the index would add no discrimination at all.
	 */
	public static long hash(String bucket, String key)
	{
		long h = 0xcbf29ce484222325L;

		h = mixBytes(h, bucket);
		h ^= 0xFF;
		h *= 0x100000001b3L;
		h = mixBytes(h, key);

		h ^= (h >>> 33);
		h *= 0xff51afd7ed558ccdL;
		h ^= (h >>> 33);
		h *= 0xc4ceb9fe1a85ec53L;
		h ^= (h >>> 33);

		return h;
	}

	private static long mixBytes(long h, String value)
	{
		for (int i = 0; i < value.length(); i++)
		{
			h ^= value.charAt(i);
			h *= 0x100000001b3L;
		}
		return h;
	}

	public String getBucket() {
		return bucket;
	}

	public int getLimit() {
		return limit;
	}

	/** @return what the bucket counts by - its key's identity, {@link RateKey#id()}: {@code ip}, {@code prefix:22,56}, {@code header:x-api-key} */
	public String getKey() {
		return key;
	}

	public long getWindowMillis() {
		return windowMillis;
	}

	/** @return what the bucket counts - {@link RateLimitSpec#countsId()}: {@code requests}, {@code miss}, {@code status:404} */
	public String getCounts() {
		return counts;
	}

	public int getSlotCount() {
		return slots.length();
	}

	/**
	 * @return how often an arriving key has taken a slot from a different key. Climbing steadily
	 *         means the slot array is undersized for the traffic.
	 */
	public long getTakeovers() {
		return takeovers.sum();
	}

	/** Clients that went over the limit since this limiter was created, each counted once per window. */
	public long getOverLimitCount() {
		return overLimit.sum();
	}

	@Override
	public String toString() {
		return "WindowLimiter[" + bucket + " " + limit + "/" + windowMillis + "ms, " + slots.length() + " slots]";
	}

}
