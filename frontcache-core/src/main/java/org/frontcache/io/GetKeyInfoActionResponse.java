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
package org.frontcache.io;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code get-key-info} (2.17.0): who the caller's key is - its name and scopes, never the key. Answered to any valid
 * key.
 *
 * <p>{@code keyed} false: the node has no key at all and every call but the writes is open - {@code keyName} is null
 * and {@code scopes} empty. An older node answers this action with a ping: one key, scopes unknown - never "every
 * scope confirmed".
 */
public class GetKeyInfoActionResponse extends ActionResponse {

	private boolean keyed;
	private String name;
	private List<String> scopes = new ArrayList<>();
	private boolean viaPrevious;
	private boolean legacy;

	public GetKeyInfoActionResponse() { // for JSON mapper
		setAction(FrontcacheAction.GET_KEY_INFO);
		setResponseStatus(RESPONSE_STATUS_OK);
	}

	public boolean isKeyed() {
		return keyed;
	}

	public void setKeyed(boolean keyed) {
		this.keyed = keyed;
	}

	/** {@code master}, a keys file's name, or null on an un-keyed node. */
	public String getName() {
		return name;
	}

	public void setName(String name) {
		this.name = name;
	}

	/** The scopes as the keys file spells them; {@code master} holds {@code all}. */
	public List<String> getScopes() {
		return scopes;
	}

	public void setScopes(List<String> scopes) {
		this.scopes = (null == scopes) ? new ArrayList<>() : new ArrayList<>(scopes);
	}

	/** Whether the caller sent the key's previous secret - which ends. */
	public boolean isViaPrevious() {
		return viaPrevious;
	}

	public void setViaPrevious(boolean viaPrevious) {
		this.viaPrevious = viaPrevious;
	}

	/**
	 * Set by the client, never by a node: the node predates management keys (it answered a ping) - one key, which
	 * reaches everything that node has, scopes unknown. Never read as "every scope confirmed".
	 */
	public boolean isLegacy() {
		return legacy;
	}

	public void setLegacy(boolean legacy) {
		this.legacy = legacy;
	}

	/**
	 * Whether the key holds the scope; {@code all} holds every one. False for a legacy node's answer and an un-keyed
	 * node's - neither names scopes; ask {@link #isLegacy()} and {@link #isKeyed()} for those.
	 */
	public boolean holds(String scope) {
		return scopes.contains("all") || scopes.contains(scope);
	}
}
