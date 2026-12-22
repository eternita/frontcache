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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

import org.frontcache.io.FrontcacheAction;
import org.frontcache.management.ManagementScope;
import org.frontcache.management.ScopeTable;
import org.frontedge.mcp.catalog.ToolCatalog;
import org.frontedge.mcp.catalog.ToolDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

/** The configured edges, asked together, each answering for itself: a result never merges two nodes' numbers. */
public final class Fleet {

	/** The answers one result may hold, in bytes of JSON. A client cuts a longer one without saying where. */
	static final int MAX_ANSWERS = 256 * 1024;

	/** How long what an edge said about its key is believed. */
	private static final long FACTS_NANOS = 60_000_000_000L;

	private static final String ANSWER = "answer";

	/** On the row of an edge that answered and whose answer is not in the result. */
	private static final String LEFT_OUT = "leftOut";

	private static final Logger logger = LoggerFactory.getLogger(Fleet.class);
	private static final ObjectMapper JSON = new ObjectMapper();

	/** What a tool asks one edge, knowing what the edge said about itself. */
	interface Question {
		EdgeCall ask(Edge edge, EdgeFacts facts);
	}

	/** @param facts null when the edge said nothing about itself */
	record Asked(EdgeCall call, EdgeFacts facts) {

		String release() {
			return null == facts ? null : facts.release();
		}
	}

	private record Known(EdgeFacts facts, long since) {
	}

	/** @param facts what is known of the edge - null when it did not say; its release is null for a key that may not read */
	private record Probe(EdgeCall call, EdgeFacts facts) {
	}

	private final List<Edge> edges;
	private final Settings settings;
	private final Map<String, Known> known = new ConcurrentHashMap<>();

	/** One change at a time on an edge: the second would be made to a file the first is still replacing. */
	private final Map<String, Lock> changing = new ConcurrentHashMap<>();

	public Fleet(Settings settings) {
		edges = settings.edges();
		this.settings = settings;
	}

	/**
	 * @param label an edge's label, or {@code all} where the tool takes it
	 * @throws IllegalArgumentException for a label that is none of ours: nothing is sent anywhere a caller names
	 */
	List<Edge> named(String label, boolean allAllowed) {
		if (ToolCatalog.ALL_EDGES.equals(label)) {
			if (allAllowed)
				return edges;
			throw new IllegalArgumentException("this tool takes one edge per call: " + labels());
		}
		for (Edge edge : edges)
			if (edge.label().equals(label))
				return List.of(edge);
		throw new IllegalArgumentException("no edge has that label; this server's edges: " + labels());
	}

	private String labels() {
		return String.join(", ", edges.stream().map(Edge::label).toList());
	}

	/** {@code list-edges}: every edge asked now, whatever is remembered of it. */
	Map<String, Object> listEdges() {
		List<Map<String, Object>> rows = together(edges, edge -> {
			Probe probe = probe(edge);
			Map<String, Object> row = row(edge, probe.call(), probe.facts());
			EdgeFacts facts = probe.facts();
			if (null != facts) {
				row.put("key", facts.key());
				row.put("enforcedBy", facts.enforcedByNode(settings.changes()) ? "node" : "server");
				if (!settings.changes().isEmpty())
					row.put("mayChange", mayChange(facts));
				row.put("plugins", facts.plugins());
				String refusal = refusal(facts);
				if (null != refusal)
					row.put("notCalled", refusal);
			}
			return row;
		});
		Map<String, Object> result = envelope(ToolCatalog.LIST_EDGES, rows);
		result.put("mode", settings.changes().isEmpty() ? "read-only" : "changes allowed");
		result.put("allow", settings.allow().stream().sorted().toList());
		return result;
	}

	/** The switches that are on and that this edge's key is not known to lack. */
	private List<String> mayChange(EdgeFacts facts) {
		return settings.changes().stream().map(ManagementScope::of)
				// a key with cache may invalidate as well, which is the table's to say
				.filter(scope -> facts.may(ManagementScope.INVALIDATE == scope
						? ScopeTable.required(FrontcacheAction.INVALIDATE, null, false)
						: new ScopeTable.Requirement(null, Set.of(scope), false, true)))
				.map(ManagementScope::id).toList();
	}

	/** Asks each edge, at once, and puts the answers side by side. */
	Map<String, Object> ask(ToolDefinition tool, List<Edge> asked, Question question) {
		return envelope(tool, together(asked, edge -> {
			// a key for the scrape alone may not read the node's stats, which is what a probe asks
			return answered(edge, ask(edge, ToolCatalog.GET_METRICS == tool, question));
		}));
	}

