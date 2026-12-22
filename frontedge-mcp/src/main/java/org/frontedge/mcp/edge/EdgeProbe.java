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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.frontcache.client.FrontCacheClient;
import org.frontcache.io.ActionResponse;
import org.frontcache.io.FrontcacheAction;
import org.frontcache.io.GetKeyInfoActionResponse;
import org.frontcache.io.NodeStatsActionResponse;
import org.frontcache.io.PluginStats;

/** What {@code list-edges} answers: every edge, asked at once, each with its own outcome. */
public final class EdgeProbe {

	/** A node reports its release as of 2.17.0; an older one is never given a version it did not name. */
	static final String RELEASE_UNKNOWN = "before 2.17.0";

	private EdgeProbe() {
	}

	/** The tool's structured result. */
	public static Map<String, Object> listEdges(List<Edge> edges) {
		List<Map<String, Object>> rows = new ArrayList<>();
		try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
			List<Future<Map<String, Object>>> probes = new ArrayList<>();
			for (Edge edge : edges)
				probes.add(executor.submit(() -> probe(edge)));
			for (Future<Map<String, Object>> probe : probes)
				rows.add(probe.get());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("interrupted while asking the edges");
		} catch (ExecutionException e) {
			throw new IllegalStateException("could not ask the edges", e.getCause());
		}

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("tool", "list-edges");
		result.put("complete", rows.stream().allMatch(row -> Outcome.OK.wireName().equals(row.get("outcome"))));
		result.put("edges", rows);
		return result;
	}

	private static Map<String, Object> probe(Edge edge) {
		KeyInfo keyInfo = edge.client().call(Map.of("action", FrontcacheAction.GET_KEY_INFO), KeyInfo.class);
		if (!isAnswer(keyInfo))
			return unreachable(edge);
		// any valid key may ask who it is, so a refusal here is about the key itself
		if (isError(keyInfo))
			return row(edge, Outcome.DENIED, "the node refused this server's key: wrong, expired or missing");

		Map<String, Object> key = key(keyInfo);
		NodeStatsActionResponse stats = edge.client().call(Map.of("action", FrontcacheAction.GET_NODE_STATS),
				NodeStatsActionResponse.class);
		if (!isAnswer(stats))
			return unreachable(edge);

		Map<String, Object> row;
		if (stats.isScopeDenied()) {
			row = row(edge, Outcome.SCOPE_DENIED, "key " + stats.getKeyName() + " lacks the scope "
					+ stats.getRequiredScope());
		} else if (isError(stats)) {
			row = row(edge, Outcome.DENIED, "the node refused this server's key: wrong, expired or missing");
		} else {
			row = row(edge, Outcome.OK, null);
			row.put("release", null == stats.getVersion() ? RELEASE_UNKNOWN : stats.getVersion());
			row.put("plugins", plugins(stats));
		}
		row.put("key", key);
		return row;
	}

	private static Map<String, Object> key(GetKeyInfoActionResponse info) {
		Map<String, Object> key = new LinkedHashMap<>();
		if (FrontCacheClient.isPing(info)) {
			// it knows no named keys, so what this key may do is unknown - not "everything", not "nothing"
			key.put("kind", "legacy");
		} else if (!info.isKeyed()) {
			key.put("kind", "open");
		} else {
			key.put("kind", "master".equals(info.getName()) ? "master" : "named");
			key.put("name", info.getName());
			key.put("scopes", info.getScopes());
		}
		return key;
	}

	private static List<Map<String, Object>> plugins(NodeStatsActionResponse stats) {
		List<Map<String, Object>> plugins = new ArrayList<>();
		if (null != stats.getPlugins())
			for (PluginStats plugin : stats.getPlugins()) {
				Map<String, Object> entry = new LinkedHashMap<>();
				entry.put("id", plugin.getId());
				entry.put("state", plugin.getState());
				plugins.add(entry);
			}
		return plugins;
	}

	/** JSON that names no status is some other server's. */
	private static boolean isAnswer(ActionResponse response) {
		return null != response && null != response.getResponseStatus();
	}

	private static boolean isError(ActionResponse response) {
		return !ActionResponse.RESPONSE_STATUS_OK.equals(response.getResponseStatus());
	}

	private static Map<String, Object> unreachable(Edge edge) {
		return row(edge, Outcome.UNREACHABLE,
				"no connection, no answer in time, or an answer that is not a Frontcache node's");
	}

	private static Map<String, Object> row(Edge edge, Outcome outcome, String detail) {
		Map<String, Object> row = new LinkedHashMap<>();
		row.put("edge", edge.label());
		row.put("outcome", outcome.wireName());
		if (null != detail)
			row.put("detail", detail);
		return row;
	}

	/**
	 * The response with nothing filled in before parsing. Its base starts as an OK answer to {@code get-key-info}, so any
	 * JSON object - a load balancer's {@code {}} - would parse into a node that has no key.
	 */
	static final class KeyInfo extends GetKeyInfoActionResponse {
		KeyInfo() {
			setAction(null);
			setResponseStatus(null);
		}
	}
}
