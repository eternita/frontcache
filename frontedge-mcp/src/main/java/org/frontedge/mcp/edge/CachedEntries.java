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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.frontcache.cache.CacheProcessor;
import org.frontcache.client.CachedKeysPage;
import org.frontcache.io.FrontcacheAction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * What is in an edge's cache: its keys, a page at a time, and what is stored under one. Unless {@code content} is allowed
 * the keys' query values are masked and no body is shown - a stored page is whatever the origin marked cacheable, which
 * on a misconfigured origin is somebody's account page.
 */
final class CachedEntries {

	/** One page of keys stays well under what a result may hold; the rest is on the next page. */
	private static final int MAX_KEYS_CHARS = 160 * 1024;

	/** The part of a key that is shown; a key is a URL a visitor wrote. */
	private static final int MAX_KEY_CHARS = 512;

	private static final int MAX_BODY_CHARS = 64 * 1024;

	/** Listed keys remembered by what was shown of them. */
	private static final int MAX_LISTED = 5000;

	private static final String AMBIGUOUS = "";

	/** The fields of an entry that are passed on. Named one by one: a newer node's new field may hold the body. */
	private static final List<String> PASSED_ON = List.of("statusCode", "cacheLevel", "refreshType", "tags");

	private static final Pattern QUERY_VALUE = Pattern.compile("([?&;][^=&;\\s\"'<>]*=)[^&;\\s\"'<>,]+");

	private final boolean content;
	private final KeyCursors cursors = new KeyCursors();

	private final Map<String, String> listed = new LinkedHashMap<>() {
		private static final long serialVersionUID = 1L;

		@Override
		protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
			return MAX_LISTED < size();
		}
	};

	CachedEntries(boolean content) {
		this.content = content;
	}

	/** @param cursor the {@code next} of the page before, or null */
	EdgeCall page(Edge edge, String prefix, String cursor, int limit) {
		String after = null;
		if (null != cursor) {
			after = cursors.key(edge.label(), cursor);
			if (null == after)
				return EdgeCall.notSent("after is no `next` this server gave out for this edge, or is too old:"
						+ " start again without it");
		}
		return EdgeCall.keys(edge, prefix, after, limit, page -> keys(edge, page));
	}

	private ObjectNode keys(Edge edge, CachedKeysPage page) {
		ObjectNode answer = JsonNodeFactory.instance.objectNode();
		ArrayNode keys = answer.putArray("keys");
		int chars = 0;
		String last = null;
		for (String key : page.getKeys()) {
			String shown = shown(key);
			chars += shown.length();
			if (null != last && MAX_KEYS_CHARS < chars)
				break;
			keys.add(shown);
			if (!shown.equals(key))
				remember(edge, shown, key);
			last = key;
		}
		boolean more = page.isMore() || keys.size() < page.getKeys().size();
		answer.put("count", keys.size());
		answer.put("more", more);
		if (more && null != last)
			answer.put("next", cursors.remember(edge.label(), last));
		return answer;
	}

	private String shown(String key) {
		String shown = content ? key : CacheKeys.masked(key);
		return MAX_KEY_CHARS < shown.length() ? shown.substring(0, MAX_KEY_CHARS) + "…" : shown;
	}

	private synchronized void remember(Edge edge, String shown, String key) {
		listed.merge(edge.label() + "\n" + shown, key, (one, other) -> one.equals(other) ? one : AMBIGUOUS);
	}

	/** @param key as listed or whole */
	EdgeCall entry(Edge edge, String key) {
		return withWhole(edge, key, whole -> {
			EdgeCall call = EdgeCall.send(edge, Map.of("action", FrontcacheAction.GET_FROM_CACHE, "key", whole));
			return null == call.answer() ? call : EdgeCall.ok(entry(key, call.answer().path("value")));
		});
	}

	/** Calls with the key a shortened one stands for on this edge, or says why it stands for none. */
	EdgeCall withWhole(Edge edge, String key, Function<String, EdgeCall> call) {
		String whole = key;
		if (key.contains("…")) {
			synchronized (this) {
				whole = listed.get(edge.label() + "\n" + key);
			}
			if (null == whole)
				return EdgeCall.notSent("the key is shortened with …, and was not listed for this edge lately:"
						+ " list it again with get-cached-keys, or give the whole key");
			if (AMBIGUOUS.equals(whole))
				return EdgeCall.notSent("several listed keys look like this one, they differ in a masked value:"
						+ " give the whole key");
		}
		return call.apply(whole);
	}

	private ObjectNode entry(String key, JsonNode stored) {
		ObjectNode answer = JsonNodeFactory.instance.objectNode();
		answer.put("key", shown(key));
		answer.put("cached", stored.isObject());
		if (!stored.isObject())
			return answer;

		for (String field : PASSED_ON)
			if (stored.hasNonNull(field))
				answer.set(field, stored.get(field));
		ObjectNode expires = answer.putObject("expires");
		stored.path("expireTimeMap").properties().forEach(entry -> expires.put(entry.getKey(), expiry(entry.getValue().asLong())));

		String contentType = "";
		boolean encoded = false;
		ObjectNode headers = answer.putObject("headers");
		for (Map.Entry<String, JsonNode> header : stored.path("headers").properties()) {
			ArrayNode values = headers.putArray(header.getKey());
			header.getValue().forEach(value -> values.add(header(header.getKey(), value.asText())));
			if ("content-type".equalsIgnoreCase(header.getKey()))
				contentType = header.getValue().path(0).asText().toLowerCase(Locale.ROOT);
			encoded |= "content-encoding".equalsIgnoreCase(header.getKey());
		}

		byte[] body = Base64.getDecoder().decode(stored.path("content").asText(""));
		answer.put("contentLength", body.length);
		answer.put("contentSha256", sha256(body));
		if (content && !encoded && isText(contentType)) {
			String text = new String(body, StandardCharsets.UTF_8);
			answer.put("content", text.length() <= MAX_BODY_CHARS ? text : text.substring(0, MAX_BODY_CHARS));
			answer.put("contentTruncated", MAX_BODY_CHARS < text.length());
		}
		return answer;
	}

	private static String expiry(long time) {
		if (CacheProcessor.CACHE_FOREVER == time)
			return "never";
		return CacheProcessor.NO_CACHE == time ? "not cached for this type" : Instant.ofEpochMilli(time).toString();
	}

	/** A stored header can carry what a body would: a session's cookie, a redirect with a token in its query. */
	private String header(String name, String value) {
		if (content)
			return value;
		if (name.toLowerCase(Locale.ROOT).startsWith("set-cookie"))
			return value.replaceFirst("=.*", "=…");
		return -1 == value.indexOf('?') ? value : QUERY_VALUE.matcher(value).replaceAll("$1…");
	}

	private static boolean isText(String contentType) {
		return contentType.startsWith("text/") || contentType.contains("json") || contentType.contains("xml")
				|| contentType.contains("javascript");
	}

	private static String sha256(byte[] body) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 is required of every JDK", e);
		}
	}
}
