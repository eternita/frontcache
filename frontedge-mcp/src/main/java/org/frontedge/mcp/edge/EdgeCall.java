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

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Map;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import javax.net.ssl.SSLException;

import org.apache.hc.client5.http.ConnectTimeoutException;
import org.frontcache.client.CachedKeysPage;
import org.frontcache.client.FrontCacheClient;
import org.frontcache.io.ActionResponse;
import org.frontcache.io.FrontcacheAction;
import org.frontcache.management.KeyGrant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * One call to one edge and what became of it - the only way a tool reaches a node. The client's typed methods are not
 * used: they answer null for silence and for an answer they cannot read alike, and a null shown as an empty list tells
 * an agent "nothing there".
 *
 * @param detail   why there is no answer; null when there is
 * @param answer   the node's JSON as it arrived - a typed class would drop what a newer node adds; null unless
 *                 {@code ok}, and when it was too large to be read. A change that was refused, by the node or here, may
 *                 have one that says what is wrong with it
 * @param baseHash the SHA-256 of the file the answer holds, as {@code set-config} takes it; null for any other answer
 */
record EdgeCall(Outcome outcome, String detail, ObjectNode answer, String baseHash) {

	private EdgeCall(Outcome outcome, String detail, ObjectNode answer) {
		this(outcome, detail, answer, null);
	}

	/** What a node starts its refusal of a key with (every release since 2.11.0). It has no field that says so. */
	private static final String ACCESS_DENIED = "Access denied";

	private static final String DENIED = "the node refused this server's key: wrong, expired or missing";

	static final long TIMEOUT_MILLIS = FrontCacheClient.CONNECTION_TIMEOUT;

	/** A change rebuilds something before it is answered, and one given up on is one nobody knows the end of. */
	private static final long CHANGE_TIMEOUT_MILLIS = 30_000;

	private static final String NOT_KNOWN = " - the change was sent, and whether the node made it is not known:"
			+ " look at what is there now before calling again";

	/** The longest answer read. It is held several times over while it is parsed, in a heap of 64 MB. */
	private static final int MAX_BYTES = 8 * 1024 * 1024;

	private static final Logger logger = LoggerFactory.getLogger(EdgeCall.class);
	private static final ObjectMapper JSON = new ObjectMapper();

	static EdgeCall notSent(String reason) {
		return new EdgeCall(Outcome.NOT_ALLOWED, reason, null);
	}

	static EdgeCall ok(ObjectNode answer) {
		return new EdgeCall(Outcome.OK, null, answer);
	}

	/** Not sent, and the answer says what is wrong with it. */
	static EdgeCall notSent(String reason, ObjectNode answer) {
		return new EdgeCall(Outcome.NOT_ALLOWED, reason, answer);
	}

	/** The same call with another answer - what this server adds to it, or keeps from it. */
	EdgeCall answering(UnaryOperator<ObjectNode> change) {
		return null == answer ? this : new EdgeCall(outcome, detail, change.apply(answer), baseHash);
	}

	EdgeCall withDetail(String text) {
		return new EdgeCall(outcome, text, answer, baseHash);
	}

	EdgeCall withBaseHash(String hash) {
		return new EdgeCall(outcome, detail, answer, hash);
	}

	static EdgeCall unsupported(String detail) {
		return new EdgeCall(Outcome.UNSUPPORTED, detail, null);
	}

	static EdgeCall send(Edge edge, Map<String, String> params) {
		return send(edge, params, TIMEOUT_MILLIS);
	}

	static EdgeCall send(Edge edge, Map<String, String> params, long timeoutMillis) {
		try {
			FrontCacheClient.RawAnswer raw = edge.client().callRaw(params, timeoutMillis, MAX_BYTES);
			return judge(params.get("action"), raw.httpStatus(), raw.body());
		} catch (FrontCacheClient.AnswerTooLargeException e) {
			return tooLarge();
		} catch (IOException e) {
			return silence(edge, e, timeoutMillis);
		}
	}

	/**
	 * A call that changes the node. Unlike a read's, its refusal keeps the node's answer - what is wrong with the file, what
	 * is there instead - and its silence is no "not done".
	 */
	static EdgeCall change(Edge edge, Map<String, String> params) {
		EdgeCall call;
		try {
			FrontCacheClient.RawAnswer raw = edge.client().callRaw(params, CHANGE_TIMEOUT_MILLIS, MAX_BYTES);
			call = judge(params.get("action"), raw.httpStatus(), raw.body());
			if (Outcome.REFUSED == call.outcome())
				return new EdgeCall(call.outcome(), call.detail(), object(raw.body()));
		} catch (FrontCacheClient.AnswerTooLargeException e) {
			return tooLarge();
		} catch (IOException e) {
			call = silence(edge, e, CHANGE_TIMEOUT_MILLIS);
			if (neverConnected(e))
				return call;
		}
		return Outcome.UNREACHABLE == call.outcome() ? call.withDetail(call.detail() + NOT_KNOWN) : call;
	}

	private static boolean neverConnected(IOException e) {
		return e instanceof ConnectException || e instanceof ConnectTimeoutException || e instanceof UnknownHostException;
	}

