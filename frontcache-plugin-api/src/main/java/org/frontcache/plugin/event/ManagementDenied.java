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
 * A management call was refused (2.17.0) - on {@code /frontcache-io}, {@code /fc-metrics} or the dashboard stream.
 *
 * @param action the action asked for ({@code fc-metrics} / {@code dashboard-stream} for those endpoints), cut to
 *               plain characters
 * @param key    the key's name when the caller proved it holds one ({@code scope}) or a known key was past its end
 *               ({@code expired}); {@code none} otherwise - never the credential
 * @param scope  the scope the call needed ({@code master} for an action only {@code front-cache.api-key} reaches)
 * @param peer   the caller's address, as the node resolves it
 * @param reason {@value #CREDENTIAL}, {@value #EXPIRED} or {@value #SCOPE}
 */
public record ManagementDenied(long time, String node, String site, String action, String key, String scope,
		String peer, String reason) implements FcEvent {

	public static final String TYPE = "management.denied";

	/** No credential, or one that is no key of the node's. */
	public static final String CREDENTIAL = "credential";

	/** A known key, or its previous secret, past its end. */
	public static final String EXPIRED = "expired";

	/** A valid key without the scope the call needs. */
	public static final String SCOPE = "scope";

	@Override
	public String type() {
		return TYPE;
	}
}
