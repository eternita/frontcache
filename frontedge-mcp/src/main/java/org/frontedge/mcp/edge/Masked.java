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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.frontcache.io.ConfigFile;
import org.frontcache.io.ConfigRedaction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * What of a config an agent is not shown. The node masks what it is asked for ({@code redacted=true}, 2.17.0); a node
 * that predates the parameter ignores it and answers the file, which is masked here before it is in any result.
 */
final class Masked {

	private static final ObjectMapper JSON = new ObjectMapper();

	private Masked() {
	}

	/** A core file's answer: the node's view, or - from a node that has none - the one made here. */
	static ObjectNode file(ObjectNode answer, String field, ConfigFile file) {
		if (answer.path("redacted").asBoolean() || !answer.hasNonNull(field))
			return answer;
		ConfigRedaction.View view = ConfigRedaction.of(file, answer.get(field).asText());
		return answer.put(field, view.text()).put("redacted", true).put("commentsMasked", view.commentsMasked())
				.set("masked", JSON.valueToTree(view.masked()));
	}

	/**
	 * The rules a node runs, parsed: the same credentials are in their conditions and targets, and no parameter masks
	 * them there. By the fields' names wherever they are - the answers repeat themselves under older names.
	 */
	static ObjectNode rules(ObjectNode answer) {
		mask(answer);
		return answer;
	}

	private static void mask(JsonNode node) {
		if (node instanceof ObjectNode object)
			for (String field : List.of("condition", "action", "initUrl"))
				if (object.path(field).isTextual())
					object.put(field, ConfigRedaction.url(ConfigRedaction.condition(object.get(field).asText())));
		node.forEach(Masked::mask);
	}

	/** Every text in it. */
	static void replaceIn(ArrayNode texts, Map<String, String> replacements) {
		for (int i = 0; i < texts.size(); i++) {
			String text = texts.get(i).asText();
			for (Map.Entry<String, String> each : replacements.entrySet())
				text = text.replace(each.getKey(), each.getValue());
			texts.set(i, text);
		}
	}

	/**
	 * The lines of a file that were masked, each with the edge's own. What an agent was shown masked it can only send
	 * back masked, and most rule files have a comment with a link in it: without this no such file could be changed.
	 *
	 * <p><b>Whole lines, unchanged.</b> A credential is put back only into the very line it stood in - never into one the
	 * agent wrote, where the address beside it may be another.
	 */
	static final class Lines {

		/** masked -> as on the edge, in file order: two links on one host look alike once masked */
		private final Map<String, List<String>> originals;

		private Lines(Map<String, List<String>> originals) {
			this.originals = originals;
		}

		/** @return null when {@code raw} is not the file {@code view} was made of: it changed in between */
		static Lines of(String view, String raw) {
			String[] masked = view.split("\n", -1);
			String[] original = raw.split("\n", -1);
			if (masked.length != original.length)
				return null;
			Map<String, List<String>> all = new HashMap<>();
			for (int i = 0; i < masked.length; i++)
				if (ConfigRedaction.holdsMarker(masked[i]))
					all.computeIfAbsent(masked[i], line -> new ArrayList<>()).add(original[i]);
				else if (!masked[i].equals(original[i]))
					return null;
			return new Lines(all);
		}

		/** @return null when it cannot be told which original a line stands for: lines that look alike, and not all are there */
		String putBack(String content) {
			Map<String, Integer> seen = new HashMap<>();
			String[] lines = content.split("\n", -1);
			for (int i = 0; i < lines.length; i++) {
				List<String> raw = originals.get(lines[i]);
				if (null == raw)
					continue;
				int nth = seen.merge(lines[i], 1, Integer::sum) - 1;
				lines[i] = raw.get(Math.min(nth, raw.size() - 1));
			}
			for (Map.Entry<String, Integer> each : seen.entrySet()) {
				List<String> raw = originals.get(each.getKey());
				if (1 < Set.copyOf(raw).size() && each.getValue() != raw.size())
					return null;
			}
			return String.join("\n", lines);
		}

		/** original -> masked: what must not be quoted back. */
		Map<String, String> toHide() {
			Map<String, String> hide = new HashMap<>();
			originals.forEach((masked, raw) -> raw.forEach(each -> hide.put(each.trim(), masked.trim())));
			return hide;
		}
	}

	/** Which lines of {@code content} hold a marker and are no line of {@code view}: nobody knows what they stood for. */
	static List<String> strayMarkers(String content, String view) {
		if (!ConfigRedaction.holdsMarker(content))
			return List.of();
		Set<String> shown = view.lines().filter(ConfigRedaction::holdsMarker).collect(Collectors.toSet());
		List<String> stray = new ArrayList<>();
		String[] lines = content.split("\n", -1);
		for (int i = 0; i < lines.length; i++)
			if (ConfigRedaction.holdsMarker(lines[i]) && !shown.contains(lines[i]))
				stray.add("line " + (i + 1) + " holds " + ConfigRedaction.MARKER + " and is no line of the edge's file as it was"
						+ " shown: keep such a line whole, or write it with its value");
		return stray;
	}
}
