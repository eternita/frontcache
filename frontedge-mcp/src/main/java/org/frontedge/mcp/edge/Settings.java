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

import java.util.List;
import java.util.Set;

import org.frontcache.management.ScopeTable;

/**
 * What the operator configured.
 *
 * @param allow          the {@link Switches} that are on
 * @param requireReadKey never call an edge whose key could change it. With a switch that changes nodes there would be no
 *                       edge left to change, so the two together are refused
 */
public record Settings(List<Edge> edges, Set<String> allow, boolean requireReadKey) {

	public Settings {
		edges = List.copyOf(edges);
		allow = Set.copyOf(allow);
		if (requireReadKey && !changes(allow).isEmpty())
			throw new IllegalArgumentException("require-read-key calls only edges whose key cannot change them, and "
					+ String.join(", ", changes(allow)) + " is allowed: one or the other");
	}

	/** The switches that are on and let a node be changed; none for a server that only reads. */
	public List<String> changes() {
		return changes(allow);
	}

	private static List<String> changes(Set<String> allow) {
		return Switches.CHANGES.stream().filter(allow::contains).toList();
	}

	/** Whether a switch is on that offers a call needing this. */
	boolean allows(ScopeTable.Requirement needed) {
		return needed.anyOf().stream().anyMatch(scope -> allow.contains(scope.id()));
	}

	boolean allowsContent() {
		return allow.contains(Switches.CONTENT);
	}
}
