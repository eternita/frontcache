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

/**
 * A valid management key refused for want of a scope (2.17.0) - {@code responseStatus=ERROR}, HTTP 200 like every
 * {@code /frontcache-io} answer, with {@code denied=scope}, the key's name and the scope the call needs, and a
 * sentence naming both. The caller has just proved it holds that key, so naming it tells it nothing new.
 *
 * An older client parses this into whatever answer it expected and reads an error with a readable description -
 * never a success.
 */
public class ScopeDeniedActionResponse extends ActionResponse {

	public ScopeDeniedActionResponse() { // for JSON mapper
		setResponseStatus(RESPONSE_STATUS_ERROR);
	}

	public ScopeDeniedActionResponse(String action, String keyName, String requiredScope) {
		setAction(action);
		setResponseStatus(RESPONSE_STATUS_ERROR);
		setDenied(DENIED_SCOPE);
		setKeyName(keyName);
		setRequiredScope(requiredScope);
		setErrorDescription(describe(keyName, requiredScope));
	}

	/** The sentence: which key, which scope it lacks. */
	public static String describe(String keyName, String requiredScope) {
		if ("master".equals(requiredScope))
			return "Management key '" + keyName + "' may not make this call: only front-cache.api-key (master) may.";
		return "Management key '" + keyName + "' does not have the '" + requiredScope + "' scope this call needs.";
	}
}
