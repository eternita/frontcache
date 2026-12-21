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
package org.frontcache.management;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

import org.frontcache.core.ApiKey;
import org.frontcache.management.ScopeTable.Requirement;
import org.frontcache.plugin.host.CoreEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.servlet.http.HttpServletRequest;

/**
 * The one decision every management endpoint asks (2.17.0): {@code /frontcache-io}, {@code /fc-metrics} and the
 * dashboard stream. Who the caller is ({@link ManagementKeys}), whether their key holds what the call needs
 * ({@link ScopeTable}) - and what is recorded about it.
 *
 * <h2>What is recorded</h2>
 *
 * <ul>
 * <li>On the logger {@value #LOGGER} (so an operator can route it): a line per state-changing call ({@link #called})
 * and per refusal - key name, action, scope, outcome, peer. Reads are not logged: a console polls them every few
 * seconds. Refusals are logged at most once a minute per address.</li>
 * <li>The events {@code management.called} and {@code management.denied}, for the same two cases.</li>
 * <li>{@code frontcache_management_requests_total{key, result}} for every call: {@code key} is a keys file's name,
 * {@code master} or {@code none}; {@code result} is {@code allowed}, {@code denied-credential} or
 * {@code denied-scope}.</li>
 * </ul>
 *
 * Never a credential or a hash: a refusal names the key only once the caller proved they hold it, or - for an
 * expired key - in the node's own log.
 */
public final class ManagementGate {

	/** The management audit logger's name. */
	public static final String LOGGER = "org.frontcache.management";

	private static final Logger audit = LoggerFactory.getLogger(LOGGER);

	/** The {@code key} label of a call that authenticated as nobody. */
	public static final String NO_KEY = "none";

	public static final String ALLOWED = "allowed";
	public static final String DENIED_CREDENTIAL = "denied-credential";
	public static final String DENIED_SCOPE = "denied-scope";

	/** At most this many {@code key, result} series - {@value ManagementKeysFile#MAX_KEYS} names a file, reloads. */
	static final int MAX_SERIES = 256;

	static final long REFUSAL_LOG_MILLIS = 60_000L;

	private static final int MAX_REFUSING_ADDRESSES = 10_000;

	private static final Map<String, LongAdder> COUNTS = new ConcurrentHashMap<>();

