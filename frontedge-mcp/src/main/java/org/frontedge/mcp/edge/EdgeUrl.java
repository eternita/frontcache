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

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/**
 * An edge's base URL, checked. No message quotes the URL: it may carry credentials.
 *
 * @param hostAndPort {@code host:port}: two nodes on one host stay two edges, and a node keeps one name however its URL
 *                    is written
 * @param identity    what makes two spellings the same edge
 */
record EdgeUrl(String hostAndPort, String identity) {

	/** @param where what the message calls the entry */
	static EdgeUrl of(String url, String where) {
		URI uri;
		try {
			uri = new URI(url);
		} catch (URISyntaxException e) {
			throw new IllegalArgumentException(where + " is not a URL");   // the cause would quote it
		}
		boolean https = "https".equalsIgnoreCase(uri.getScheme());
		if (!https && !"http".equalsIgnoreCase(uri.getScheme()) || null == uri.getHost())
			throw new IllegalArgumentException(where + " is not an http or https URL with a host");
		if (null != uri.getRawUserInfo())
			throw new IllegalArgumentException(where + " carries credentials - a node takes a management key instead");
		if (null != uri.getRawQuery() || null != uri.getRawFragment())
			throw new IllegalArgumentException(where + " has a query or a fragment - give the node's base URL");

		int port = -1 != uri.getPort() ? uri.getPort() : https ? 443 : 80;
		String hostAndPort = uri.getHost().toLowerCase(Locale.ROOT) + ":" + port;
		return new EdgeUrl(hostAndPort, hostAndPort + uri.getRawPath().replaceFirst("/+$", ""));
	}
}
