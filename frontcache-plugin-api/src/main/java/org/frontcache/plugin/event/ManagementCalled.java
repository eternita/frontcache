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
 * A state-changing management call was made (2.17.0): a write, a reload, a cache change, or a plugin action that
 * passed the write gate. Reads are no event - a console polls them every few seconds.
 *
 * @param action  the management action
 * @param key     the key's name: {@code master} ({@code front-cache.api-key}), a {@code conf/management-keys.conf}
 *                name, or {@code none} on a node with no key - never the key itself
 * @param scope   the scope the call needed
 * @param peer    the caller's address, as the node resolves it
 * @param outcome what came of it - the response's status ({@code OK}, {@code ERROR})
 */
public record ManagementCalled(long time, String node, String site, String action, String key, String scope,
		String peer, String outcome) implements FcEvent {

	public static final String TYPE = "management.called";

	@Override
	public String type() {
		return TYPE;
	}
}
