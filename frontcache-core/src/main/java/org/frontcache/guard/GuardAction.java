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
package org.frontcache.guard;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.concurrent.ThreadLocalRandom;

import jakarta.servlet.http.HttpServletRequest;

import org.frontcache.core.RequestContext;

/**
 * What a matching guard rule does with the request: reject it, redirect it, explicitly let it
 * through (an exemption placed above a broader rule), or challenge it - send the visitor to a
 * challenge provider's page under {@code /fc-x/<plugin>/}, which is a redirect that knows which
 * provider it needs (see {@link #challenge}).
 *
 * A reject or a redirect may be held before it is sent - {@code delay:<d> => <answer>} (2.15.0, {@link #withDelay}).
 * The delay does not change the action's type: it is still a reject or a redirect, answered later. Whether a request
 * is actually held is the engine's decision ({@code GuardHold}): never an include, never past a bound.
 *
 * {@code delay:<d>} alone is the slow lane ({@link #delay}, type {@link Type#DELAY}): the request is held and then
 * served as usual. It answers nothing, so it is not terminal - evaluation goes on past it, as past a dry run.
 */
public class GuardAction {

	public enum Type {
		REJECT, REDIRECT, ALLOW, CHALLENGE,
		/** {@code delay:<d>} alone - held, then served; never terminal */
		DELAY
	}

	/** disposition written to the failed-requests log (the is_cached column) */
	public static final String DISPOSITION_REJECTED = "rejected";
	public static final String DISPOSITION_REDIRECTED = "redirected";
	public static final String DISPOSITION_DRY_RUN = "dry-run";
	public static final String DISPOSITION_CHALLENGED = "challenged";
	/** the slow lane's: the request log's guard column ({@code slowed:delayed}); the request itself is served */
	public static final String DISPOSITION_DELAYED = "delayed";

	private static final GuardAction ALLOW = new GuardAction(Type.ALLOW, 0, null, null, null, null, 0, 0);

	/** The longest a request may be held, so the answer arrives under every timeout in front of a node (30 s). */
	public static final long MAX_DELAY_MILLIS = 20_000L;

	private final Type type;
	private final int status;
	private final String body;    // REJECT only
	private final String target;  // REDIRECT only - may contain ${...} placeholders
	private final String provider;            // CHALLENGE only
	private final GuardAction otherwise;      // CHALLENGE only, may be null: what to do when the provider is absent
	private final long delayMinMillis;        // REJECT / REDIRECT only: 0 - answered at once
	private final long delayMaxMillis;

	private GuardAction(Type type, int status, String body, String target, String provider, GuardAction otherwise,
			long delayMinMillis, long delayMaxMillis) {
		this.type = type;
		this.status = status;
		this.body = body;
		this.target = target;
		this.provider = provider;
		this.otherwise = otherwise;
		this.delayMinMillis = delayMinMillis;
		this.delayMaxMillis = delayMaxMillis;
	}

	public static GuardAction reject(int status, String body) {
		return new GuardAction(Type.REJECT, status, body, null, null, null, 0, 0);
	}

	public static GuardAction redirect(int status, String target) {
		return new GuardAction(Type.REDIRECT, status, null, target, null, null, 0, 0);
	}

	/**
	 * {@code delay:<min>[..<max>]} alone, the slow lane: the request is held for a time picked uniformly in
	 * {@code [min, max]}, then served from cache or origin as usual.
	 *
	 * @throws IllegalArgumentException for a range outside {@code 0 < min <= max <= 20 s}
	 */
	public static GuardAction delay(long minMillis, long maxMillis) {
		checkDelay(minMillis, maxMillis);
		return new GuardAction(Type.DELAY, 0, null, null, null, null, minMillis, maxMillis);
	}

	private static void checkDelay(long minMillis, long maxMillis) {
		if (0 >= minMillis || minMillis > maxMillis || MAX_DELAY_MILLIS < maxMillis)
			throw new IllegalArgumentException("a delay is 0 < min <= max <= " + MAX_DELAY_MILLIS + " ms, got "
					+ minMillis + ".." + maxMillis);
	}

	/**
	 * {@code delay:<min>[..<max>] => <this>}: the same answer, held for a time picked uniformly in {@code [min, max]}
	 * per request. A reject or a redirect only - a challenge is sent to a person too, and an exemption has nothing to
	 * hold; the parser refuses both, and so does this.
	 *
	 * @throws IllegalArgumentException for another action, or a range outside {@code 0 < min <= max <= 20 s}
	 */
	public GuardAction withDelay(long minMillis, long maxMillis) {
		if (Type.REJECT != type && Type.REDIRECT != type)
			throw new IllegalArgumentException("only a reject or a redirect may be held, not " + this);
		checkDelay(minMillis, maxMillis);
		return new GuardAction(type, status, body, target, provider, otherwise, minMillis, maxMillis);
	}