	private static Map<String, Object> answered(Edge edge, Asked asked) {
		EdgeCall answer = asked.call();
		Map<String, Object> row = row(edge, answer, asked.facts());
		if (null != answer.baseHash())
			row.put("baseHash", answer.baseHash());
		if (null != answer.answer())
			row.put(ANSWER, answer.answer());
		else if (Outcome.OK == answer.outcome())
			row.put(LEFT_OUT, true);
		return row;
	}

	/**
	 * Changes one edge after the other, never two at once, each asked about its key first - now, not as remembered.
	 * A configuration that silenced one node is not put on the next.
	 *
	 * @param needed what the node will ask of the key; also what must be allowed here
	 */
	Map<String, Object> change(ToolDefinition tool, List<Edge> asked, ScopeTable.Requirement needed, Question change) {
		if (!settings.allows(needed))
			return notSent(tool, asked, "this needs " + scopes(needed) + " allowed, which this server was started without");

		List<Map<String, Object>> rows = new ArrayList<>();
		String silenced = null;
		for (Edge edge : asked) {
			if (null != silenced) {
				rows.add(row(edge, EdgeCall.notSent(silenced + " did not answer this change: not repeated here until somebody"
						+ " has looked at it"), null));
				continue;
			}
			Lock lock = changing.computeIfAbsent(edge.label(), label -> new ReentrantLock());
			lock.lock();
			try {
				Probe probe = probe(edge);
				EdgeFacts facts = probe.facts();
				// a key that may change the node need not be one that may read it
				if (Outcome.OK != probe.call().outcome() && Outcome.SCOPE_DENIED != probe.call().outcome() || null == facts) {
					rows.add(row(edge, probe.call(), facts));
					continue;
				}
				EdgeCall made = facts.may(needed) ? change.ask(edge, facts)
						: EdgeCall.notSent("key " + facts.keyName() + " lacks " + scopes(needed) + ": the node would refuse it");
				logger.info("{}: {}: {}", edge.label(), needed.action(), made.outcome().wireName());
				known.remove(edge.label());
				if (Outcome.UNREACHABLE == made.outcome() && needed.anyOf().contains(ManagementScope.CONFIG))
					silenced = edge.label();
				rows.add(answered(edge, new Asked(made, facts)));
			} finally {
				lock.unlock();
			}
		}
		return envelope(tool, rows);
	}

	private static String scopes(ScopeTable.Requirement needed) {
		return String.join(" or ", needed.anyOf().stream().map(ManagementScope::id).toList());
	}

	/** One edge, asked when what it says about this server's key allows it. */
	Asked ask(Edge edge, Question question) {
		return ask(edge, false, question);
	}

	private Asked ask(Edge edge, boolean withoutRead, Question question) {
		EdgeFacts facts = remembered(edge);
		if (null == facts) {
			Probe probe = probe(edge);
			Outcome outcome = probe.call().outcome();
			if (Outcome.OK != outcome && !(withoutRead && Outcome.SCOPE_DENIED == outcome))
				return new Asked(probe.call(), probe.facts());
			facts = probe.facts();
		}
		String refusal = refusal(facts);
		EdgeCall answer = null != refusal ? EdgeCall.notSent(refusal) : question.ask(edge, facts);
		if (Outcome.UNREACHABLE == answer.outcome() || Outcome.DENIED == answer.outcome()
				|| Outcome.SCOPE_DENIED == answer.outcome())
			known.remove(edge.label());   // it changed since it was asked
		return new Asked(answer, facts);
	}

	/** The answer to a tool that asks no node, for the reason given. */
	Map<String, Object> notSent(ToolDefinition tool, List<Edge> asked, String reason) {
		return envelope(tool, asked.stream().map(edge -> row(edge, EdgeCall.notSent(reason), null)).toList());
	}

