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
package org.frontcache.console.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.frontcache.io.ActionResponse;
import org.frontcache.io.GetKeyInfoActionResponse;

/**
 * What the key this console sends an edge may do there (2.17.0) - as the edge answered {@code get-key-info}. A plain
 * bean: the JSPs read it through EL.
 *
 * <p>Only a <b>named</b> key restricts: it is the one answer that lists scopes. {@code master} holds every scope; a
 * node that predates management keys answers a ping ({@code legacy}: one key, scopes unknown - never "every scope
 * confirmed", and never a reason to disable anything); an un-keyed node ({@code open}) has no key to restrict; an edge
 * that did not answer, or refused the key, is shown as such and its actions left to the node to refuse.
 *
 * <p>A console's role and a key's scope are two gates in a row: the role says what a person may ask the console to
 * do, the key what the console may ask the node. This is the second.
 */
public class EdgeKey {

	public static final String NAMED = "named";
	public static final String MASTER = "master";
	public static final String LEGACY = "legacy";
	public static final String OPEN = "open";
	public static final String UNREACHABLE = "unreachable";
	public static final String REFUSED = "refused";

	/** The scopes a console action may need, in the keys file's spelling. */
	public static final List<String> SCOPES = List.of("metrics", "read", "invalidate", "cache", "config", "plugins");

	private final String url;
	private final String label;
	private final String state;
	private final String name;
	private final List<String> scopes;
	private final Map<String, String> lacks = new LinkedHashMap<>();

	private EdgeKey(String url, String label, String state, String name, List<String> scopes) {
		this.url = url;
		this.label = label;
		this.state = state;
		this.name = name;
		this.scopes = (null == scopes) ? List.of() : List.copyOf(scopes);
		if (NAMED.equals(state))
			for (String scope : SCOPES)
				if (!this.scopes.contains("all") && !this.scopes.contains(scope))
					lacks.put(scope, lacking(name, scope, label));
	}

	/**
	 * @param url    the edge's canonical URL
	 * @param label  how the console names the edge (host:port)
	 * @param answer the edge's {@code get-key-info}, null when it did not answer
	 */
	public static EdgeKey of(String url, String label, GetKeyInfoActionResponse answer) {
		if (null == answer)
			return new EdgeKey(url, label, UNREACHABLE, null, null);
		if (answer.isLegacy())
			return new EdgeKey(url, label, LEGACY, null, null);
		if (ActionResponse.RESPONSE_STATUS_ERROR.equals(answer.getResponseStatus()))
			return new EdgeKey(url, label, REFUSED, null, null);
		if (!answer.isKeyed())
			return new EdgeKey(url, label, OPEN, null, null);
		if ("master".equals(answer.getName()))
			return new EdgeKey(url, label, MASTER, answer.getName(), answer.getScopes());
		return new EdgeKey(url, label, NAMED, answer.getName(), answer.getScopes());
	}

	/** "this console's key 'viewer-console' has no 'config' on fc-us-1:443". */
	public static String lacking(String keyName, String scope, String edgeLabel) {
		return "this console's key '" + keyName + "' has no '" + scope + "' scope on " + edgeLabel;
	}

	/**
	 * A node's scope refusal reworded for the screen, or null when the answer is no scope refusal. Rendered as what it
	 * is - never as a failed save.
	 */
	public static String scopeRefusal(ActionResponse answer, String edgeLabel) {
		if (null == answer || !answer.isScopeDenied())
			return null;
		if ("master".equals(answer.getRequiredScope()))
			return "this console's key '" + answer.getKeyName() + "' may not make this call on " + edgeLabel
					+ " - only that node's front-cache.api-key may";
		return lacking(answer.getKeyName(), answer.getRequiredScope(), edgeLabel);
	}

	public String getUrl() {
		return url;
	}

	public String getLabel() {
		return label;
	}

	/** {@code named}, {@code master}, {@code legacy}, {@code open}, {@code unreachable} or {@code refused}. */
	public String getState() {
		return state;
	}

	/** The key's name - never the key; null unless {@code named} or {@code master}. */
	public String getName() {
		return name;
	}

	public List<String> getScopes() {
		return scopes;
	}

	/** Scope -> why this console may not use it on this edge; only a named key's missing scopes. */
	public Map<String, String> getLacks() {
		return lacks;
	}

	/** Whether the console knows its key lacks the scope here - the one case an action is disabled. */
	public boolean lacks(String scope) {
		return lacks.containsKey(scope);
	}

	/** The reason an action needing the scope is off here, or null when it is not. */
	public String reasonFor(String scope) {
		return lacks.get(scope);
	}

	/** One line for the Edges page: what the key is and may do. */
	public String getSummary() {
		switch (state)
		{
		case NAMED:
			return "key '" + name + "': " + String.join(", ", scopes);
		case MASTER:
			return "key 'master' (front-cache.api-key): every scope";
		case LEGACY:
			return "one key, scopes unknown (the node predates management keys)";
		case OPEN:
			return "no key on the node - its management API is open";
		case REFUSED:
			return "the node refuses this console's key";
		default:
			return "not reachable";
		}
	}

	/** Every scope a list of edges' keys lacks, per edge label: what a fleet-wide form says before it is sent. */
	public static List<String> reasons(Iterable<EdgeKey> keys, String scope) {
		List<String> reasons = new ArrayList<>();
		for (EdgeKey key : keys)
			if (key.lacks(scope))
				reasons.add(key.reasonFor(scope));
		return reasons;
	}
}
