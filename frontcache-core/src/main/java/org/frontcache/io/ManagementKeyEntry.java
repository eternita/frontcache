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
 * One management key as {@code get-management-keys} reports it (2.17.0): its name, scopes, ends, last use and an
 * 8-hex fingerprint of its hash - never the key or the hash. Times are epoch milliseconds, 0 for never since start.
 * A plain bean: the console's JSPs read it through EL, which does not read record accessors.
 */
public class ManagementKeyEntry {

	private String name;
	private List<String> scopes = new ArrayList<>();
	private boolean master;
	private String fingerprint;
	private String expires;
	private boolean expired;
	private boolean previous;
	private String previousUntil;
	private boolean previousEnded;
	private String previousFingerprint;
	private long lastUsed;
	private long previousLastUsed;
	private String lastAddress;

	public String getName() {
		return name;
	}

	public void setName(String name) {
		this.name = name;
	}

	public List<String> getScopes() {
		return scopes;
	}

	public void setScopes(List<String> scopes) {
		this.scopes = (null == scopes) ? new ArrayList<>() : new ArrayList<>(scopes);
	}

	/** Whether this is front-cache.api-key. */
	public boolean isMaster() {
		return master;
	}

	public void setMaster(boolean master) {
		this.master = master;
	}

	/** Eight hex digits of the SHA-256 of the key's hash; null for master (whose value may be guessable). */
	public String getFingerprint() {
		return fingerprint;
	}

	public void setFingerprint(String fingerprint) {
		this.fingerprint = fingerprint;
	}

	/** The last day (yyyy-mm-dd, UTC) the key is accepted; null when it does not expire. */
	public String getExpires() {
		return expires;
	}

	public void setExpires(String expires) {
		this.expires = expires;
	}

	public boolean isExpired() {
		return expired;
	}

	public void setExpired(boolean expired) {
		this.expired = expired;
	}

	/** Whether a previous secret is configured (front-cache.api-key.previous for master). */
	public boolean isPrevious() {
		return previous;
	}

	public void setPrevious(boolean previous) {
		this.previous = previous;
	}

	/** The last day the previous secret is accepted; null for master's, which ends at a restart without it. */
	public String getPreviousUntil() {
		return previousUntil;
	}

	public void setPreviousUntil(String previousUntil) {
		this.previousUntil = previousUntil;
	}

	/** A previous secret past its until - the line to clean up. */
	public boolean isPreviousEnded() {
		return previousEnded;
	}

	public void setPreviousEnded(boolean previousEnded) {
		this.previousEnded = previousEnded;
	}

	public String getPreviousFingerprint() {
		return previousFingerprint;
	}

	public void setPreviousFingerprint(String previousFingerprint) {
		this.previousFingerprint = previousFingerprint;
	}

	public long getLastUsed() {
		return lastUsed;
	}

	public void setLastUsed(long lastUsed) {
		this.lastUsed = lastUsed;
	}

	/** When the previous secret was last used - what a rotation waits on: 0 since start is "nobody still sends it". */
	public long getPreviousLastUsed() {
		return previousLastUsed;
	}

	public void setPreviousLastUsed(long previousLastUsed) {
		this.previousLastUsed = previousLastUsed;
	}

	/** The address of the key's last caller, as the node resolves it. */
	public String getLastAddress() {
		return lastAddress;
	}

	public void setLastAddress(String lastAddress) {
		this.lastAddress = lastAddress;
	}
}
