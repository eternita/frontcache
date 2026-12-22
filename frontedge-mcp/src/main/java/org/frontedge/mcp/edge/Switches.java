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
package org.frontedge.mcp.edge;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.frontcache.management.ManagementScope;

/**
 * What an operator may allow this server beyond reading: the scopes of a management key that change a node, under their
 * own names, and stored bodies. None implies another.
 */
public final class Switches {

	/** Shows what an origin's pages hold: a cached entry's body, a key's query values. */
	public static final String CONTENT = "content";

	/** Every switch that lets a node be changed. */
	static final List<String> CHANGES = List.of(ManagementScope.INVALIDATE.id(), ManagementScope.CONFIG.id(),
			ManagementScope.CACHE.id(), ManagementScope.PLUGINS.id());

	/**
	 * What {@code --allow-write} stands for. Never {@code cache}: emptying a node, and writing files to its disk, are named
	 * or not offered.
	 */
	public static final List<String> WRITE = List.of(ManagementScope.INVALIDATE.id(), ManagementScope.CONFIG.id(),
			ManagementScope.PLUGINS.id());

	private Switches() {
	}

	/** @throws IllegalArgumentException for one there is not: accepted in silence, its operator believes it is on */
	public static Set<String> of(Iterable<String> names) {
		Set<String> allowed = new LinkedHashSet<>();
		for (String name : names) {
			if (!CHANGES.contains(name) && !CONTENT.equals(name))
				throw new IllegalArgumentException("what may be allowed is " + String.join(", ", CHANGES) + ", " + CONTENT);
			allowed.add(name);
		}
		return allowed;
	}
}
