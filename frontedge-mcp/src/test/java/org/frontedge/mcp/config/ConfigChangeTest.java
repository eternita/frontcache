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
package org.frontedge.mcp.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;

import org.frontcache.io.ConfigFile;
import org.junit.Test;

public class ConfigChangeTest {

	private static final String BEFORE = """
			office | client-ip:@bots/office.txt | allow
			spam   | uri~^/wp-admin | reject:403
			trial  | uri~^/old | reject:410 | dry-run
			loud   | rate:100/10s | reject:429
			""";

	@Test
	public void spacingAndCommentsChangeNothing() {
		ConfigChange change = change(BEFORE, "# a note\n" + BEFORE.replaceAll(" +\\| +", " | "));
		assertEquals(new ConfigChange(List.of(), List.of(), List.of(), List.of(), List.of(), false), change);
	}

	@Test
	public void whatWouldRefuseThatDidNotIsNamed() {
		ConfigChange change = change(BEFORE, BEFORE.replace("reject:410 | dry-run", "reject:410").replace("100/10s", "50/10s")
				+ "new | uri~^/new | redirect:302 /\nquiet | uri~^/q | reject:403 | dry-run\nheld | uri~^/h | delay:2s\n");
		assertEquals(Map.of("trial", "was a dry run", "loud", "changed, enforced before as well", "new", "new", "held", "new"),
				named(change.enforcing()));
		assertEquals(Map.of(), named(change.loosening()));
		assertEquals(3, change.added().size());
		assertEquals(2, change.changed().size());
	}

	@Test
	public void whatWouldStopRefusingIsNamed() {
		ConfigChange change = change(BEFORE, """
				spam   | uri~^/wp-admin | reject:403 | dry-run
				loud   | rate:100/10s | allow
				trial  | uri~^/old | reject:410 | dry-run
				bots   | ua~Googlebot | allow
				""".replace("loud   | rate:100/10s | allow", "loud   | uri~^/x | score bad -2"));
		assertEquals(Map.of("spam", "is a dry run now", "loud", "no longer refuses or holds", "bots",
				"lets what it matches past every rule below it", "office", "removed"), named(change.loosening()));
		assertEquals(Map.of(), named(change.enforcing()));
		assertTrue("loud runs above trial now", change.reordered());
	}

	/** It refuses nobody itself, and the rule that reads it refuses more. */
	@Test
	public void aScoreAnEnforcedRuleReadsCounts() {
		String reader = "bad | score:bad>=3 | reject:403";
		String before = "one | uri~^/a | score bad +1\n" + reader;
		String after = "one | uri~^/a | score bad +1\ntwo | uri~^/b | score bad +3\n" + reader;
		assertEquals(Map.of("two", "adds to a score an enforced rule reads"), named(change(before, after).enforcing()));
		assertEquals(Map.of(), named(change(before + " | dry-run", after + " | dry-run").enforcing()));
	}

	@Test
	public void twoRulesOfOneNameAreTwo() {
		String twice = "a | uri~^/1 | reject:403\na | uri~^/2 | reject:403\n";
		assertEquals(1, change(twice, "a | uri~^/1 | reject:403\n").removed().size());
		assertFalse(change(twice, twice).reordered());
	}

	private static ConfigChange change(String before, String after) {
		ConfigCheck now = ConfigCheck.of(ConfigFile.GUARD_RULES, after, null);
		assertEquals(List.of(), now.errors());
		return ConfigChange.between(ConfigCheck.of(ConfigFile.GUARD_RULES, before, null), now);
	}

	private static Map<Object, Object> named(List<Map<String, Object>> entries) {
		Map<Object, Object> named = new java.util.HashMap<>();
		entries.forEach(entry -> named.put(entry.get("rule"), entry.get("why")));
		return named;
	}
}
