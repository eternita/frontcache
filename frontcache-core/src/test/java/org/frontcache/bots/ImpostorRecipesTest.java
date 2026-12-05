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
package org.frontcache.bots;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.frontcache.core.RequestContext;
import org.frontcache.guard.GuardRule;
import org.frontcache.guard.GuardRuleParser;
import org.frontcache.plugin.host.ServletFakes;
import org.junit.Test;

/**
 * docs/guard-getting-started.md section 4.5 - the {@code bots.conf} and guard rules an operator copies to tell a
 * browser from a library wearing a browser's name - parsed by the node's own parsers, and held to what the section
 * says they do: a library is an impostor, a browser (and a crawler that says what it is, and a fragment) is not.
 */
public class ImpostorRecipesTest {

	private static final File GUIDE = new File("../docs/guard-getting-started.md");

	private static final String CHROME = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko)"
			+ " Chrome/152.0.0.0 Safari/537.36";
	private static final String GOOGLEBOT = "Mozilla/5.0 (Linux; Android 6.0.1; Nexus 5X Build/MMB29P) AppleWebKit/537.36"
			+ " (KHTML, like Gecko) Chrome/152.0.0.0 Mobile Safari/537.36 (compatible; Googlebot/2.1;"
			+ " +http://www.google.com/bot.html)";

	/** The fenced blocks of the section, each as its non-blank lines. */
	private static List<List<String>> blocks() throws Exception {
		String text = Files.readString(GUIDE.toPath(), StandardCharsets.UTF_8);
		int from = text.indexOf("### 4.5 ");
		assertTrue("the guide has section 4.5", -1 < from);
		// up to the next heading, of either level - §4.5 is not the last subsection of §4 (§4.6, 2.15.0)
		int to = text.indexOf("\n## ", from);
		int next = text.indexOf("\n### ", from + 1);
		if (-1 < next && next < to)
			to = next;
		String section = text.substring(from, to);
		List<List<String>> blocks = new ArrayList<>();
		int at = 0;
		while (true)
		{
			int open = section.indexOf("\n```\n", at);
			if (-1 == open)
				break;
			int close = section.indexOf("\n```", open + 5);
			List<String> lines = new ArrayList<>();
			for (String line : section.substring(open + 5, close).split("\n"))
				if (!line.isBlank())
					lines.add(line.trim());
			blocks.add(lines);
			at = close + 4;
		}
		return blocks;
	}

	private static List<BotRule> botRules(List<String> block) {
		List<String> declarations = new ArrayList<>();
		for (String line : block)
			if (VisitorTypes.isDeclaration(line))
				declarations.add(line);
		VisitorTypes types = VisitorTypes.of(declarations.toArray(new String[0]));
		List<BotRule> rules = new ArrayList<>();
		for (String line : block)
			if (!VisitorTypes.isDeclaration(line))
				rules.add(BotRuleParser.parse(line, types));
		return rules;
	}

	/** The first rule of the block that matches, or null. */
	private static BotRule decide(List<BotRule> rules, ServletFakes.Request request) {
		RequestContext context = request.context();
		for (BotRule rule : rules)
			if (rule.matches(context))
				return rule;
		return null;
	}

	private static ServletFakes.Request browser() {
		return new ServletFakes.Request().header("User-Agent", CHROME).header("Sec-Fetch-Mode", "navigate")
				.header("Sec-Fetch-Dest", "document").header("Sec-CH-UA", "\"Chromium\";v=\"152\"")
				.header("Sec-CH-UA-Platform", "\"Windows\"").header("Accept-Language", "en-US,en;q=0.9");
	}

	@Test
	public void theSectionsRulesParseAndSortLibrariesFromBrowsers() throws Exception {
		List<List<String>> blocks = blocks();
		assertEquals("a bots.conf block and a guard-rules block", 2, blocks.size());

		List<BotRule> rules = botRules(blocks.get(0));
		assertEquals(4, rules.size());
		for (BotRule rule : rules)
			assertEquals(rule.getName(), "impostor", rule.getVisitorType());

		assertEquals("a browser is no impostor", null, decide(rules, browser()));

		BotRule library = decide(rules, new ServletFakes.Request().header("User-Agent", CHROME));
		assertNotNull("a library wearing Chrome's name", library);
		assertEquals("impostor-no-fetch", library.getName());

		assertEquals("Chrome over HTTPS without client hints", "impostor-no-hints", decide(rules,
				new ServletFakes.Request().header("User-Agent", CHROME).header("Sec-Fetch-Mode", "navigate")
						.header("Accept-Language", "en")).getName());
		assertEquals("impostor-no-language", decide(rules, new ServletFakes.Request().header("User-Agent", CHROME)
				.header("Sec-Fetch-Mode", "navigate").header("Sec-CH-UA", "\"Chromium\";v=\"152\"")).getName());
		assertEquals("impostor-platform", decide(rules, browser().header("Sec-CH-UA-Platform", "\"Linux\"")).getName());

		assertEquals("a crawler that says what it is is left to the keyword lines", null,
				decide(rules, new ServletFakes.Request().header("User-Agent", GOOGLEBOT)));
		assertEquals("a fragment carries the node's headers, not the browser's", null,
				decide(rules, new ServletFakes.Request().header("User-Agent", CHROME).type(org.frontcache.core.FCHeaders.COMPONENT_INCLUDE)));

		GuardRule limit = new GuardRuleParser(Set.of(), VisitorTypes.of("@type impostor like bot"))
				.parse(blocks.get(1).get(0));
		assertNotNull(limit);
		assertTrue("ships as a dry run", limit.isDryRun());
		assertFalse(limit.toString().isEmpty());
	}
}