	/**
	 * {@code challenge <provider> [else <reject|redirect>]}: a {@code 302} to the page of the plugin offering the
	 * provider - when one is started and the node can sign a pass. When either is missing, the {@code else} action
	 * if there is one, and otherwise the rule acts as a dry run: a node without the plugin serves every request as
	 * it would without the rule, and says so. See GuardRuleEngine for the rest of what it knows that a redirect does
	 * not (never a non-GET, never an include, never the provider's own path, never a visitor holding a pass).
	 *
	 * @param otherwise a reject or redirect action, or null
	 */
	public static GuardAction challenge(String provider, GuardAction otherwise) {
		return new GuardAction(Type.CHALLENGE, 302, null, null, provider, otherwise, 0, 0);
	}

	public static GuardAction allow() {
		return ALLOW;
	}

	public Type getType() {
		return type;
	}

	public int getStatus() {
		return status;
	}

	public String getBody() {
		return body;
	}

	/**
	 * @return redirect target as configured, placeholders NOT expanded
	 */
	public String getTarget() {
		return target;
	}

	/** @return the challenge provider, or null for any other action */
	public String getProvider() {
		return provider;
	}

	/** @return a challenge's {@code else} action, or null */
	public GuardAction getOtherwise() {
		return otherwise;
	}

	/** @return true when the request is held - its answer ({@code delay:<d> => ...}), or the request itself before it is served ({@code delay:<d>}) */
	public boolean hasDelay() {
		return 0 < delayMaxMillis;
	}

	/** @return the shortest hold, in milliseconds; 0 without a delay */
	public long getDelayMinMillis() {
		return delayMinMillis;
	}

	/** @return the longest hold, in milliseconds; 0 without a delay */
	public long getDelayMaxMillis() {
		return delayMaxMillis;
	}

	/**
	 * @return this request's hold, picked uniformly in {@code [min, max]} - a fixed hold is a fingerprint, and lets a
	 *         client set its timeout just past it; 0 without a delay
	 */
	public long pickDelayMillis() {
		if (delayMinMillis >= delayMaxMillis)
			return delayMaxMillis;
		return ThreadLocalRandom.current().nextLong(delayMinMillis, delayMaxMillis + 1);
	}

	/**
	 * @return the disposition string for the log line, or null for ALLOW (not logged)
	 */
	public String getDisposition() {
		switch (type)
		{
		case REJECT:
			return DISPOSITION_REJECTED;
		case REDIRECT:
			return DISPOSITION_REDIRECTED;
		case CHALLENGE:
			return DISPOSITION_CHALLENGED;
		case DELAY:
			return DISPOSITION_DELAYED;
		default:
			return null;
		}
	}

	/**
	 * Expands ${uri} / ${query} / ${url} / ${url:enc} / ${host} in the redirect target.
	 *
	 * @param context current request
	 * @return target ready for the Location header
	 */
	public String resolveTarget(RequestContext context)
	{
		if (null == target || -1 == target.indexOf("${"))
			return target;

		String url = requestURL(context);
		String resolved = target;
		resolved = replace(resolved, "${url:enc}", urlEncode(url));
		resolved = replace(resolved, "${url}", url);
		resolved = replace(resolved, "${uri}", nullToEmpty(context.getRequestURI()));
		resolved = replace(resolved, "${query}", nullToEmpty(context.getRequestQueryString()));
		resolved = replace(resolved, "${host}", publicHost(context));
		return resolved;
	}

	/**
	 * The hostname to PUT IN a URL we hand to a client - the site's public name
	 * (front-cache.default-domain), not the Host this particular request arrived under.
	 *
	 * The two are different questions and conflating them was the bug fixed in 2.9.0: a node is reachable
	 * under the CDN's name, an internal alias, its own hostname and a bare IP, and every one of those used
	 * to end up in a browser's address bar via ${url}. Predicates (host~, host:ip) still read
	 * getFrontCacheHost(), because they ask the opposite question - what actually arrived.
	 *
	 * Falls back to the arriving host when the node names no public host, which is what a default
	 * FRONTCACHE_HOME does. Never emits FCConfig.DEFAULT_DOMAIN - see
	 * FrontCacheEngine.getPublicDomain().
	 */
	private static String publicHost(RequestContext context)
	{
		String publicHost = context.getPublicHost();
		if (null != publicHost && 0 < publicHost.length())
			return publicHost;

		return nullToEmpty(context.getFrontCacheHost());
	}

