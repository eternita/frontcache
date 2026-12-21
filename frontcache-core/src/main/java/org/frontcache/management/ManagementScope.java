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
package org.frontcache.management;

import java.util.Locale;

/**
 * What a management key may do (2.17.0). A key named in {@code conf/management-keys.conf} holds one or more of these;
 * {@code front-cache.api-key} - the {@code master} key - holds {@link #ALL}.
 *
 * <p>Which scope an action needs is {@link ScopeTable}'s, never decided here.
 */
public enum ManagementScope {

	/** {@code /fc-metrics} - the Prometheus scrape. */
	METRICS("metrics"),

	/** Every read: {@code get-*}, {@code guard-lookup}, the cache content, the dashboard stream, {@code /fc-metrics}. */
	READ("read"),

	/** {@code invalidate} with a filter other than {@code *}. */
	INVALIDATE("invalidate"),

	/** What changes the cache's content wholesale or stores into it: {@code invalidate *}, {@code purge}, {@code put-to-cache}... */
	CACHE("cache"),

	/** {@code set-config} and every reload. */
	CONFIG("config"),

	/** A plugin's state-changing action: {@code ManagementRequest.isAuthorizedToWrite()} is true with it. */
	PLUGINS("plugins"),

	/** Everything - the only scope {@code master} has. */
	ALL("all");

	private final String id;

	ManagementScope(String id) {
		this.id = id;
	}

	/** The scope as the keys file and every report spell it. */
	public String id() {
		return id;
	}

	@Override
	public String toString() {
		return id;
	}

	/** @return the scope this id names, or null when it names none */
	public static ManagementScope of(String id) {
		if (null == id)
			return null;
		String wanted = id.trim().toLowerCase(Locale.ROOT);
		for (ManagementScope scope : values())
			if (scope.id.equals(wanted))
				return scope;
		return null;
	}
}
