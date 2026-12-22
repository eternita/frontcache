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
import java.util.Map;

import org.frontedge.mcp.catalog.ToolCatalog;
import org.frontedge.mcp.catalog.ToolDefinition;

/** The tools this server offers, and what each does with its arguments. */
public final class Tools {

	private final List<ToolDefinition> offered;
	private final List<String> changes;
	private final ReadTools reads;
	private final ChangeTools changing;

	public Tools(Fleet fleet, Settings settings) {
		offered = ToolCatalog.offered(settings.allow());
		changes = settings.changes();
		CachedEntries cache = new CachedEntries(settings.allowsContent());
		reads = new ReadTools(fleet, cache);
		changing = new ChangeTools(fleet, cache);
	}

	public List<ToolDefinition> offered() {
		return offered;
	}

	/** The switches that let a node be changed; none when no tool here does. */
	public List<String> changes() {
		return changes;
	}

	/**
	 * @return the tool's structured result
	 * @throws IllegalArgumentException when the arguments ask for nothing this tool can do, saying what it takes
	 */
	public Map<String, Object> call(ToolDefinition tool, Map<String, Object> arguments) {
		if (!offered.contains(tool))
			throw new IllegalStateException(tool.name() + " is not offered");
		return tool.readOnly() ? reads.call(tool, arguments) : changing.call(tool, arguments);
	}
}
