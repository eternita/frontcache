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

/**
 * What the operator configured.
 *
 * @param allow          the {@link Switches} that are on
 * @param requireReadKey never call an edge whose key could change it
 */
public record Settings(List<Edge> edges, Set<String> allow, boolean requireReadKey) {

	public Settings {
		edges = List.copyOf(edges);
		allow = Set.copyOf(allow);
	}

	boolean allowsContent() {
		return allow.contains(Switches.CONTENT);
	}
}
