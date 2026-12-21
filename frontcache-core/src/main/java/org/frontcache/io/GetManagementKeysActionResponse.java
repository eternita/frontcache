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
 * {@code get-management-keys} (2.17.0, {@code read}): every key in force - {@code master} first when set - and the
 * keys file's state: {@code absent}, {@code loaded}, or {@code refused} with the reasons (the keys loaded before stay
 * in force, and {@code loadedAt} / {@code sha256} are theirs). Never a key or a hash.
 */
public class GetManagementKeysActionResponse extends ActionResponse {

	private boolean keyed;
	private List<ManagementKeyEntry> keys = new ArrayList<>();
	private String fileState;
	private long loadedAt;
	private String sha256;
	private List<String> errors = new ArrayList<>();
	private long refusedAt;

	public GetManagementKeysActionResponse() { // for JSON mapper
		setAction(FrontcacheAction.GET_MANAGEMENT_KEYS);
		setResponseStatus(RESPONSE_STATUS_OK);
	}

	/** Whether the node is keyed: front-cache.api-key is set, or the keys file exists. */
	public boolean isKeyed() {
		return keyed;
	}

	public void setKeyed(boolean keyed) {
		this.keyed = keyed;
	}

	public List<ManagementKeyEntry> getKeys() {
		return keys;
	}

	public void setKeys(List<ManagementKeyEntry> keys) {
		this.keys = (null == keys) ? new ArrayList<>() : new ArrayList<>(keys);
	}

	/** {@code absent}, {@code loaded} or {@code refused}. */
	public String getFileState() {
		return fileState;
	}

	public void setFileState(String fileState) {
		this.fileState = fileState;
	}

	/** When the keys in force were read, epoch ms; 0 when none was. */
	public long getLoadedAt() {
		return loadedAt;
	}

	public void setLoadedAt(long loadedAt) {
		this.loadedAt = loadedAt;
	}

	/** The SHA-256 of the file the keys in force were read from - two nodes' files compare by it. */
	public String getSha256() {
		return sha256;
	}

	public void setSha256(String sha256) {
		this.sha256 = sha256;
	}

	/** Why the last read was refused; empty when it was not. */
	public List<String> getErrors() {
		return errors;
	}

	public void setErrors(List<String> errors) {
		this.errors = (null == errors) ? new ArrayList<>() : new ArrayList<>(errors);
	}

	public long getRefusedAt() {
		return refusedAt;
	}

	public void setRefusedAt(long refusedAt) {
		this.refusedAt = refusedAt;
	}
}
