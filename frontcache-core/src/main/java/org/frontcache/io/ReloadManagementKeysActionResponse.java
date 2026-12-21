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
 * {@code reload-management-keys} (2.17.0, {@code config}): what reading {@code conf/management-keys.conf} now did.
 * {@code applied} false with status ERROR when the file was refused - the keys loaded before stay - with every reason
 * in {@code errors}; a file that is absent is applied (no named key).
 */
public class ReloadManagementKeysActionResponse extends ActionResponse {

	private boolean applied;
	private String fileState;
	private int keys;
	private List<String> errors = new ArrayList<>();

	public ReloadManagementKeysActionResponse() { // for JSON mapper
		setAction(FrontcacheAction.RELOAD_MANAGEMENT_KEYS);
		setResponseStatus(RESPONSE_STATUS_OK);
	}

	public boolean isApplied() {
		return applied;
	}

	public void setApplied(boolean applied) {
		this.applied = applied;
	}

	/** {@code absent}, {@code loaded} or {@code refused}. */
	public String getFileState() {
		return fileState;
	}

	public void setFileState(String fileState) {
		this.fileState = fileState;
	}

	/** How many named keys are in force afterwards. */
	public int getKeys() {
		return keys;
	}

	public void setKeys(int keys) {
		this.keys = keys;
	}

	public List<String> getErrors() {
		return errors;
	}

	public void setErrors(List<String> errors) {
		this.errors = (null == errors) ? new ArrayList<>() : new ArrayList<>(errors);
	}
}
