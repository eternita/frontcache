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

/** What an operator may allow this server beyond reading: the scopes of a management key that change a node, and stored bodies. */
public final class Switches {

	/** Shows what an origin's pages hold: a cached entry's body, a key's query values. */
	public static final String CONTENT = "content";

	private static final List<String> KNOWN = List.of("invalidate", "config", "cache", "plugins", CONTENT);

	private Switches() {
	}

	/**
	 * @throws IllegalArgumentException for a switch nothing is behind: one accepted in silence is one its operator
	 *                                  believes is on
	 */
	public static Set<String> of(Iterable<String> names) {
		Set<String> allowed = new LinkedHashSet<>();
		for (String name : names) {
			if (!KNOWN.contains(name))
				throw new IllegalArgumentException("what may be allowed is " + String.join(", ", KNOWN));
			if (!CONTENT.equals(name))
				throw new IllegalArgumentException("this release changes nothing on a node, no tool is behind '" + name
						+ "' - only " + CONTENT + " can be allowed");
			allowed.add(name);
		}
		return allowed;
	}
}
