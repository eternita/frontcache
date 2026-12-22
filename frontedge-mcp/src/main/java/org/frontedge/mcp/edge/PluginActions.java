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

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import org.frontcache.io.FrontcacheAction;
import org.frontcache.license.BuildInfo;
import org.frontcache.management.ManagementScope;
import org.frontcache.management.ScopeTable;
import org.frontedge.mcp.catalog.ActionDecision;
import org.frontedge.mcp.catalog.ActionKind;
import org.frontedge.mcp.catalog.ToolCatalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * The actions a node's plugins add. No plugin says which of its actions change something; its node does, by the key - so
 * unless changing plugins is allowed, one is called only with a key the node would refuse a change from.
 */
final class PluginActions {

	private static final Pattern RELEASE = Pattern.compile("(\\d{1,6})\\.(\\d{1,6})\\.(\\d{1,6})(-.*)?");

	private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]{0,63}");

	private PluginActions() {
	}

	/** {@code help} without the core's actions. */
	static EdgeCall list(Edge edge) {
		EdgeCall help = EdgeCall.send(edge, Map.of("action", FrontcacheAction.HELP));
		if (null == help.answer())
			return help;
		ObjectNode answer = JsonNodeFactory.instance.objectNode();
		ObjectNode actions = answer.putObject("actions");
		for (Map.Entry<String, JsonNode> action : help.answer().path("actionsDescription").properties())
			if (!ScopeTable.coreActions().contains(action.getKey()))
				actions.set(action.getKey(), action.getValue());
		return EdgeCall.ok(answer);
	}

	/** @throws IllegalArgumentException when it is no plugin's action, or a parameter would name another one */
	static Map<String, String> params(String action, Object params) {
		if (null == action || !NAME.matcher(action).matches())
			throw new IllegalArgumentException("action is a name list-plugin-actions gave");
		ActionDecision core = ToolCatalog.ACTIONS.get(action);
		if (null != core)
			throw new IllegalArgumentException(action + " is the node's own action, not a plugin's: " + switch (core.kind()) {
			case READ -> "the tool of that name calls it";
			case FOLDED -> core.note() + " answers it";
			case WRITE -> "it changes the node, and only the tool of that name does it, when it is allowed";
			case NEVER -> "it is not offered: it " + core.note();
			});

		Map<String, String> sent = new LinkedHashMap<>();
		if (params instanceof Map<?, ?> given)
			given.forEach((name, value) -> sent.put(String.valueOf(name), String.valueOf(value)));
		if (null != sent.put("action", action))
			throw new IllegalArgumentException("params may not hold action");
		return sent;
	}

	static EdgeCall call(Edge edge, EdgeFacts facts, Map<String, String> params) {
		String refusal = refusal(facts);
		return null != refusal ? EdgeCall.notSent(refusal) : answered(EdgeCall.send(edge, params), params);
	}

	/** With changes to plugins allowed. What is left to refuse is a call that would change something else. */
	static EdgeCall change(Edge edge, EdgeFacts facts, Map<String, String> params) {
		boolean onlyPlugins = facts.enforcedByNode(List.of(ManagementScope.PLUGINS.id()));
		if (!onlyPlugins && isNewer(facts.release()))
			return EdgeCall.notSent("this node is newer than this server, or does not say its release, and may have an action of"
					+ " its own under this name: give this server a key with the scopes read, plugins, or upgrade it");
		return answered(EdgeCall.change(edge, params), params);
	}

	private static EdgeCall answered(EdgeCall call, Map<String, String> params) {
		return Outcome.UNSUPPORTED == call.outcome()
				? call.withDetail("no plugin on this node answers " + params.get("action")) : call;
	}

	/** Whether the node's release is one that may have actions this build has never heard of. */
	static boolean isNewer(String release) {
		if (null == release)
			return true;
		if (EdgeFacts.RELEASE_UNKNOWN.equals(release))
			return false;
		int[] node = numbers(release);
		int[] own = numbers(BuildInfo.current().getVersion());
		return null == node || null == own || 0 < Arrays.compare(node, own);
	}

	/** {@code 2.17.0-RC} counts as {@code 2.17.0}; null for what is no release. */
	private static int[] numbers(String release) {
		Matcher matcher = RELEASE.matcher(release);
		return matcher.matches() ? IntStream.rangeClosed(1, 3).map(i -> Integer.parseInt(matcher.group(i))).toArray() : null;
	}

	/** Why the node might carry out a change this server took for a read, or null when it would not. */
	private static String refusal(EdgeFacts facts) {
		if (facts.enforcedByNode())
			return null;
		String why = "this server cannot tell a plugin's read from its write, and this node would not refuse the write: "
				+ facts.couldWrite();
		if (EdgeFacts.KeyKind.NAMED != facts.keyKind() || facts.scopes().contains(ManagementScope.ALL.id())
				|| facts.scopes().contains(ManagementScope.PLUGINS.id()))
			return why;
		// the key may change something else. That a name is not a core action is known only for a node of this release:
		// a newer one may have an action of its own under it
		return BuildInfo.current().getVersion().equals(facts.release()) ? null : why;
	}
}