	/** The scrape - an endpoint of its own, whose refusals are HTTP statuses that something in front may answer too. */
	static EdgeCall metrics(Edge edge, Function<String, ObjectNode> reader) {
		FrontCacheClient.RawAnswer raw;
		try {
			raw = edge.client().metricsRaw(TIMEOUT_MILLIS, MAX_BYTES);
		} catch (FrontCacheClient.AnswerTooLargeException e) {
			return tooLarge();
		} catch (IOException e) {
			return silence(edge, e, TIMEOUT_MILLIS);
		}
		if (200 == raw.httpStatus() && raw.body().contains("# TYPE "))
			return ok(reader.apply(raw.body()));
		if (401 == raw.httpStatus())
			return new EdgeCall(Outcome.DENIED, DENIED, null);
		if (403 == raw.httpStatus() && raw.body().contains("Management key"))
			return new EdgeCall(Outcome.SCOPE_DENIED, "the key is valid and has neither the scope metrics nor read", null);
		if (404 == raw.httpStatus())
			return unsupported(raw.body().contains("export is not enabled")
					? "this node exports no metrics: its operator has not set front-cache.metrics.export=prometheus"
					: "there is no /fc-metrics here: an older node, or a proxy in front that does not pass it on");
		return new EdgeCall(Outcome.UNREACHABLE, notANode(raw.httpStatus()), null);
	}

	/** One page of keys - the one read whose answer is not JSON, unless it is a refusal. */
	static EdgeCall keys(Edge edge, String prefix, String after, int limit, KeysPage page) {
		try {
			return ok(page.answer(edge.client().getCachedKeysPage(prefix, after, limit)));
		} catch (CachedKeysPage.RefusedException e) {
			return judge(FrontcacheAction.GET_CACHED_KEYS, 200, e.getAnswer());
		} catch (CachedKeysPage.PagingNotSupportedException e) {
			return unsupported("this node cannot list its keys in pages, and the whole listing is not offered");
		} catch (IOException e) {
			return silence(edge, e, TIMEOUT_MILLIS);
		}
	}

	interface KeysPage {
		ObjectNode answer(CachedKeysPage page);
	}

	static EdgeCall judge(String action, int httpStatus, String body) {
		ObjectNode answer = object(body);
		String status = null == answer ? null : answer.path("responseStatus").asText(null);
		// JSON that names no status - a load balancer's {} - is some other server's
		if (null == status)
			return new EdgeCall(Outcome.UNREACHABLE, notANode(httpStatus), null);
		if (ActionResponse.DENIED_SCOPE.equals(answer.path("denied").asText()))
			return new EdgeCall(Outcome.SCOPE_DENIED, lacking(answer.path("keyName").asText("?"),
					answer.path("requiredScope").asText("?")), null);

		String description = answer.path("errorDescription").asText("");
		if (!ActionResponse.RESPONSE_STATUS_OK.equals(status)) {
			if (description.startsWith(ACCESS_DENIED))
				return new EdgeCall(Outcome.DENIED, DENIED, null);
			return new EdgeCall(Outcome.REFUSED, description.isEmpty() ? "the node gave no reason" : description, null);
		}
		// a ping parses into any answer as a success
		if (FrontcacheAction.PING.equals(answer.path("action").asText()) && !FrontcacheAction.PING.equals(action))
			return unsupported("the node does not have " + action + ": it predates it");
		return ok(answer);
	}

	private static String notANode(int httpStatus) {
		return "something answered (HTTP " + httpStatus
				+ "), and not as a Frontcache node does: a proxy, a load balancer or a wrong URL";
	}

	/** It answered, and nothing of the answer is passed on. */
	private static EdgeCall tooLarge() {
		return new EdgeCall(Outcome.OK, "answered, and left out here: over " + MAX_BYTES / 1024 / 1024
				+ " MiB, it has to be read on the node", null);
	}

	private static String lacking(String keyName, String scope) {
		return KeyGrant.MASTER.equals(scope)
				? "key " + keyName + " may not make this call, only the node's front-cache.api-key may"
				: "key " + keyName + " is valid and lacks the scope " + scope;
	}

	private static ObjectNode object(String body) {
		try {
			JsonNode json = JSON.readTree(body);
			return json instanceof ObjectNode object ? object : null;
		} catch (JsonProcessingException e) {
			return null;
		}
	}

	/** One line without a stack trace: a client may show its user this server's stderr, on every call. */
	private static EdgeCall silence(Edge edge, IOException e, long timeoutMillis) {
		logger.warn("{}: {}", edge.label(), e.toString());
		return new EdgeCall(Outcome.UNREACHABLE, reason(e, timeoutMillis), null);
	}

	/** Never the exception's own message: it holds the edge's URL, where a tool's result holds its label. */
	private static String reason(IOException e, long timeoutMillis) {
		if (e instanceof ConnectTimeoutException)
			return "no connection within " + TIMEOUT_MILLIS / 1000 + " s";
		if (e instanceof SocketTimeoutException)
			return "no answer within " + timeoutMillis / 1000 + " s";
		if (e instanceof UnknownHostException)
			return "its host name does not resolve";
		if (e instanceof ConnectException)
			return "no connection: nothing listens there, or a firewall refuses it";
		if (e instanceof SSLException)
			return "no TLS connection: a certificate or protocol problem";
		return "the connection failed or the answer broke off (" + e.getClass().getSimpleName() + ")";
	}
}
