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

/**
 * The parsed form of a {@code pace:} action (2.15.0), computed once at load time - the schedule's parameters, without
 * the schedule ({@link PaceSchedule}, from {@link GuardPaceRegistry}).
 *
 * <pre>
 *   pace:&lt;n&gt;/&lt;window&gt; [burst=&lt;n&gt;] [max-wait=&lt;d&gt;] [bucket=&lt;name&gt;] [key=&lt;ip|prefix[:v4,v6]&gt;] [else &lt;reject|redirect&gt;]
 *
 *   pace:2/1s                    one request every 500 ms per client address; the excess waits its turn, up to 10 s
 *   pace:10/1s burst=30          30 requests may arrive ahead of the rate without waiting
 *   pace:1/3s max-wait=5s        a request whose turn is more than 5 s away gets the else answer (a 429) at once
 *   pace:2/1s key=prefix         one schedule per network - an IPv4 /24, an IPv6 /64 (2.16.0, {@link RateKey})
 * </pre>
 *
 * The {@code else} action is the rule's, not the spec's ({@code GuardAction}). {@code bucket} defaults to the rule name,
 * resolved by the rule parser, as {@code rate:}'s does - so a dry-run twin keeps a schedule of its own.
 */
public final class PaceSpec {

	/** The longest wait a pace may ask for when none is written. */
	public static final long DEFAULT_MAX_WAIT_MILLIS = 10_000L;

	/** Requests that may arrive ahead of the rate: beyond this a pace is a quota, which is {@code rate:}'s job. */
	public static final int MAX_BURST = 100_000;

	private final int count;
	private final long windowMillis;
	private final int burst;
	private final long maxWaitMillis;
	private final String bucket;      // the rule name until the rule names one
	private final boolean bucketNamed; // written as bucket=..., so toString writes it back
	private final RateKey key;

	/**
	 * @throws IllegalArgumentException for a spacing under 1 ms, a burst outside {@code [0, MAX_BURST]}, or a max-wait
	 *                                  that is not positive
	 */
	public PaceSpec(int count, long windowMillis, int burst, long maxWaitMillis, String bucket, boolean bucketNamed) {
		this(count, windowMillis, burst, maxWaitMillis, bucket, bucketNamed, RateKey.ADDRESS);
	}

	/**
	 * @param key what the schedule keys by (2.16.0) - {@link RateKey#ADDRESS} unless the action names one
	 */
	public PaceSpec(int count, long windowMillis, int burst, long maxWaitMillis, String bucket, boolean bucketNamed,
			RateKey key) {
		if (1 > count || windowMillis < count)
			throw new IllegalArgumentException("a pace spaces requests at least 1 ms apart, got " + count + "/" + windowMillis + "ms");
		if (0 > burst || MAX_BURST < burst)
			throw new IllegalArgumentException("burst is 0.." + MAX_BURST + ", got " + burst);
		if (0 >= maxWaitMillis)
			throw new IllegalArgumentException("max-wait is positive, got " + maxWaitMillis);
		this.count = count;
		this.windowMillis = windowMillis;
		this.burst = burst;
		this.maxWaitMillis = maxWaitMillis;
		this.bucket = bucket;
		this.bucketNamed = bucketNamed;
		this.key = (null != key) ? key : RateKey.ADDRESS;
	}

	/** @return a copy with the bucket resolved to the rule's name, unless the rule names one */
	public PaceSpec withDefaultBucket(String ruleName) {
		return bucketNamed ? this : new PaceSpec(count, windowMillis, burst, maxWaitMillis, ruleName, false, key);
	}

	/** @return the {@code n} of {@code n/window} */
	public int getCount() {
		return count;
	}

	public long getWindowMillis() {
		return windowMillis;
	}

	/** @return the spacing between two requests on the rate - {@code window / n} - in microseconds */
	public long getIntervalMicros() {
		return windowMillis * 1000L / count;
	}

	public int getBurst() {
		return burst;
	}

	/** @return how far ahead of the rate a client may be without waiting - {@code burst} intervals, in microseconds */
	public long getToleranceMicros() {
		return burst * getIntervalMicros();
	}

	public long getMaxWaitMillis() {
		return maxWaitMillis;
	}

	public String getBucket() {
		return bucket;
	}

	/** @return what the schedule keys a request by - {@link RateKey#ADDRESS} unless the action names a key */
	public RateKey getKey() {
		return key;
	}

	/** {@code pace:2/1s burst=10 max-wait=5s bucket=crawl key=prefix} - defaults left out; the parser reads it back. */
	@Override
	public String toString() {
		StringBuilder sb = new StringBuilder("pace:").append(count).append('/').append(formatWindow(windowMillis));
		if (0 < burst)
			sb.append(" burst=").append(burst);
		if (DEFAULT_MAX_WAIT_MILLIS != maxWaitMillis)
			sb.append(" max-wait=").append((0 == maxWaitMillis % 1000) ? (maxWaitMillis / 1000) + "s" : maxWaitMillis + "ms");
		if (bucketNamed)
			sb.append(" bucket=").append(bucket);
		if (!key.isAddress())
			sb.append(" key=").append(key);
		return sb.toString();
	}

	/** A window is whole seconds, minutes or hours ({@link RateLimitSpec#parseWindow}): {@code 1s}, {@code 10m}, {@code 1h}. */
	public static String formatWindow(long windowMillis) {
		if (0 == windowMillis % 3_600_000L)
			return (windowMillis / 3_600_000L) + "h";
		if (0 == windowMillis % 60_000L)
			return (windowMillis / 60_000L) + "m";
		return (windowMillis / 1000L) + "s";
	}
}
