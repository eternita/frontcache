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
import org.frontcache.guard.ratelimit.GuardPaceRegistry;
import org.frontcache.guard.ratelimit.PaceSchedule;
import org.frontcache.guard.ratelimit.PaceSpec;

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
 *
 * {@code pace:<n>/<window> ...} is an enforced crawl rate ({@link #pace}, type {@link Type#PACE}, 2.15.0): a request
 * within the rate is served at once, one over it waits for its turn on the client's schedule ({@link PaceSchedule}),
 * and one whose turn is past {@code max-wait} gets the {@code else} answer ({@link #getPaceElse}). It decides when, not
 * whether, so it is not terminal either, except for that refusal.
 *
 * {@code score <name> <weight>} adds the weight to the request's score {@code <name>} ({@link #score}, type
 * {@link Type#SCORE}, ideas O3): a signal, which decides nothing - a rule reading the score ({@code score:<name>>=<n>})
 * does. Never terminal, and it writes no log line and fires no event: a signal fires on a large share of normal traffic.
 *
 * {@code mark} ({@link #mark}, type {@link Type#MARK}) says "this matched" and nothing else: never terminal, it writes no
 * failed-requests line, and it fires {@code guard.matched} (disposition {@value #DISPOSITION_MARKED}) for an observing
 * plugin - an alert on a pattern nobody wants refused or logged as failed - without the rule being a dry run left on
 * for ever.
 */
public class GuardAction {

	public enum Type {
		REJECT, REDIRECT, ALLOW, CHALLENGE,
		/** {@code delay:<d>} alone - held, then served; never terminal */
		DELAY,
		/** {@code pace:<n>/<window>} - served at once, held for its turn, or refused past max-wait (its else) */
		PACE,
		/** {@code score <name> <weight>} - adds to the request's score; never terminal, never logged */
		SCORE,
		/** {@code mark} - fires {@code guard.matched} and nothing else; never terminal, no failed-requests line */
		MARK
	}

	/** disposition written to the failed-requests log (the is_cached column) */
	public static final String DISPOSITION_REJECTED = "rejected";
	public static final String DISPOSITION_REDIRECTED = "redirected";
	public static final String DISPOSITION_DRY_RUN = "dry-run";
	public static final String DISPOSITION_CHALLENGED = "challenged";
	/** the slow lane's: the request log's guard column ({@code slowed:delayed}); the request itself is served */
	public static final String DISPOSITION_DELAYED = "delayed";
	/** a pace's: a request that waited for its turn ({@code bot-pace:paced}); one served at once is not named */
	public static final String DISPOSITION_PACED = "paced";
	/** a score rule's: the request log's guard column names it only beside a rule that read its score ({@code s-dc:scored}) */
	public static final String DISPOSITION_SCORED = "scored";
	/** a mark's: its event's disposition and the request log's guard column ({@code seen:marked}) */
	public static final String DISPOSITION_MARKED = "marked";

	/** The largest weight a score rule adds or takes away. */
	public static final int MAX_SCORE_WEIGHT = 100;

	/** What a pace answers a request whose turn is past max-wait when the rule names no {@code else}. */
	public static final GuardAction PACE_DEFAULT_ELSE = reject(429, "429 Too Many Requests");

	private static final GuardAction ALLOW = new GuardAction(Type.ALLOW, 0, null, null, null, null, 0, 0, null);

	private static final GuardAction MARK = new GuardAction(Type.MARK, 0, null, null, null, null, 0, 0, null);

	/** The longest a request may be held, so the answer arrives under every timeout in front of a node (30 s). */
	public static final long MAX_DELAY_MILLIS = 20_000L;

	private final Type type;
	private final int status;
	private final String body;    // REJECT only
	private final String target;  // REDIRECT only - may contain ${...} placeholders
	private final String provider;            // CHALLENGE only
	private final GuardAction otherwise;      // CHALLENGE / PACE only, may be null: the provider is absent / past max-wait
	private final long delayMinMillis;        // REJECT / REDIRECT only: 0 - answered at once
	private final long delayMaxMillis;
	private final PaceSpec pace;              // PACE only
	private volatile PaceSchedule paceSchedule; // PACE only: bound by the engine at load; null - paces nothing
	private final String scoreName;           // SCORE only
	private final int weight;                 // SCORE only: non-zero, -MAX_SCORE_WEIGHT..MAX_SCORE_WEIGHT
	private final GuardPage page;             // REJECT only, may be null: {@code @pages/<file>} - the body is then its text fallback

	private GuardAction(Type type, int status, String body, String target, String provider, GuardAction otherwise,
			long delayMinMillis, long delayMaxMillis, PaceSpec pace) {
		this(type, status, body, target, provider, otherwise, delayMinMillis, delayMaxMillis, pace, null, 0);
	}

	private GuardAction(Type type, int status, String body, String target, String provider, GuardAction otherwise,
			long delayMinMillis, long delayMaxMillis, PaceSpec pace, String scoreName, int weight) {
		this(type, status, body, target, provider, otherwise, delayMinMillis, delayMaxMillis, pace, scoreName, weight, null);
	}

	private GuardAction(Type type, int status, String body, String target, String provider, GuardAction otherwise,
			long delayMinMillis, long delayMaxMillis, PaceSpec pace, String scoreName, int weight, GuardPage page) {
		this.page = page;
		this.scoreName = scoreName;
		this.weight = weight;
		this.type = type;
		this.status = status;
		this.body = body;
		this.target = target;
		this.provider = provider;
		this.otherwise = otherwise;
		this.delayMinMillis = delayMinMillis;
		this.delayMaxMillis = delayMaxMillis;
		this.pace = pace;
	}

	public static GuardAction reject(int status, String body) {
		return new GuardAction(Type.REJECT, status, body, null, null, null, 0, 0, null);
	}

	/**
	 * {@code reject:<status> @pages/<file>} (2.17.0): the page answers a person's request, {@code body} every other one -
	 * and every request while the page cannot be read ({@link GuardPage}).
	 */
	public static GuardAction reject(int status, String body, GuardPage page) {
		return new GuardAction(Type.REJECT, status, body, null, null, null, 0, 0, null, null, 0, page);
	}

	public static GuardAction redirect(int status, String target) {
		return new GuardAction(Type.REDIRECT, status, null, target, null, null, 0, 0, null);
	}

	/**
	 * {@code delay:<min>[..<max>]} alone, the slow lane: the request is held for a time picked uniformly in
	 * {@code [min, max]}, then served from cache or origin as usual.
	 *
	 * @throws IllegalArgumentException for a range outside {@code 0 < min <= max <= 20 s}
	 */
	public static GuardAction delay(long minMillis, long maxMillis) {
		checkDelay(minMillis, maxMillis);
		return new GuardAction(Type.DELAY, 0, null, null, null, null, minMillis, maxMillis, null);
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
		return new GuardAction(type, status, body, target, provider, otherwise, minMillis, maxMillis, null, null, 0, page);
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
		return new GuardAction(Type.CHALLENGE, 302, null, null, provider, otherwise, 0, 0, null);
	}

	/**
	 * {@code pace:<n>/<window> [burst=] [max-wait=] [bucket=] [else <reject|redirect>]}: an enforced rate, per client
	 * address. The schedule is bound later, by the engine at load ({@link #bindPaceSchedule}) - a rule parsed to be
	 * validated allocates nothing.
	 *
	 * @param spec      with its bucket resolved (the rule name unless the rule names one)
	 * @param otherwise a reject or redirect, answered at once, or null for {@link #PACE_DEFAULT_ELSE}
	 */
	public static GuardAction pace(PaceSpec spec, GuardAction otherwise) {
		if (null == spec)
			throw new IllegalArgumentException("a pace needs its spec");
		if (null != otherwise && ((Type.REJECT != otherwise.type && Type.REDIRECT != otherwise.type) || otherwise.hasDelay()))
			throw new IllegalArgumentException("a pace's else is a reject or a redirect, answered at once, not " + otherwise);
		return new GuardAction(Type.PACE, 0, null, null, null, otherwise, 0, 0, spec);
	}

	/**
	 * {@code score <name> <weight>}: a match adds {@code weight} to the request's score {@code name} and evaluation goes
	 * on. The name is checked by the parser ({@code GuardScores.NAME}).
	 *
	 * @throws IllegalArgumentException for a weight of 0 or beyond {@value #MAX_SCORE_WEIGHT} either way
	 */
	public static GuardAction score(String name, int weight) {
		if (null == name || 0 == name.length())
			throw new IllegalArgumentException("a score needs a name");
		if (0 == weight || MAX_SCORE_WEIGHT < Math.abs(weight))
			throw new IllegalArgumentException("a score's weight is -" + MAX_SCORE_WEIGHT + "..-1 or 1.." + MAX_SCORE_WEIGHT
					+ ", got " + weight);
		return new GuardAction(Type.SCORE, 0, null, null, null, null, 0, 0, null, name, weight);
	}

	/** @return the score a score rule adds to, or null for any other action */
	public String getScoreName() {
		return scoreName;
	}

	/** @return what a score rule adds (negative: takes away); 0 for any other action */
	public int getWeight() {
		return weight;
	}

	/** @return a pace's spec, or null for any other action */
	public PaceSpec getPace() {
		return pace;
	}

	/** @return what a pace answers past max-wait - its {@code else}, or a 429; null for any other action */
	public GuardAction getPaceElse() {
		if (Type.PACE != type)
			return null;
		return (null != otherwise) ? otherwise : PACE_DEFAULT_ELSE;
	}

	/**
	 * Binds a pace to its bucket's schedule in the process-wide registry - the engine's, at load. Idempotent.
	 *
	 * @throws org.frontcache.guard.GuardConfigException when the schedule cannot be allocated (max-total-slots)
	 */
	public void bindPaceSchedule() {
		if (Type.PACE == type)
			this.paceSchedule = GuardPaceRegistry.schedule(pace);
	}

	/** @return a pace's schedule, or null before it is bound (or for any other action) */
	public PaceSchedule getPaceSchedule() {
		return paceSchedule;
	}

	/**
	 * @return true when the rule may hold a request - a delay, of its answer or before it is served, or a pace (its
	 *         turn): what the hold bounds and metrics are about
	 */
	public boolean holdsRequests() {
		return hasDelay() || Type.PACE == type;
	}

	public static GuardAction allow() {
		return ALLOW;
	}

	/**
	 * {@code mark}: a match is told to observing plugins ({@code guard.matched}, disposition {@value #DISPOSITION_MARKED})
	 * and named in the request log's guard column; the request is not answered, evaluation goes on past it, and no
	 * failed-requests line is written. A client's own request only, as a score.
	 */
	public static GuardAction mark() {
		return MARK;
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

	/** @return a reject's page ({@code @pages/<file>}), or null - the body is the whole answer */
	public GuardPage getPage() {
		return page;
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
		case PACE:
			return DISPOSITION_PACED;
		case SCORE:
			return DISPOSITION_SCORED;
		case MARK:
			return DISPOSITION_MARKED;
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
			return "reject:" + status + ((null != page) ? " " + page : "");
		case REDIRECT:
			return "redirect:" + status + " " + target;
		case CHALLENGE:
			return "challenge " + provider + ((null != otherwise) ? " else " + otherwise : "");
		case PACE:
			return pace + ((null != otherwise) ? " else " + otherwise : "");
		case SCORE:
			return "score " + scoreName + " " + ((0 < weight) ? "+" : "") + weight;
		case MARK:
			return "mark";
		default:
			return "allow";
		}
	}

}
