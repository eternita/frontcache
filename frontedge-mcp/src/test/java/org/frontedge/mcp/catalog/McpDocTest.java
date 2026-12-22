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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.junit.Test;

/** docs/mcp.md and the skill's section on this server, held to the catalog: what they name exists, under that switch. */
public class McpDocTest {

	private static final Path DOC = Path.of("../docs/mcp.md");
	private static final Path SKILL = Path.of("../skills/frontcache-operator/SKILL.md");

	private static final Pattern CODE = Pattern.compile("`([a-z]+(?:-[a-z]+)*)`");

	@Test
	public void theDocListsEveryToolUnderItsSwitch() throws IOException {
		Map<String, Set<String>> documented = new TreeMap<>();
		for (String line : section(DOC, "## The tools").lines().filter(line -> line.startsWith("| `")).toList()) {
			String[] cells = line.split("\\|");
			for (String tool : names(cells[1]))
				assertEquals(tool + " is listed twice", null, documented.put(tool, names(cells[3])));
		}
		Map<String, Set<String>> offered = new TreeMap<>();
		for (ToolDefinition tool : ToolCatalog.CHANGES)
			offered.put(tool.name(), new TreeSet<>(tool.switches()));
		for (ToolDefinition tool : ToolCatalog.READS)   // last: plugin-action is offered with no switch too
			offered.put(tool.name(), Set.of());
		assertEquals(offered, documented);
	}

	@Test
	public void theDocExplainsEveryOutcome() throws IOException {
		Set<String> explained = section(DOC, "## Reading an answer").lines().filter(line -> line.startsWith("| `"))
				.flatMap(line -> names(line.split("\\|")[1]).stream()).collect(Collectors.toSet());
		assertEquals(Set.copyOf(ToolCatalog.OUTCOMES), explained);
	}

	/** An agent calls what the skill names; a tool that is not there sends it back to a shell and the key. */
	@Test
	public void theSkillNamesOnlyToolsThereAre() throws IOException {
		Set<String> known = ToolCatalog.READS.stream().map(ToolDefinition::name).collect(Collectors.toCollection(TreeSet::new));
		ToolCatalog.CHANGES.forEach(tool -> known.add(tool.name()));
		known.addAll(ToolCatalog.OUTCOMES);
		known.add("frontedge-mcp");
		Set<String> named = names(section(SKILL, "## With the MCP server")).stream().filter(name -> name.contains("-"))
				.collect(Collectors.toCollection(TreeSet::new));
		assertTrue(named.toString(), named.containsAll(Set.of("list-edges", "propose-config", "set-config")));
		named.removeAll(known);
		assertEquals(Set.of(), named);
	}

	private static Set<String> names(String text) {
		Set<String> names = new TreeSet<>();
		Matcher code = CODE.matcher(text);
		while (code.find())
			names.add(code.group(1));
		return names;
	}

	private static String section(Path file, String heading) throws IOException {
		String text = Files.readString(file, StandardCharsets.UTF_8);
		int start = text.indexOf("\n" + heading + "\n");
		assertTrue(file + " has " + heading, 0 <= start);
		int end = text.indexOf("\n## ", start + heading.length());
		return text.substring(start, 0 <= end ? end : text.length());
	}
}