	private static final Map<String, Long> REFUSALS_LOGGED = Collections.synchronizedMap(
			new LinkedHashMap<String, Long>(64, 0.75f, true) {
				private static final long serialVersionUID = 1L;

				@Override
				protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
					return size() > MAX_REFUSING_ADDRESSES;
				}
			});

	/** What the gate concluded. */
	public enum Outcome {
		/** The node is not keyed and the endpoint is open then - today's un-keyed node. */
		OPEN,
		ALLOWED,
		DENIED_CREDENTIAL,
		DENIED_SCOPE
	}

	/**
	 * @param grant      who the caller is; null for {@code OPEN} and a refused credential
	 * @param refusedKey a known key refused as expired - the node's log names it, the caller is never told
	 * @param peer       the caller's address
	 */
	public record Decision(Outcome outcome, KeyGrant grant, Requirement requirement, String refusedKey, String peer) {

		public boolean allowed() {
			return Outcome.OPEN == outcome || Outcome.ALLOWED == outcome;
		}

		/** The key's name for a report, {@value ManagementGate#NO_KEY} when there is none. */
		public String keyName() {
			return (null == grant) ? NO_KEY : grant.name();
		}

		/** Whether the caller holds the scope - false on an un-keyed node, where nobody holds a key. */
		public boolean has(ManagementScope scope) {
			return null != grant && grant.has(scope);
		}
	}

	private ManagementGate() {
	}

	/**
	 * @param request          the management call
	 * @param requirement      what it needs
	 * @param openWhenUnkeyed  whether an un-keyed node lets it through ({@code /frontcache-io}, {@code /fc-metrics})
	 *                         or refuses it (the dashboard stream)
	 */
	public static Decision check(HttpServletRequest request, Requirement requirement, boolean openWhenUnkeyed) {
		String peer = ApiKey.peer(request);

		if (!ApiKey.isConfigured())
		{
			if (openWhenUnkeyed)
			{
				count(NO_KEY, ALLOWED);
				return new Decision(Outcome.OPEN, null, requirement, null, peer);
			}
			return refused(new Decision(Outcome.DENIED_CREDENTIAL, null, requirement, null, peer));
		}

		ManagementKeys.Authentication authentication = ApiKey.authenticate(request);
		KeyGrant grant = authentication.grant();
		if (null == grant)
			return refused(new Decision(Outcome.DENIED_CREDENTIAL, null, requirement, authentication.refusedKey(), peer));

		if (!requirement.admits(grant))
			return refused(new Decision(Outcome.DENIED_SCOPE, grant, requirement, null, peer));

		count(grant.name(), ALLOWED);
		return new Decision(Outcome.ALLOWED, grant, requirement, null, peer);
	}

	/**
	 * A state-changing call was made: one line on {@value #LOGGER} and a {@code management.called} event.
	 *
	 * @param outcome what came of it - the response's status, e.g. {@code OK}
	 */
	public static void called(Decision decision, String action, String scope, String outcome) {
		audit.info("management call: key=" + decision.keyName() + " action=" + action + " scope=" + scope
				+ " outcome=" + outcome + " peer=" + decision.peer());
		CoreEvents.managementCalled(action, decision.keyName(), scope, decision.peer(), outcome);
	}

	private static Decision refused(Decision decision) {
		boolean scope = Outcome.DENIED_SCOPE == decision.outcome();
		String key = scope ? decision.grant().name() : (null == decision.refusedKey() ? NO_KEY : decision.refusedKey());
		count(key, scope ? DENIED_SCOPE : DENIED_CREDENTIAL);

		String reason = scope ? "scope" : (null == decision.refusedKey() ? "credential" : "expired");
		String action = decision.requirement().action();
		String required = decision.requirement().requiredScope();
		if (shouldLog(decision.peer()))
			audit.warn("management call refused: key=" + key + " action=" + sanitizedAction(action) + " scope=" + required
					+ " outcome=denied-" + reason + " peer=" + decision.peer());
		CoreEvents.managementDenied(sanitizedAction(action), key, required, decision.peer(), reason);
		return decision;
	}

	/** An action name the caller made up goes into a log line: one short line of plain characters. */
	public static String sanitizedAction(String action) {
		if (null == action)
			return "";
		StringBuilder clean = new StringBuilder();
		for (int i = 0; i < action.length() && clean.length() < 64; i++)
		{
			char c = action.charAt(i);
			clean.append((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-'
					|| c == '_' || c == '.' || c == ':' ? c : '_');
		}
		return clean.toString();
	}

	private static boolean shouldLog(String peer) {
		String address = (null == peer) ? "" : peer;
		long now = System.currentTimeMillis();
		synchronized (REFUSALS_LOGGED) {
			Long last = REFUSALS_LOGGED.get(address);
			if (null != last && now - last < REFUSAL_LOG_MILLIS)
				return false;
			REFUSALS_LOGGED.put(address, now);
			return true;
		}
	}

	// ---- the meter -------------------------------------------------------------------------------------------

	private static void count(String key, String result) {
		String series = key + '\u0000' + result;
		LongAdder adder = COUNTS.get(series);
		if (null == adder)
		{
			if (COUNTS.size() >= MAX_SERIES)
				return;
			adder = COUNTS.computeIfAbsent(series, s -> new LongAdder());
		}
		adder.increment();
	}

	/** Every {@code key, result} counted so far, as {@code key \0 result}. */
	public static Set<String> series() {
		return Collections.unmodifiableSet(COUNTS.keySet());
	}

	/** @return the calls counted for {@code key \0 result} since start */
	public static long count(String series) {
		LongAdder adder = COUNTS.get(series);
		return (null == adder) ? 0L : adder.sum();
	}

	/** for tests */
	public static void reset() {
		COUNTS.clear();
		REFUSALS_LOGGED.clear();
	}
}
