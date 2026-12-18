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
 * One {@code pace:} bucket's schedule (2.15.0): GCRA, the generic cell rate algorithm - the shaping half of what
 * nginx's {@code limit_req ... burst= delay=} does.
 *
 * Each client key has one number, the time its next request is due on the rate ({@code due}, the "theoretical arrival
 * time"). A request arriving at {@code t} waits {@code max(due, t) - tolerance - t}, where {@code tolerance} is
 * {@code burst} intervals: at most 0, it is served now; at most {@code max-wait}, it is held that long; past it, it is
 * refused (the rule's {@code else}) and <b>does not move {@code due}</b>, so a client that backs off has its turns back
 * at once. A request served or held moves {@code due} to {@code max(due, t) + interval}. A sequential client is served at
 * exactly the rate; a concurrent one that outruns it reaches {@code max-wait} and is refused - the penalty follows the
 * client's own excess.
 *
 * <h3>Storage</h3>
 *
 * As {@link WindowLimiter}'s: one fixed {@link AtomicLongArray}, allocated once, indexed by a hash of bucket and key,
 * each slot one long - {@code (tag << 48) | due} - so an update is a single CAS. {@code due} is microseconds of a
 * monotonic clock (never the wall clock: an NTP step would move every schedule at once); 48 bits are 8.9 years of a
 * node's uptime. No map keyed by an attacker-chosen address, no sweeper: a {@code due} in the past is an idle client.
 *
 * <h3>Collisions</h3>
 *
 * Two keys in one slot with different tags: the arriving one takes the slot over and starts from its own arrival - never
 * the other key's schedule. A shared schedule would let an attacker who finds an address colliding with a victim's
 * (cheap with an IPv6 prefix) push the victim's turns back and get them refused. A takeover can only let a client wait
 * less, never more; a takeover of a schedule still in the future is counted ({@link #getTakeovers}), the sign that
 * {@code front-cache.guard-rules.pace.slots} is too small.
 *
 * Never throws, and fails open: contention beyond a couple of retries is served now.
 */
public final class PaceSchedule {

	private static final int DUE_BITS = 48;
	private static final long DUE_MASK = (1L << DUE_BITS) - 1;
	private static final long TAG_MASK = (1L << (64 - DUE_BITS)) - 1;

	private static final int MAX_CAS_RETRIES = 2;

	private static final long NANO_BASE = System.nanoTime();

	private final String bucket;
	private final String key; // what the bucket schedules by (RateKey) - part of its identity
	private final long intervalMicros;
	private final AtomicLongArray slots;
	private final int indexMask;
	private final LongAdder takeovers = new LongAdder();

	/**
	 * @param slotCount a power of two (the caller rounds it)
	 */
	public PaceSchedule(String bucket, long intervalMicros, int slotCount) {
		this(bucket, RateKey.IP, intervalMicros, slotCount);
	}

	/**
	 * @param key       what the bucket schedules by ({@link RateKey#toString()}) - the registry rebuilds it when it changes
	 * @param slotCount a power of two (the caller rounds it)
	 */
	public PaceSchedule(String bucket, String key, long intervalMicros, int slotCount) {
		this.bucket = bucket;
		this.key = key;
		this.intervalMicros = intervalMicros;
		this.slots = new AtomicLongArray(slotCount);
		this.indexMask = slotCount - 1;
	}

	/** @return microseconds of a monotonic clock - the time base of every {@code due} */
	public static long nowMicros() {
		return (System.nanoTime() - NANO_BASE) / 1000L;
	}

	/**
	 * One request's turn.
	 *
	 * @param keyHash         {@link WindowLimiter#hash} of bucket and client key
	 * @param nowMicros       {@link #nowMicros()}
	 * @param toleranceMicros how far ahead of the rate a request may be without waiting ({@code burst} intervals)
	 * @param maxWaitMicros   the longest wait a turn is taken for
	 * @return the wait in microseconds: {@code <= 0} served now, {@code <= maxWaitMicros} held that long - both with the
	 *         turn taken - and {@code > maxWaitMicros} refused, with {@code due} unchanged (the value is when its turn
	 *         would be: the Retry-After)
	 */
	public long take(long keyHash, long nowMicros, long toleranceMicros, long maxWaitMicros)
	{
		int index = (int) (keyHash & indexMask);
		long tag = (keyHash >>> DUE_BITS) & TAG_MASK;
		if (0 == tag)
			tag = 1; // 0 is reserved: an empty slot is a zero long

		for (int attempt = 0; attempt <= MAX_CAS_RETRIES; attempt++)
		{
			long current = slots.get(index);

			long due;
			boolean takeover = false;
			if (0 == current)
				due = nowMicros;
			else if (((current >>> DUE_BITS) & TAG_MASK) != tag)
			{
				due = nowMicros; // another key's slot: start from this arrival, never from its schedule
				takeover = (current & DUE_MASK) > nowMicros;
			}
			else
				due = current & DUE_MASK;

			long arrival = Math.max(due, nowMicros);
			long wait = arrival - toleranceMicros - nowMicros;
			if (wait > maxWaitMicros)
				return wait; // refused: its turn stays where it was

			long updated = (tag << DUE_BITS) | ((arrival + intervalMicros) & DUE_MASK);
			if (slots.compareAndSet(index, current, updated))
			{
				if (takeover)
					takeovers.increment();
				return wait;
			}
		}

		// Contention beyond the retries: serve rather than hold or refuse. A pace that fails closed converts its own bug
		// into the outage it exists to prevent.
		return 0L;
	}

	/**
	 * The wait a request of {@code keyHash} arriving now would get - {@link #take}'s arithmetic, <b>without taking the
	 * turn</b>: the {@code guard-lookup} management action's read (2.17.0). Another key's slot is this key's
	 * first arrival (0), as {@link #take} treats it.
	 *
	 * @return microseconds: {@code <= 0} served now, else the wait (refused when it is past the rule's max-wait)
	 */
	public long waitOf(long keyHash, long nowMicros, long toleranceMicros)
	{
		long tag = (keyHash >>> DUE_BITS) & TAG_MASK;
		if (0 == tag)
			tag = 1;
		long current = slots.get((int) (keyHash & indexMask));
		if (0 == current || ((current >>> DUE_BITS) & TAG_MASK) != tag)
			return -toleranceMicros;
		return Math.max(current & DUE_MASK, nowMicros) - toleranceMicros - nowMicros;
	}

	public String getBucket() {
		return bucket;
	}

	public long getIntervalMicros() {
		return intervalMicros;
	}

	/** @return what the bucket schedules by - its key's identity, {@link RateKey#id()} */
	public String getKey() {
		return key;
	}

	public int getSlotCount() {
		return slots.length();
	}

	/** @return how often an arriving key took the slot of another key whose turn was still ahead - undersizing */
	public long getTakeovers() {
		return takeovers.sum();
	}

	@Override
	public String toString() {
		return "PaceSchedule[" + bucket + " every " + intervalMicros + "us, " + slots.length() + " slots]";
	}
}
