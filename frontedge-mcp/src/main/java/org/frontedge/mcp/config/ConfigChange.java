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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.frontcache.guard.GuardAction;

/**
 * What a new version of a rules file does that the one before did not, by rule. A list of facts about two files, not a
 * judgement: whether a rule ought to be enforced is a person's to say.
 *
 * @param enforcing rules that refuse or hold requests and are new, or were a dry run, or were changed
 * @param loosening rules that are gone, stopped refusing, or let more through
 * @param reordered whether rules both files have now run in another order - the first match answers
 */
public record ConfigChange(List<Map<String, Object>> enforcing, List<Map<String, Object>> loosening, List<String> added,
		List<String> removed, List<Map<String, Object>> changed, boolean reordered) {

	public static ConfigChange between(ConfigCheck before, ConfigCheck after) {
		Map<String, ConfigCheck.Rule> old = byName(before.rules());
		Map<String, ConfigCheck.Rule> now = byName(after.rules());

		List<Map<String, Object>> enforcing = new ArrayList<>();
		List<Map<String, Object>> loosening = new ArrayList<>();
		List<String> added = new ArrayList<>();
		List<String> removed = new ArrayList<>();
		List<Map<String, Object>> changed = new ArrayList<>();

		for (Map.Entry<String, ConfigCheck.Rule> entry : now.entrySet()) {
			ConfigCheck.Rule rule = entry.getValue();
			ConfigCheck.Rule was = old.get(entry.getKey());
			if (null != was && was.meaning().equals(rule.meaning()))
				continue;
			if (null == was) {
				added.add(rule.line());
			} else {
				Map<String, Object> change = new LinkedHashMap<>();
				change.put("before", was.line());
				change.put("after", rule.line());
				changed.add(change);
			}
			if (null == rule.guard())
				continue;

			if (enforces(rule))
				enforcing.add(entry(rule, null == was ? "new" : enforces(was) ? "changed, enforced before as well"
						: was.guard().isDryRun() ? "was a dry run" : "did not refuse or hold before"));
			else if (scores(rule, 1) && isReadByAnEnforcedRule(rule, after))
				enforcing.add(entry(rule, "adds to a score an enforced rule reads"));

			if (null != was && enforces(was) && !enforces(rule))
				loosening.add(entry(rule, rule.guard().isDryRun() ? "is a dry run now" : "no longer refuses or holds"));
			else if (is(rule, GuardAction.Type.ALLOW))
				loosening.add(entry(rule, "lets what it matches past every rule below it"));
			else if (scores(rule, -1))
				loosening.add(entry(rule, "takes from a score"));
		}
		for (Map.Entry<String, ConfigCheck.Rule> entry : old.entrySet())
			if (!now.containsKey(entry.getKey())) {
				removed.add(entry.getValue().line());
				if (null != entry.getValue().guard())
					loosening.add(entry(entry.getValue(), "removed"));
			}

		List<String> kept = old.keySet().stream().filter(now::containsKey).toList();
		return new ConfigChange(enforcing, loosening, added, removed, changed,
				!kept.equals(now.keySet().stream().filter(old::containsKey).toList()));
	}

	/** Two rules may have one name: the second is told apart by its number. */
	private static Map<String, ConfigCheck.Rule> byName(List<ConfigCheck.Rule> rules) {
		Map<String, Integer> seen = new HashMap<>();
		Map<String, ConfigCheck.Rule> byName = new LinkedHashMap<>();
		for (ConfigCheck.Rule rule : rules)
			byName.put(rule.name() + "\n" + seen.merge(rule.name(), 1, Integer::sum), rule);
		return byName;
	}

	private static boolean enforces(ConfigCheck.Rule rule) {
		return !rule.guard().isDryRun() && switch (rule.guard().getAction().getType()) {
		case REJECT, REDIRECT, CHALLENGE, DELAY, PACE -> true;
		default -> false;
		};
	}

	private static boolean is(ConfigCheck.Rule rule, GuardAction.Type type) {
		return !rule.guard().isDryRun() && type == rule.guard().getAction().getType();
	}

	private static boolean scores(ConfigCheck.Rule rule, int sign) {
		return is(rule, GuardAction.Type.SCORE) && sign == Integer.signum(rule.guard().getAction().getWeight());
	}

	private static boolean isReadByAnEnforcedRule(ConfigCheck.Rule score, ConfigCheck file) {
		return file.rules().stream().anyMatch(rule -> enforces(rule)
				&& rule.guard().getReadScores().contains(score.guard().getAction().getScoreName()));
	}

	private static Map<String, Object> entry(ConfigCheck.Rule rule, String why) {
		Map<String, Object> entry = new LinkedHashMap<>();
		entry.put("rule", rule.name());
		entry.put("why", why);
		entry.put("line", rule.line());
		return entry;
	}
}
