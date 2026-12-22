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

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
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

/** The five config files an edge's API writes: read, checked, compared with a new version, and replaced by it. */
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

	/** What a node's container takes of a form, by default: a longer one is refused by no rule of the node's. */
	private static final int MAX_FORM = 200_000;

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

	/**
	 * Replaces the file the agent read with {@code content}, and says what that changed and how to put it back.
	 *
	 * @param baseHash the hash of the file the agent read
	 */
	static EdgeCall write(Edge edge, EdgeFacts facts, ConfigFile file, String content, String baseHash) {
		String after = ConfigFileStore.normalize(content);
		if (MAX_FORM - 1000 < URLEncoder.encode(after, StandardCharsets.UTF_8).length())
			return EdgeCall.notSent("the file is longer than a node takes in one call: it has to be edited on the node");

		Proposal proposal = compare(edge, facts, file, after);
		if (null == proposal.change())
			return proposal.current();
		if (!proposal.change().path("ok").asBoolean())
			return EdgeCall.notSent("nothing was sent: a node would refuse the lines in `errors`", proposal.change());

		EdgeCall written = EdgeCall.change(edge, Map.of("action", FrontcacheAction.SET_CONFIG, "file", file.getId(),
				"content", after, "baseHash", baseHash, "apply", "true"));
		// against another file than the one the agent read, the comparison above is of no change it asked for
		if (Outcome.OK != written.outcome() || null == written.answer()
				|| !baseHash.equalsIgnoreCase(ConfigFileStore.hash(proposal.before())))
			return written;

		boolean replaced = written.answer().path("written").asBoolean();
		if (replaced && !written.answer().path("applied").asBoolean())
			written = written.withDetail("the file is written and NOT in force: the node still runs the one before");
		return written.answering(node -> {
			ObjectNode answer = proposal.change().deepCopy().setAll(node);
			if (replaced && !proposal.newFile())
				answer.set("undo", JSON.valueToTree(undo(edge, file, proposal.before(), after)));
			else if (replaced)
				answer.put("undoOnTheNode", "there was no such file: delete conf/" + file.getFileName() + " and reload");
			if (Fleet.size(answer) <= Fleet.MAX_ANSWERS)
				return answer;
			// what became of the write is never what is left out
			return node.put("changeLeftOut", "too long to show; the file before is on the node, as `backupFile`");
		});
	}

	private static Map<String, Object> undo(Edge edge, ConfigFile file, String before, String after) {
		Map<String, Object> arguments = new LinkedHashMap<>();
		arguments.put("edge", edge.label());
		arguments.put("file", file.getId());
		arguments.put("content", before);
		arguments.put("baseHash", ConfigFileStore.hash(after));
		Map<String, Object> undo = new LinkedHashMap<>();
		undo.put("tool", FrontcacheAction.SET_CONFIG);
		undo.put("arguments", arguments);
		return undo;
	}

	/** What writing {@code content} would do to the file the edge has now. */
	static EdgeCall propose(Edge edge, EdgeFacts facts, ConfigFile file, String content) {
		Proposal proposal = compare(edge, facts, file, ConfigFileStore.normalize(content));
		return null == proposal.change() ? proposal.current()
				: EdgeCall.ok(proposal.change()).withBaseHash(ConfigFileStore.hash(proposal.before()));
	}

	/**
	 * @param current the read of the file the edge has now
	 * @param before  that file; empty when there is none
	 * @param change  what the new one changes; null when the edge did not say what it has
	 */
	private record Proposal(EdgeCall current, String before, boolean newFile, ObjectNode change) {
	}

	private static Proposal compare(Edge edge, EdgeFacts facts, ConfigFile file, String after) {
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
			return new Proposal(current, null, false, null);
		}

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
		return new Proposal(current, before, newFile, answer);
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
