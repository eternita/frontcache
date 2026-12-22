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

/** How a call to one edge ended. Told apart by code, so that silence or a refusal is never read as an empty answer. */
public enum Outcome {

	OK("ok"),
	/** No connection, a timeout, or an answer that is not a node's: a load balancer may answer for it. */
	UNREACHABLE("unreachable"),
	/** The node refused the key: wrong, expired or missing. */
	DENIED("denied"),
	/** The key is valid and lacks the scope the call needs. */
	SCOPE_DENIED("scope-denied"),
	/** A ping came back for another action: the node does not have it. */
	UNSUPPORTED("unsupported"),
	/** The node understood the call and said no, in its own words. */
	REFUSED("refused"),
	/** This server did not send the call. */
	NOT_ALLOWED("not-allowed");

	private final String wireName;

	Outcome(String wireName) {
		this.wireName = wireName;
	}

	/** The name in a tool's result. */
	public String wireName() {
		return wireName;
	}
}
