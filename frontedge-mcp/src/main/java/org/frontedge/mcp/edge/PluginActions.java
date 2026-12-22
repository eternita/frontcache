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

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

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
 * one is called only with a key the node would refuse a change from.
 */
final class PluginActions {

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
			case WRITE, NEVER -> "it changes the node, and this server does not call it";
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
		return null != refusal ? EdgeCall.notSent(refusal) : EdgeCall.send(edge, params);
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
