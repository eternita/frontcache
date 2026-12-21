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

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * Who a management call authenticated as: a key's name and scopes - never its secret or hash.
 *
 * @param name        {@value #MASTER} for {@code front-cache.api-key}, else the keys file's name
 * @param scopes      what the key holds ({@code master}: {@link ManagementScope#ALL})
 * @param master      whether it is {@code front-cache.api-key} (or its {@code .previous})
 * @param viaPrevious whether the caller sent the key's previous secret
 */
public record KeyGrant(String name, Set<ManagementScope> scopes, boolean master, boolean viaPrevious) {

	/** The name {@code front-cache.api-key} has in every report, reserved in the keys file. */
	public static final String MASTER = "master";

	public KeyGrant {
		scopes = (null == scopes || scopes.isEmpty()) ? Set.of()
				: Collections.unmodifiableSet(EnumSet.copyOf(scopes));
	}

	static KeyGrant master(boolean viaPrevious) {
		return new KeyGrant(MASTER, EnumSet.of(ManagementScope.ALL), true, viaPrevious);
	}

	/** Whether the key holds this scope; {@code all} holds every one. */
	public boolean has(ManagementScope scope) {
		return master || scopes.contains(ManagementScope.ALL) || scopes.contains(scope);
	}
}
