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
package org.frontcache.plugin.event;

/**
 * A client went over a rate-limit bucket's limit - <b>once per client per window</b>, on the request that crossed
 * the limit, not once per request refused after it. For a bucket counting answers ({@code count-if=}, 2.16.0) that is
 * the request whose answer took the client to the limit, published after it was served.
 *
 * @param requestId    the request's id, or null
 * @param bucket       the bucket counted in (a rule's own name unless the rule names a shared bucket)
 * @param rule         the rule whose {@code rate:} predicate counted the request
 * @param limit        requests allowed per window - or, when {@code counts} is not {@value #COUNTS_REQUESTS}, counted
 *                     answers
 * @param windowMillis the window
 * @param uri          host + path + query of the request that crossed the limit, truncated
 * @param clientKey    the address of the request that crossed the limit - <b>always an address</b>, whatever the rule
 *                     counts by (a defense plugin bans it); personal data, see {@link FcEvent}
 * @param keyKind      what the bucket counts by (2.16.0): {@value #KEY_IP}, {@value #KEY_PREFIX}, {@value #KEY_IP_UA},
 *                     {@value #KEY_HEADER}, {@value #KEY_COOKIE} or {@value #KEY_JA4}. More kinds may follow - a reader
 *                     that does not know one goes by the address alone. A header's or a cookie's value is never in the
 *                     event: for those kinds only the address says who (the fingerprint {@code ja4} counted is not in it
 *                     either - the rule's {@code ja4} predicate names the stacks)
 * @param keyNetwork   the network counted, as CIDR ({@code 203.0.113.0/24}), when {@code keyKind} is
 *                     {@value #KEY_PREFIX}; null otherwise. Personal data, as the address is
 * @param counts       what the bucket counts (2.16.0): {@value #COUNTS_REQUESTS} - every request arriving, as before;
 *                     {@value #COUNTS_STATUS} - answers of the statuses its rule's {@code count-if=status:} names;
 *                     {@value #COUNTS_MISS} - cache misses; {@value #COUNTS_ORIGIN_TIME} - the milliseconds the origin
 *                     spent on each request ({@code cost=origin-time}), when {@code limit} is milliseconds too;
 *                     {@value #COUNTS_SCORE} - each request's score ({@code cost=score:<name>}), when {@code limit} is a
 *                     score total. More may follow - a reader that does not know one reads it as the rule's own business
 */
public record RateLimitExceeded(long time, String node, String site, String requestId, String bucket, String rule,
		int limit, long windowMillis, String uri, String clientKey, String keyKind, String keyNetwork, String counts)
		implements FcEvent {

	public static final String TYPE = "ratelimit.exceeded";

	/** {@code key=ip} - the bucket counts each address. */
	public static final String KEY_IP = "ip";

	/** {@code key=prefix} - the bucket counts each network; {@code keyNetwork} names it. */
	public static final String KEY_PREFIX = "prefix";

	/** {@code key=ip-ua} - the bucket counts each address and User-Agent. */
	public static final String KEY_IP_UA = "ip-ua";

	/** {@code key=header:<name>} - the bucket counts each value of a header (one without it by its address). */
	public static final String KEY_HEADER = "header";

	/** {@code key=cookie:<name>} - the bucket counts each value of a cookie (one without it by its address). */
	public static final String KEY_COOKIE = "cookie";

	/** {@code key=ja4} - the bucket counts each trusted TLS fingerprint (one without it by its address). */
	public static final String KEY_JA4 = "ja4";

	/** A bucket counting every request it is asked about, on arrival - every rule without {@code count-if=}. */
	public static final String COUNTS_REQUESTS = "requests";

	/** {@code count-if=status:...} - a bucket counting answers of the statuses its rule names. */
	public static final String COUNTS_STATUS = "status";

	/** {@code count-if=miss} - a bucket counting answers the cache should have had and did not. */
	public static final String COUNTS_MISS = "miss";

	/** {@code cost=origin-time} - a bucket adding the origin's milliseconds per request; {@code limit} is milliseconds. */
	public static final String COUNTS_ORIGIN_TIME = "origin-time";

	/** {@code cost=score:<name>} - a bucket adding each request's score; {@code limit} is a score total. */
	public static final String COUNTS_SCORE = "score";

	/**
	 * The event as it was before 2.16.0 - a bucket counting by address. Kept so a plugin's tests (and the testkit's
	 * sample events) that build one still compile.
	 */
	public RateLimitExceeded(long time, String node, String site, String requestId, String bucket, String rule, int limit,
			long windowMillis, String uri, String clientKey) {
		this(time, node, site, requestId, bucket, rule, limit, windowMillis, uri, clientKey, KEY_IP, null);
	}

	/**
	 * The event as 2.16.0 first had it (K1) - a bucket counting requests on arrival. Kept for a plugin's tests that build
	 * one with a key kind.
	 */
	public RateLimitExceeded(long time, String node, String site, String requestId, String bucket, String rule, int limit,
			long windowMillis, String uri, String clientKey, String keyKind, String keyNetwork) {
		this(time, node, site, requestId, bucket, rule, limit, windowMillis, uri, clientKey, keyKind, keyNetwork,
				COUNTS_REQUESTS);
	}

	@Override
	public String type() {
		return TYPE;
	}
}
