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
import java.util.Set;
import java.util.TreeSet;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** The part of a Prometheus scrape that was asked for: the whole of one is a conversation's worth of text. */
final class Scrape {

	static final int MAX_SERIES = 200;

	private Scrape() {
	}

	/** @param prefixes what a series' name may begin with */
	static ObjectNode of(String scrape, List<String> prefixes) {
		ObjectNode answer = JsonNodeFactory.instance.objectNode();
		// one reading of a counter says nothing: two of them and the time between do
		answer.put("readAt", System.currentTimeMillis());
		ArrayNode series = answer.putArray("series");
		int matched = 0;
		Set<String> names = new TreeSet<>();
		for (String line : scrape.split("\n")) {
			if (line.startsWith("# TYPE "))
				names.add(line.split(" ")[2]);
			if (line.isBlank() || line.startsWith("#") || prefixes.stream().noneMatch(line::startsWith))
				continue;
			if (++matched <= MAX_SERIES)
				series.add(line.trim());
		}
		answer.put("matched", matched);
		answer.put("more", MAX_SERIES < matched);
		if (0 == matched)
			names.forEach(answer.putArray("availableNames")::add);
		return answer;
	}
}
