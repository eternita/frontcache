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
package org.frontcache.wrapper;

import jakarta.servlet.http.HttpServletResponse;

public interface FrontCacheHttpResponseWrapper extends HttpServletResponse {

	public String getContentString();

	/**
	 * @return the status the application behind the filter answered with {@code sendError} - or the container, for a path
	 *         nothing serves - or 0 when it did not. The container writes that answer (its error page) after the chain
	 *         returns, and the response is closed to everything else: Frontcache must write nothing over it (2.16.0)
	 */
	public default int getErrorSent() {
		return 0;
	}


}
