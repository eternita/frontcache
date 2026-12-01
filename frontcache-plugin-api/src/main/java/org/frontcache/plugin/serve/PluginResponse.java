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
package org.frontcache.plugin.serve;

import java.io.OutputStream;
import java.io.PrintWriter;
import java.time.Duration;
import java.util.Set;

/**
 * What a {@link PluginEndpoint} answers. Buffered: the node writes it once {@code handle} returns, adding
 * {@code Cache-Control: no-store} (unless {@link #cacheFor} applies) and {@code X-Content-Type-Options: nosniff}.
 *
 * <p>Deliberately narrower than a servlet response: a header outside {@link #HEADERS}, a cookie the manifest does not
 * name, or a redirect to a host the node does not publish is refused with an {@link IllegalArgumentException}.
 */
public interface PluginResponse {

	/**
	 * The headers a plugin may set (case-insensitive). Not {@code Set-Cookie} ({@link #cookie}), {@code Location}
	 * ({@link #redirect}) or {@code Cache-Control} (the node's: {@code no-store}, or what {@link #cacheFor} asked for).
	 */
	Set<String> HEADERS = Set.of("content-type", "content-language", "retry-after", "vary", "etag", "last-modified",
			"content-security-policy", "referrer-policy", "x-frame-options", "permissions-policy",
			"cross-origin-opener-policy", "cross-origin-resource-policy", "link");

	/** The status, 200 until set. */
	void status(int status);

	/**
	 * Sets a header, replacing an earlier value.
	 *
	 * @throws IllegalArgumentException for a name outside {@link #HEADERS}, or a value with a line break
	 */
	void header(String name, String value);

	/** Shorthand for the {@code Content-Type} header. */
	default void contentType(String contentType) {
		header("Content-Type", contentType);
	}

	/**
	 * A redirect, checked the way a guard rule's redirect target is: a path on this site ({@code /...}, never
	 * {@code //...}), or an absolute {@code http(s)} URL to {@code front-cache.default-domain} or a host in
	 * {@code front-cache.guard-rules.allowed-redirect-hosts}. Anything else - a return address a visitor could have
	 * chosen - is replaced by {@code /}, so a plugin cannot be made an open redirect.
	 *
	 * @param status 301, 302, 303, 307 or 308
	 * @return the target the response will carry
	 */
	String redirect(int status, String target);

	/**
	 * Sets a cookie the manifest names in {@code cookies}: {@code Path=/}, {@code HttpOnly}, {@code SameSite=Lax},
	 * and {@code Secure} when the visitor's scheme is {@code https}.
	 *
	 * @param maxAge how long the browser keeps it; zero deletes it
	 * @throws IllegalArgumentException for a name the manifest does not name, or a value that is not a cookie token
	 */
	void cookie(String name, String value, Duration maxAge);

	/** The longest {@link #cacheFor} may ask for. */
	Duration MAX_CACHE_AGE = Duration.ofDays(365);

	/**
	 * Lets browsers (and a CDN in front of the node) keep this answer for {@code maxAge} - {@code Cache-Control:
	 * public, max-age=<seconds>[, immutable]} - instead of {@code no-store}. For a plugin's static files: a script
	 * every page of a site loads must not cost every page a round trip.
	 *
	 * <p>Honoured only when all of these hold, else the answer is {@code no-store} as always: the request is a
	 * {@code GET} or {@code HEAD}; its path is under the plugin's {@code /static/} ({@code /fc-x/<id>/static/...});
	 * the answer is a {@code 200} or a redirect; and it sets no cookie. The node still never stores it in its own
	 * cache. Ask for {@code immutable} only for a name that changes with the content (a hash in the file name).
	 *
	 * @param maxAge    more than zero, at most {@link #MAX_CACHE_AGE}
	 * @param immutable adds {@code immutable}: a browser does not revalidate it while fresh
	 * @throws IllegalArgumentException for a max age out of range
	 * @since 2.14.0; the default does nothing, so a node that predates it answers {@code no-store}
	 */
	default void cacheFor(Duration maxAge, boolean immutable) {
	}

	/** The body, as bytes. Bounded: a body over 2 MiB fails the request ({@code 503}). */
	OutputStream outputStream();

	/** The body, as UTF-8 text - the same buffer as {@link #outputStream()}. */
	PrintWriter writer();
}