	/** One line per edge whose key does not fit what is allowed here, for whoever started this server. */
	public void reportKeys() {
		together(edges, edge -> {
			Probe probe = probe(edge);
			if (null == probe.facts())
				logger.warn("{}: what the key held for it may do is not known: {}", edge.label(), probe.call().detail());
			else if (!probe.facts().enforcedByNode(settings.changes()))
				logger.warn("{}: {} by this server's code alone - {}", edge.label(),
						settings.changes().isEmpty() ? "read-only" : "kept to " + String.join(", ", settings.changes()),
						probe.facts().couldWrite(settings.changes()));
			if (null != probe.facts() && !mayChange(probe.facts()).equals(settings.changes()))
				logger.warn("{}: allowed here are {}, and key {} has only the scopes {}", edge.label(),
						String.join(", ", settings.changes()), probe.facts().keyName(), String.join(", ", probe.facts().scopes()));
			return Map.of();
		});
	}

	private String refusal(EdgeFacts facts) {
		if (!settings.requireReadKey() || facts.enforcedByNode())
			return null;
		return "require-read-key is set, and this edge would accept a change from this server: " + facts.couldWrite();
	}

	private EdgeFacts remembered(Edge edge) {
		Known last = known.get(edge.label());
		return null == last || FACTS_NANOS < System.nanoTime() - last.since() ? null : last.facts();
	}

	private Probe probe(Edge edge) {
		known.remove(edge.label());
		EdgeCall keyInfo = EdgeCall.send(edge, Map.of("action", FrontcacheAction.GET_KEY_INFO));
		// an older node answers with a ping. Any valid key may ask who it is: another refusal is about the key itself
		if (Outcome.OK != keyInfo.outcome() && Outcome.UNSUPPORTED != keyInfo.outcome())
			return new Probe(keyInfo, null);

		EdgeCall stats = EdgeCall.send(edge, Map.of("action", FrontcacheAction.GET_NODE_STATS));
		if (Outcome.UNREACHABLE == stats.outcome() || Outcome.DENIED == stats.outcome())
			return new Probe(stats, null);
		EdgeFacts facts = EdgeFacts.of(keyInfo.answer(), stats.answer());
		if (Outcome.OK == stats.outcome())
			known.put(edge.label(), new Known(facts, System.nanoTime()));
		return new Probe(stats, facts);
	}

	private static Map<String, Object> row(Edge edge, EdgeCall call, EdgeFacts facts) {
		Map<String, Object> row = new LinkedHashMap<>();
		row.put("edge", edge.label());
		if (null != facts && null != facts.release())
			row.put("release", facts.release());
		row.put("outcome", call.outcome().wireName());
		if (null != call.detail())
			row.put("detail", call.detail());
		return row;
	}

	private static Map<String, Object> envelope(ToolDefinition tool, List<Map<String, Object>> rows) {
		int left = MAX_ANSWERS;
		for (Map<String, Object> row : rows) {
			if (!row.containsKey(ANSWER))
				continue;
			int size = size(row.get(ANSWER));
			if (size <= left) {
				left -= size;
				continue;
			}
			// left out whole: half a rules file reads as a rules file
			row.remove(ANSWER);
			row.merge("detail", "answered, and left out here: " + size / 1024 + " KiB, where a result holds "
					+ MAX_ANSWERS / 1024 + " KiB - " + (size <= MAX_ANSWERS ? "ask this edge alone"
							: "it has to be read on the node"), (why, leftOut) -> why + "; " + leftOut);
			row.put(LEFT_OUT, true);
		}
		boolean truncated = rows.stream().anyMatch(row -> row.containsKey(LEFT_OUT));

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("tool", tool.name());
		result.put("complete", !truncated
				&& rows.stream().allMatch(row -> Outcome.OK.wireName().equals(row.get("outcome"))));
		result.put("edges", rows);
		result.put("visitorWritten", tool.visitorWritten());
		result.put("truncated", truncated);
		return result;
	}

	static int size(Object answer) {
		try {
			return JSON.writeValueAsBytes(answer).length;
		} catch (JsonProcessingException e) {
			throw new IllegalStateException("could not write an answer", e);
		}
	}

	/** In the edges' order. A slow or dead edge delays the others by nothing but its own timeout. */
	private static List<Map<String, Object>> together(List<Edge> asked, Function<Edge, Map<String, Object>> question) {
		List<Map<String, Object>> rows = new ArrayList<>();
		try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
			List<Future<Map<String, Object>>> answers = new ArrayList<>();
			for (Edge edge : asked)
				answers.add(executor.submit(() -> question.apply(edge)));
			for (Future<Map<String, Object>> answer : answers)
				rows.add(answer.get());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("interrupted while asking the edges");
		} catch (ExecutionException e) {
			throw new IllegalStateException("could not ask the edges", e.getCause());
		}
		return rows;
	}
}
