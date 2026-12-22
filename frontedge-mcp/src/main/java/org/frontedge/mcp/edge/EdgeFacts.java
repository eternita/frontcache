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

import org.frontcache.management.KeyGrant;
import org.frontcache.management.ManagementScope;
import org.frontcache.management.ScopeTable;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * What an edge said about itself and about the key this server holds for it.
 *
 * @param keyName null for a legacy or an open node
 * @param release null when the key may not read it
 * @param plugins {@code id} and {@code state} of each
 */
record EdgeFacts(KeyKind keyKind, String keyName, List<String> scopes, String release,
		List<Map<String, Object>> plugins) {

	/** A node reports its release as of 2.17.0; an older one is never given a version it did not name. */
	static final String RELEASE_UNKNOWN = "before 2.17.0";

	enum KeyKind {
		/** A key of the node's {@code management-keys.conf}: the one kind that lists what it may do. */
		NAMED,
		/** The node's {@code front-cache.api-key}: everything. */
		MASTER,
		/** The node knows no named keys. What this key may do is unknown - not "everything", not "nothing". */
		LEGACY,
		/** The node has no key at all. */
		OPEN;

		String wireName() {
			return name().toLowerCase(java.util.Locale.ROOT);
		}
	}

	/** Whether the node itself refuses every change made with this key. */
	boolean enforcedByNode() {
		return enforcedByNode(List.of());
	}

	/**
	 * Whether the node itself refuses, for this key, every change but those of these scopes. Only a named key that lists no
	 * scope but them, {@code read} and {@code metrics} is known to: a scope this release has never heard of may write.
	 */
	boolean enforcedByNode(List<String> changes) {
		return KeyKind.NAMED == keyKind && scopes.stream().allMatch(scope -> ManagementScope.READ.id().equals(scope)
				|| ManagementScope.METRICS.id().equals(scope) || changes.contains(scope));
	}

	/** Whether the key may make such a call, as far as is known: a key that lists no scopes is not known to lack one. */
	boolean may(ScopeTable.Requirement needed) {
		return KeyKind.NAMED != keyKind || holds(ManagementScope.ALL) || needed.anyOf().stream().anyMatch(this::holds);
	}

	boolean holds(ManagementScope scope) {
		return scopes.contains(scope.id());
	}

	/** Why {@link #enforcedByNode()} is false and what would make it true, for a person. */
	String couldWrite() {
		return couldWrite(List.of());
	}

	String couldWrite(List<String> changes) {
		String remedy = changes.isEmpty() ? "; a named key with the scope read makes the node refuse every change"
				: "; a named key with the scopes read, " + String.join(", ", changes) + " makes the node refuse every other change";
		return switch (keyKind) {
		case NAMED -> "key " + keyName + " has the scopes " + String.join(", ", scopes) + remedy;
		case MASTER -> "the key is the node's front-cache.api-key, which may do everything" + remedy;
		case LEGACY -> "the node predates 2.17.0: it has one key, for reads and writes alike, until it is upgraded";
		case OPEN -> "the node has no key at all: whoever reaches it may call it" + remedy;
		};
	}

	Map<String, Object> key() {
		Map<String, Object> key = new LinkedHashMap<>();
		key.put("kind", keyKind.wireName());
		if (null != keyName) {
			key.put("name", keyName);
			key.put("scopes", scopes);
		}
		return key;
	}

	/** @param keyInfo the answer to {@code get-key-info}; null for a node that does not have the action */
	static EdgeFacts of(JsonNode keyInfo, JsonNode stats) {
		KeyKind kind;
		String name = null;
		List<String> scopes = new ArrayList<>();
		if (null == keyInfo) {
			kind = KeyKind.LEGACY;
		} else if (!keyInfo.path("keyed").asBoolean()) {
			kind = KeyKind.OPEN;
		} else {
			name = keyInfo.path("name").asText();
			kind = KeyGrant.MASTER.equals(name) ? KeyKind.MASTER : KeyKind.NAMED;
			keyInfo.path("scopes").forEach(scope -> scopes.add(scope.asText()));
		}

		String release = null;
		List<Map<String, Object>> plugins = new ArrayList<>();
		if (null != stats) {
			release = stats.path("version").asText(RELEASE_UNKNOWN);
			for (JsonNode plugin : stats.path("plugins")) {
				Map<String, Object> entry = new LinkedHashMap<>();
				entry.put("id", plugin.path("id").asText());
				entry.put("state", plugin.path("state").asText());
				plugins.add(entry);
			}
		}
		return new EdgeFacts(kind, name, List.copyOf(scopes), release, List.copyOf(plugins));
	}
}
