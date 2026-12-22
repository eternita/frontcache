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
package org.frontedge.mcp.catalog;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One tool as a client sees it, with no transport and no HTTP: what this package describes can be executed by something
 * other than this module's server.
 *
 * @param action         the management action it mirrors, under the same name; null for a tool of the server's own
 * @param inputSchema    JSON Schema of the arguments
 * @param outputSchema   JSON Schema of the structured result
 * @param switches       the switches any one of which offers it; none for a tool that leaves every node as it was
 * @param destructive    whether it removes or replaces something - a hint for a client, nothing here rests on it
 * @param idempotent     whether repeating a call changes nothing more - likewise
 * @param visitorWritten the fields of a result whose text an anonymous visitor chose, as paths into it
 */
public record ToolDefinition(String name, String action, String title, String description,
		Map<String, Object> inputSchema, Map<String, Object> outputSchema, Set<String> switches, boolean destructive,
		boolean idempotent, List<String> visitorWritten) {

	/** Whether calling it leaves every node as it was. */
	public boolean readOnly() {
		return switches.isEmpty();
	}
}
