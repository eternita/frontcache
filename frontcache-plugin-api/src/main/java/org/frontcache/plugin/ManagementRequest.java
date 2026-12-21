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
package org.frontcache.plugin;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * A management call as a plugin sees it. It has already passed the API-key gate; a plugin never sees an
 * unauthenticated call and never re-implements the gate.
 */
public interface ManagementRequest {

	String action();

	/** A query-string or form parameter; null when absent. */
	String parameter(String name);

	/**
	 * The request body, unread. {@code getParameter} on a non-form POST reads the query string only, which is what
	 * leaves the body here to be streamed.
	 */
	InputStream body() throws IOException;

	/** Whether the management call arrived over TLS, as the container reports it. */
	boolean isSecure();

	/** The local port the management call arrived on. */
	int localPort();

	/**
	 * The write gate: stricter than the read gate - it refuses on a node with no API key configured. A plugin's
	 * state-changing action must check it. On a node with named management keys (2.17.0) it is "keyed, and this
	 * call's key holds the {@code plugins} scope" - a {@code read} key reaches a plugin's action and is refused here.
	 *
	 * <p><b>Ask it on the write path only.</b> As of 2.17.0 a call that asks and passes is a state-changing call to the
	 * node: one line on its {@code org.frontcache.management} log and a {@code management.called} event. A read that
	 * merely tells its caller what it could do asks {@link #hasScope hasScope("plugins")} instead, which answers the
	 * same and records nothing.
	 */
	boolean isAuthorizedToWrite();

	/**
	 * The name of the key this call authenticated with (2.17.0) - {@code master} for {@code front-cache.api-key}, a
	 * {@code conf/management-keys.conf} name, or null on a node with no key. Never the key itself: a plugin may name
	 * it in its own record ("lifted by key {@code console}").
	 */
	default String keyName() {
		return null;
	}

	/**
	 * Whether this call's key holds a management scope (2.17.0): {@code metrics}, {@code read}, {@code invalidate},
	 * {@code cache}, {@code config} or {@code plugins}; a key with {@code all} holds every one. False on a node with no
	 * key - nobody holds a key there - and for a scope this node does not know.
	 */
	default boolean hasScope(String scope) {
		return false;
	}

	/**
	 * Answers with a raw body instead of JSON; the action must then return null.
	 *
	 * @param fileName  sent as an attachment's name when not null - the caller must have validated it
	 */
	OutputStream openRawOutput(String contentType, String fileName) throws IOException;
}
