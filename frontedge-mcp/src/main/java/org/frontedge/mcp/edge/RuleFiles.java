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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.frontcache.bots.VisitorTypes;
import org.frontcache.io.ConfigFile;
import org.frontcache.io.ConfigFileStore;
import org.frontcache.io.ConfigWriteAction;
import org.frontcache.io.FrontcacheAction;
import org.frontcache.license.BuildInfo;
import org.frontedge.mcp.config.ConfigChange;
import org.frontedge.mcp.config.ConfigCheck;
import org.frontedge.mcp.config.UnifiedDiff;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** The five config files an edge's API writes: read, checked, and compared with a new version. Nothing is written. */
final class RuleFiles {

	/** The read of each file, and the field of its answer that holds the file. */
	private enum Read {
		GUARD_RULES(ConfigFile.GUARD_RULES, FrontcacheAction.GET_GUARD_CONFIG, "guardConfig"),
		BOTS(ConfigFile.BOTS, FrontcacheAction.GET_BOTS_CONFIG, "botsConfig"),
		DYNAMIC_URLS(ConfigFile.DYNAMIC_URLS, FrontcacheAction.GET_DYNAMIC_URLS_CONFIG, "dynamicURLsConfig"),
		FALLBACKS(ConfigFile.FALLBACKS, FrontcacheAction.GET_FALLBACKS_CONFIG, "fallbacksConfig"),
		RESILIENCE(ConfigFile.RESILIENCE, FrontcacheAction.GET_RESILIENCE_CONFIGS, "resilienceConfig");

		private final ConfigFile file;
		private final String action;
		private final String field;

		Read(ConfigFile file, String action, String field) {
			this.file = file;
			this.action = action;
			this.field = field;
		}
	}

	private static final int MAX_CONTENT = 1024 * 1024;
	private static final int MAX_MESSAGES = 100;
	private static final int MAX_MESSAGE = 500;
	private static final int MAX_DIFF = 96 * 1024;

	private static final ObjectMapper JSON = new ObjectMapper();

	private RuleFiles() {
	}

	/** The file as the edge has it, with the hash a write of it needs. */
	static EdgeCall read(Edge edge, String action) {
		for (Read read : Read.values())
			if (read.action.equals(action))
				return read(edge, read);
		throw new IllegalStateException(action + " reads no config file");
	}

	static boolean isRead(String action) {
		for (Read read : Read.values())
			if (read.action.equals(action))
				return true;
		return false;
	}

	private static EdgeCall read(Edge edge, Read read) {
		EdgeCall call = EdgeCall.send(edge, Map.of("action", read.action));
		if (Read.RESILIENCE == read && Outcome.UNSUPPORTED == call.outcome())
			call = beforeTheRename(edge, call);
		return null == call.answer() ? call : call.withBaseHash(ConfigFileStore.hash(call.answer().path(read.field).asText()));
	}

	/** A node older than 2.7 has the file under its former name. */
	@SuppressWarnings("deprecation")
	private static EdgeCall beforeTheRename(Edge edge, EdgeCall unsupported) {
		EdgeCall call = EdgeCall.send(edge, Map.of("action", FrontcacheAction.GET_HYSTRIX_CONFIGS));
		return Outcome.UNSUPPORTED == call.outcome() ? unsupported : call;
	}

	/** Whether {@code file} names a plugin's config, which this server neither shows nor compares. */
	static boolean isPlugins(String file) {
		return null != file && file.startsWith(ConfigWriteAction.PLUGIN_PREFIX);
	}

	static ConfigFile named(String file) {
		ConfigFile configFile = ConfigFile.byId(file);
		if (null == configFile)
			throw new IllegalArgumentException("file is one of " + ConfigFile.ids().replace("|", ", "));
		return configFile;
	}

	/** The argument as it is: a file may be empty, and its spaces are its own. */
	static String content(Map<String, Object> arguments) {
		if (!(arguments.get("content") instanceof String content))
			throw new IllegalArgumentException("content is the whole file, not a part of it");
		if (MAX_CONTENT < content.length())
			throw new IllegalArgumentException("content is over " + MAX_CONTENT / 1024 + " KiB");
		return content;
	}