	/**
	 * Full request URL, as the client would have to type it to get back here. Built here rather than
	 * taken from RequestContext.getCurrentRequestURL(), which FrontCacheEngine only populates later
	 * and only for cacheable requests - guards run before that.
	 *
	 * Note the two independent substitutions relative to what the socket saw: the host (see
	 * {@link #publicHost}) and the scheme. Behind a TLS-terminating proxy the connection reaching
	 * this process is plaintext, so the scheme comes from RequestContext.getPublicProtocol()
	 * (X-Forwarded-Proto from a trusted peer, or front-cache.public-scheme) and only then from the
	 * connection. On the example-site edges roughly one request in ten arrived over the plaintext leg,
	 * and each one produced an http:// return URL for an https-only site.
	 */
	public static String requestURL(RequestContext context)
	{
		String protocol = context.getPublicProtocol();
		if (null == protocol)
			protocol = context.getFrontCacheProtocol();
		if (null == protocol)
			protocol = "http";

		String configuredHost = context.getPublicHost();
		boolean isPublicHost = (null != configuredHost && 0 < configuredHost.length());
		String host = isPublicHost ? configuredHost : nullToEmpty(context.getFrontCacheHost());

		return protocol + "://" + host + port(context, protocol, isPublicHost)
				+ nullToEmpty(context.getRequestURI()) + nullToEmpty(context.getRequestQueryString());
	}

	/**
	 * The ":port" of an emitted URL, or "" for the default port of its scheme.
	 *
	 * With a public host configured this is the port the SITE is published on
	 * (front-cache.http-port / front-cache.https-port), not the port this request happened to land
	 * on - behind a proxy those differ, and the request's own port belongs to the internal leg. Only
	 * the fallback path, which is already echoing the arriving host, echoes the arriving port too.
	 */
	private static String port(RequestContext context, String protocol, boolean isPublicHost)
	{
		boolean secure = "https".equals(protocol);

		if (isPublicHost)
		{
			String configured = secure ? context.getFrontCacheHttpsPort() : context.getFrontCacheHttpPort();
			if (null == configured || 0 == configured.trim().length())
				return "";

			configured = configured.trim();
			if ((secure && "443".equals(configured)) || (!secure && "80".equals(configured)))
				return "";

			return ":" + configured;
		}

		HttpServletRequest request = context.getRequest();
		if (null == request)
			return "";

		try {
			int port = request.getServerPort();
			if ((80 == port && !secure) || (443 == port && secure))
				return "";

			return ":" + port;
		} catch (Exception e) {
			return ""; // recycled request - the URL is still useful without the port
		}
	}

	private static String replace(String value, String placeholder, String replacement)
	{
		int idx = value.indexOf(placeholder);
		if (-1 == idx)
			return value;

		StringBuilder sb = new StringBuilder();
		int from = 0;
		while (-1 < idx)
		{
			sb.append(value, from, idx).append(replacement);
			from = idx + placeholder.length();
			idx = value.indexOf(placeholder, from);
		}
		sb.append(value, from, value.length());
		return sb.toString();
	}

	private static String urlEncode(String value)
	{
		try {
			return URLEncoder.encode(value, "UTF-8");
		} catch (UnsupportedEncodingException e) {
			return value; // UTF-8 is always present
		}
	}

	private static String nullToEmpty(String value) {
		return (null != value) ? value : "";
	}

	/** {@code 500ms}, {@code 5s}, {@code 1500ms} - the parser reads every one of these back. */
	public static String formatDuration(long millis) {
		return (0 == millis % 1000) ? (millis / 1000) + "s" : millis + "ms";
	}

	@Override
	public String toString()
	{
		if (!hasDelay())
			return answerString();
		String delay = "delay:" + formatDuration(delayMinMillis)
				+ ((delayMinMillis != delayMaxMillis) ? ".." + formatDuration(delayMaxMillis) : "");
		return (Type.DELAY == type) ? delay : delay + " => " + answerString();
	}

	private String answerString()
	{
		switch (type)
		{
		case REJECT:
			return "reject:" + status;
		case REDIRECT:
			return "redirect:" + status + " " + target;
		case CHALLENGE:
			return "challenge " + provider + ((null != otherwise) ? " else " + otherwise : "");
		default:
			return "allow";
		}
	}

}
