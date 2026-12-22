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
package org.frontedge.mcp.server;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.Map;

import org.frontcache.license.BuildInfo;
import org.frontedge.mcp.catalog.ToolCatalog;
import org.frontedge.mcp.catalog.ToolDefinition;
import org.frontedge.mcp.edge.Edge;
import org.frontedge.mcp.edge.EdgeProbe;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;

/** The SDK's classic server (protocol revisions up to 2025-11-25) over a pair of streams. */
final class StdioServer {

	private static final ObjectMapper JSON = new ObjectMapper();

	private StdioServer() {
	}

	/** Returns at once; the transport's own threads serve until {@code in} ends. */
	static void start(List<Edge> edges, InputStream in, OutputStream out) {
		McpJsonMapper mapper = new JacksonMcpJsonMapper(JSON);
		McpServer.sync(new StdioServerTransportProvider(mapper, in, out))
				.serverInfo("frontedge-mcp", BuildInfo.current().getVersion())
				.instructions("Frontcache edges, over their management API. Call list-edges first.")
				.capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
				.tools(listEdges(edges))
				.build();
	}

	private static SyncToolSpecification listEdges(List<Edge> edges) {
		return SyncToolSpecification.builder()
				.tool(tool(ToolCatalog.LIST_EDGES))
				.callHandler((exchange, request) -> result(EdgeProbe.listEdges(edges)))
				.build();
	}

	private static McpSchema.Tool tool(ToolDefinition definition) {
		return McpSchema.Tool.builder(definition.name(), definition.inputSchema())
				.title(definition.title())
				.description(definition.description())
				.outputSchema(definition.outputSchema())
				.annotations(McpSchema.ToolAnnotations.builder()
						.readOnlyHint(definition.readOnly())
						.openWorldHint(false)
						.build())
				.build();
	}

	/** The structured result and, for a client that reads only text, the same JSON as text. */
	private static McpSchema.CallToolResult result(Map<String, Object> structured) {
		try {
			return McpSchema.CallToolResult.builder()
					.structuredContent(structured)
					.addTextContent(JSON.writeValueAsString(structured))
					.build();
		} catch (JsonProcessingException e) {
			throw new IllegalStateException("could not write the result", e);
		}
	}
}