	/**
	 * The check with no node, or with what one node declares.
	 *
	 * @param edge the edge the file is meant for, or null
	 */
	static Map<String, Object> check(ConfigFile file, String content, Edge edge, Fleet fleet) {
		Map<String, Object> result = new LinkedHashMap<>();
		// what its bots.conf declares is the one thing a check can learn from it
		Fleet.Asked asked = null == edge ? null : fleet.ask(edge, (each, facts) -> read(each, Read.BOTS));
		ConfigCheck check = ConfigCheck.of(file, content, null == asked ? null : types(asked.call()));
		result.put("ok", check.errors().isEmpty());
		result.put("errors", messages(check.errors()));
		List<String> notChecked = new ArrayList<>(check.notChecked());
		result.put("checkedBy", "server");
		result.put("parserRelease", BuildInfo.current().getVersion());
		if (null != edge) {
			result.put("edge", edge.label());
			if (null != asked.release())
				result.put("edgeRelease", asked.release());
			if (null == types(asked.call()))
				notChecked.add("edge " + edge.label() + ", which gave no answer: " + asked.call().detail());
			String newer = newer(asked.release());
			if (null != newer)
				notChecked.add(newer);
		}
		result.put("notChecked", messages(notChecked));
		return result;
	}

	/** What writing {@code content} would do to the file the edge has now. */
	static EdgeCall propose(Edge edge, EdgeFacts facts, ConfigFile file, String content) {
		Read read = Read.valueOf(file.name());
		EdgeCall current = read(edge, read);
		String before;
		boolean newFile = false;
		if (null != current.answer()) {
			before = ConfigFileStore.normalize(current.answer().path(read.field).asText());
		} else if (Outcome.REFUSED == current.outcome() && current.detail().endsWith("not found")) {
			before = "";
			newFile = true;
		} else {
			return current;
		}

		String after = ConfigFileStore.normalize(content);
		VisitorTypes types = ConfigFile.GUARD_RULES == file ? types(read(edge, Read.BOTS)) : null;
		ConfigCheck check = ConfigCheck.of(file, after, types);

		ObjectNode answer = JSON.createObjectNode();
		if (ConfigFile.GUARD_RULES == file || ConfigFile.BOTS == file) {
			ConfigChange change = ConfigChange.between(ConfigCheck.of(file, before, types), check);
			// first, so that whoever is shown the start of a result is shown these
			if (ConfigFile.GUARD_RULES == file) {
				answer.set("enforcing", JSON.valueToTree(change.enforcing()));
				answer.set("loosening", JSON.valueToTree(change.loosening()));
			}
			answer.set("added", JSON.valueToTree(change.added()));
			answer.set("removed", JSON.valueToTree(change.removed()));
			answer.set("changed", JSON.valueToTree(change.changed()));
			answer.put("reordered", change.reordered());
		}
		answer.put("ok", check.errors().isEmpty());
		answer.set("errors", JSON.valueToTree(messages(check.errors())));
		List<String> notChecked = new ArrayList<>(check.notChecked());
		String newer = newer(facts.release());
		if (null != newer)
			notChecked.add(newer);
		answer.set("notChecked", JSON.valueToTree(messages(notChecked)));
		answer.put("parserRelease", BuildInfo.current().getVersion());
		answer.put("newFile", newFile);

		String diff = UnifiedDiff.of(file.getFileName(), before, after);
		answer.put("unchanged", diff.isEmpty());
		if (diff.length() <= MAX_DIFF)
			answer.put("diff", diff);
		else
			answer.put("diffLeftOut", diff.length() / 1024 + " KiB");
		return EdgeCall.ok(answer).withBaseHash(ConfigFileStore.hash(before));
	}

	/** The types the edge's rules may name; null - none known - when it did not say. */
	private static VisitorTypes types(EdgeCall bots) {
		if (null != bots.answer())
			return ConfigCheck.typesOf(bots.answer().path(Read.BOTS.field).asText());
		return Outcome.REFUSED == bots.outcome() ? VisitorTypes.ROOTS : null;
	}

	private static String newer(String release) {
		String own = BuildInfo.current().getVersion();
		return null == release || own.equals(release) ? null : "the edge runs " + release + " and this check is " + own
				+ "'s: what a rule may say differs between releases, and an older node skips a line it does not know";
	}

	/** The parser quotes the line, and a line can be long. */
	private static List<String> messages(List<String> all) {
		List<String> messages = new ArrayList<>(all.stream().limit(MAX_MESSAGES)
				.map(message -> message.length() <= MAX_MESSAGE ? message : message.substring(0, MAX_MESSAGE) + "…").toList());
		if (MAX_MESSAGES < all.size())
			messages.add("… and " + (all.size() - MAX_MESSAGES) + " more");
		return messages;
	}
}
