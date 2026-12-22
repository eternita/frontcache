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

/**
 * One tool as a client sees it, with no transport and no HTTP: what this package describes can be executed by something
 * other than this module's server.
 *
 * @param action         the management action it mirrors, under the same name; null for a tool of the server's own
 * @param inputSchema    JSON Schema of the arguments
 * @param outputSchema   JSON Schema of the structured result
 * @param readOnly       whether calling it leaves every node as it was
 * @param visitorWritten the fields of a result whose text an anonymous visitor chose, as paths into it
 */
public record ToolDefinition(String name, String action, String title, String description,
		Map<String, Object> inputSchema, Map<String, Object> outputSchema, boolean readOnly,
		List<String> visitorWritten) {
}
