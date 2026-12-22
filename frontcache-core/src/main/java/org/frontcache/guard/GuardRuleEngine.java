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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.frontcache.FCConfig;
import org.frontcache.core.ClientIpResolver;
import org.frontcache.core.EvidenceCookies;
import org.frontcache.core.FCHeaders;
import org.frontcache.core.FCUtils;
import org.frontcache.core.RequestContext;
import org.frontcache.plugin.host.CoreEvents;
import org.frontcache.plugin.host.PluginEndpoints;
import org.frontcache.guard.ratelimit.GuardPaceRegistry;
import org.frontcache.guard.ratelimit.GuardRateLimiterRegistry;
import org.frontcache.guard.ratelimit.PaceSchedule;
import org.frontcache.guard.ratelimit.PaceSpec;
import org.frontcache.guard.ratelimit.RateLimitPredicate;
import org.frontcache.guard.ratelimit.WindowLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs the guard rules for every request, before cache and origin.
 *
 * Rules are evaluated in order, first match wins:
 *
 *   1. built-ins (uri-too-long, bad-request) - always first, they are the structural checks
 *   2. rules from FRONTCACHE_HOME/conf/guard-rules.conf, in file order
 *
 * The rule list is global - there is no per-domain guard-rules.conf (a rule targets a domain with
 * a host~ predicate). Guards run on the request thread for every request, so evaluate() is written
 * to allocate nothing on the common no-match path and to never throw: any unexpected failure is
 * logged and treated as "no match", leaving Frontcache behaving exactly as it does without guards.
 */
public class GuardRuleEngine {

	public static final String GUARD_RULES_CONFIG_FILE = "guard-rules.conf";

	public static final String RULE_URI_TOO_LONG = "uri-too-long";
	public static final String RULE_BAD_REQUEST = "bad-request";

	private static Logger logger = LoggerFactory.getLogger(GuardRuleEngine.class);

	private final int maxRequestURILength;

	private volatile List<GuardRule> rules = Collections.emptyList();

	// Same set the parser validates against at load time, kept for the runtime check - a placeholder
	// puts a host into the target that no load-time check can see. Rebuilt by load(), so
	// reload-guard-rules picks up an edited allowlist.
	private volatile Set<String> redirectHostAllowlist = Collections.emptySet();

	// "<rule>#<host>" pairs already warned about. The trigger for a bad host is a crawler loop or a
	// misrouted probe, i.e. thousands of identical requests, so warning per request is how error.log
	// reaches gigabytes. Capped so a host-rotating client cannot turn the throttle itself into the leak.
	private static final int MAX_REMEMBERED_WARNINGS = 256;
	private final Set<String> warnedRedirectHosts =
			Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());

	// what the last load skipped - the ConfigReloaded event's reasons; replaced by every load
	private List<String> loadProblems = new ArrayList<String>();

	// front-cache.guard-rules.delay.enabled, read at load: false - every pace: serves at once
	private volatile boolean paceEnabled = true;

	public GuardRuleEngine(int maxRequestURILength) {
		this.maxRequestURILength = maxRequestURILength;
		load();
	}

	/**
	 * Re-reads guard-rules.conf. Built-ins are rebuilt too, so a changed
	 * front-cache.max-request-uri-length is picked up by the next FrontCacheEngine reload.
	 */
	public void reload() {
		load();
	}

	public List<GuardRule> getRules() {
		return rules;
	}

	private void load()
	{
		// Before the rules, because a rate: predicate is bound while they parse and the resolver
		// decides what its counter is keyed on.
		ClientIpResolver.reload();
		// the fingerprint header is believed from the peers the resolver now trusts; and before the rules, whose
		// header: predicate is refused on its name
		org.frontcache.core.TlsFingerprint.reload();

		// Before the rules too: loadConfiguredRules() hands this to the parser, and evaluate() reads
		// it on every redirect whether or not configured rules were loaded at all.
		this.redirectHostAllowlist = Collections.unmodifiableSet(allowedRedirectHosts());

		this.loadProblems = new ArrayList<String>();
		this.paceEnabled = GuardPaceRegistry.isEnabled();

		List<GuardRule> loaded = new ArrayList<GuardRule>();

		loaded.addAll(buildInRules());

		if (Boolean.parseBoolean(FCConfig.getProperty("front-cache.guard-rules.enabled", "true")))
			loaded.addAll(loadConfiguredRules());
		else
			logger.info("Guard rules from " + GUARD_RULES_CONFIG_FILE + " are disabled (front-cache.guard-rules.enabled=false); built-in rules stay active");

		this.rules = Collections.unmodifiableList(loaded);

		logger.info("Guard rules loaded: " + this.rules.size() + " (" + buildInRules().size() + " built-in)");
		for (GuardRule rule : this.rules)
			logger.info("   " + rule);

		releaseUnusedRateLimitBuckets();
		warnOnRewrittenLogNames();
		warnOnMissingExemptions();
		warnOnRateLimitWithoutTrustedProxies();
		warnOnUnreadScores();
		reportPages();
		checkChallengeProviders();
		checkPluginPredicates();

		CoreEvents.configReloaded(GUARD_RULES_CONFIG_FILE, true, this.rules.size(), this.loadProblems);
	}

	/**
	 * A rule whose name the request log's guard column cannot write as it is ({@link GuardRule#getLogName}). Not
	 * refused: the name is the rule's identity everywhere else (the console, the failed-requests reason, the events),
	 * and renaming it renames the metric - so only the column rewrites it, and says so here, once per load.
	 */
	private void warnOnRewrittenLogNames()
	{
		for (GuardRule rule : this.rules)
			if (rule.isLogNameRewritten())
				logger.warn("Guard rule '" + rule.getName() + "' is written as '" + rule.getLogName()
						+ "' in the request log's guard column - a name without white space, '\"', ',' or '\\' reads the same in both");
	}

	/**
	 * The pages the rules answer with (2.17.0, {@link GuardPage}), read as the rules were loaded: one INFO line for each
	 * page served - its size and placeholders, which says which version of an edited page is live - an ERROR for one
	 * that cannot be read (the rule still refuses, in text; a load problem, as a skipped line is), a WARN for what a page
	 * holds that will not work, and for a trap that answers with one.
	 */
	private void reportPages()
	{
		for (GuardRule rule : this.rules)
			for (GuardPage page : rule.getPages())
			{
				if (null != page.getProblem())
				{
					String problem = "Guard rule '" + rule.getName() + "': page " + page.getProblem()
							+ " - the rule refuses as written, answering in text";
					logger.error(problem);
					loadProblems.add(GUARD_RULES_CONFIG_FILE + ": " + problem);
					continue;
				}
				logger.info("Guard rule '" + rule.getName() + "': page " + page.describeLoaded());
				for (String warning : page.getWarnings())
					logger.warn("Guard rule '" + rule.getName() + "': " + warning);
				if (rule.isTrap())
					logger.warn("Guard rule '" + rule.getName() + "' is a trap answering with " + page + " - a trap's answer"
							+ " should look like nothing is there; a page tells the scanner it was caught");
			}
	}

	/**
	 * A score no rule reads (ideas O3): accepted - adding the signals first and watching their hits is how a score is
	 * built - but said, once per load, since a score nobody reads decides nothing.
	 */
	private void warnOnUnreadScores()
	{
		Set<String> read = new HashSet<String>();
		for (GuardRule rule : this.rules)
			read.addAll(rule.getReadScores());
		Set<String> warned = new HashSet<String>();
		for (GuardRule rule : this.rules)
		{
			String fed = rule.getAction().getScoreName();
			if (null != fed && !read.contains(fed) && warned.add(fed))
				logger.warn("Guard score '" + fed + "' is added to (rule '" + rule.getName() + "') but read by no rule - it"
						+ " decides nothing until a rule below its signals reads it: score:" + fed + ">=<n>");
		}
	}

	/**
	 * Gives back the memory of rate-limit and pace buckets no longer named by any rule. Runs after the new
	 * rule list is live, so a bucket that survived the reload keeps the counts (and schedules) it already had.
	 */
	private void releaseUnusedRateLimitBuckets()
	{
		Set<String> inUse = new TreeSet<String>();
		Set<String> paceInUse = new TreeSet<String>();

		for (GuardRule rule : this.rules)
		{
			for (GuardPredicate predicate : rule.getPredicates())
				if (predicate instanceof RateLimitPredicate)
					inUse.add(((RateLimitPredicate) predicate).getBucket());
			if (GuardAction.Type.PACE == rule.getAction().getType())
				paceInUse.add(rule.getAction().getPace().getBucket());
		}

		GuardRateLimiterRegistry.retain(inUse);
		GuardPaceRegistry.retain(paceInUse);
	}

	/**
	 * Rate limiting behind a reverse proxy with no trusted proxies configured keys EVERY request on
	 * the proxy's own address - which in the documented deployment (TLS terminated upstream,
	 * proxied to 127.0.0.1) is one address for the whole site, so the first request over the limit
	 * takes everyone down with it. Warn loudly rather than refuse: the pipeline's stance is that a
	 * guard misconfiguration must degrade to "Frontcache as usual", not to an outage.
	 */
	private void warnOnRateLimitWithoutTrustedProxies()
	{
		if (ClientIpResolver.getInstance().hasTrustedProxies())
			return;

		for (GuardRule rule : this.rules)
			if (isPerClient(rule))
			{
				logger.warn("Guard rule '" + rule.getName() + "' rate-limits per client IP, but "
						+ ClientIpResolver.TRUSTED_PROXIES_PROPERTY + " is empty, so the limiter keys on the socket"
						+ " peer and ignores every forwarding header. That is correct only if clients connect to"
						+ " this node DIRECTLY - behind nginx/a CDN it counts the whole site as one client."
						+ " Set " + ClientIpResolver.TRUSTED_PROXIES_PROPERTY + " to the proxy's address.");
				return;
			}
	}

	/** @return true for a rule that counts or paces per client address - a {@code rate:} predicate, or {@code pace:} */
	private static boolean isPerClient(GuardRule rule)
	{
		if (GuardAction.Type.PACE == rule.getAction().getType())
			return true;
		for (GuardPredicate predicate : rule.getPredicates())
			if (predicate instanceof RateLimitPredicate)
				return true;
		return false;
	}

	/**
	 * The two checks that used to be hard-coded in FrontCacheEngine.processRequest. They stay in
	 * Java - they are structural, cheap, and want no regex - but report through the same rule model
	 * so logging, hit counters and dashboards are uniform.
	 */
	private List<GuardRule> buildInRules()
	{
		List<GuardRule> builtIns = new ArrayList<GuardRule>(2);

		// 1) URI too long (path + query) -> 414. <= 0 disables the check.
		if (0 < maxRequestURILength)
		{
			GuardPredicate tooLong = new GuardPredicate() {
				@Override
				public boolean test(RequestContext context) {
					String uri = context.getRequestURI();
					String query = context.getRequestQueryString();
					int length = ((null != uri) ? uri.length() : 0) + ((null != query) ? query.length() : 0);
					return length > maxRequestURILength;
				}

				@Override
				public String describe() {
					return "uri-length>" + maxRequestURILength;
				}
			};

			builtIns.add(new GuardRule(RULE_URI_TOO_LONG, Arrays.asList(tooLong),
					GuardAction.reject(414, "414 Request-URI Too Long"), false));
		}

		// 2) structurally-invalid query params (amp;-mangled) -> 400
		if (Boolean.parseBoolean(FCConfig.getProperty("front-cache.guard-rules.bad-request.enabled", "true")))
		{
			GuardPredicate malformed = new GuardPredicate() {
				@Override
				public boolean test(RequestContext context) {
					return FCUtils.hasMalformedQueryParams(context.getRequestQueryString());
				}

				@Override
				public String describe() {
					return "malformed-query-params";
				}
			};

			builtIns.add(new GuardRule(RULE_BAD_REQUEST, Arrays.asList(malformed),
					GuardAction.reject(400, "400 Bad Request"), false));
		}

		return builtIns;
	}

	/**
	 * Dry-parses a candidate guard-rules.conf without touching anything live, for the
	 * {@code set-config} management action.
	 *
	 * <b>Nothing here mutates state.</b> No rule swap, no {@code ClientIpResolver.reload()}, no hit
	 * counters reset, no rate-limit buckets bound to the live registry - the parsed rules are thrown
	 * away. The allowlist used is the live one, which is correct: it comes from
	 * frontcache.properties, not from the file being edited.
	 *
	 * @return one message per unusable line, {@code "line N: ..."}, in file order; empty when the
	 *         whole file parses
	 */
	public List<String> validate(String content)
	{
		List<String> errors = new ArrayList<String>();

		if (null == content)
			return errors;

		GuardRuleParser parser = new GuardRuleParser(this.redirectHostAllowlist);

		String[] lines = content.split("\n", -1);
		for (int i = 0; i < lines.length; i++)
		{
			String trimmed = lines[i].trim();
			if (0 == trimmed.length() || trimmed.startsWith("#"))
				continue;

			try {
				GuardRule rule = parser.parse(trimmed);
				checkNoSelfRedirect(rule);
				for (String refusal : pluginPredicateRefusals(rule.getPredicates()))
					errors.add("line " + (i + 1) + ": " + refusal);
				// a page the node cannot read is refused where an operator is looking - loaded, the rule would answer in
				// text (GuardPage)
				rule.loadPages();
				for (GuardPage page : rule.getPages())
					if (null != page.getProblem())
						errors.add("line " + (i + 1) + ": page " + page.getProblem());
			} catch (GuardConfigException e) {
				errors.add("line " + (i + 1) + ": " + e.getMessage());
			}
		}

		return errors;
	}

	/**
	 * What the started plugins say of a rule's {@code ext:} predicates - nothing when no plugin has started (the console
	 * and the portal parse with none, and a node checks its rules again once its plugins start).
	 */
	public static List<String> pluginPredicateRefusals(List<GuardPredicate> predicates)
	{
		List<String> refusals = new ArrayList<String>();
		for (GuardPredicate predicate : predicates)
		{
			ExtPredicate ext = predicate.pluginPredicate();
			if (null == ext)
				continue;
			String refusal = org.frontcache.plugin.host.PluginPredicates.validate(ext);
			if (null != refusal)
				refusals.add(refusal);
		}
		return refusals;
	}

	/**
	 * Binds every rule's {@code ext:} predicates to the started plugins now - at load once they run, and by the engine
	 * right after it starts them (the engine's first load runs before) - so a name no plugin offers, or an argument a
	 * plugin refuses, is an ERROR in the log at once, not at the first request that reaches the rule.
	 */
	public void checkPluginPredicates()
	{
		if (!org.frontcache.plugin.host.PluginPredicates.isRunning())
			return;
		for (GuardRule rule : this.rules)
			for (GuardPredicate predicate : rule.getPredicates())
			{
				ExtPredicate ext = predicate.pluginPredicate();
				if (null != ext)
					org.frontcache.plugin.host.PluginPredicates.check(ext, GUARD_RULES_CONFIG_FILE + ": " + rule.getName());
			}
	}

	private List<GuardRule> loadConfiguredRules()
	{
		List<GuardRule> loaded = new ArrayList<GuardRule>();

		InputStream is = null;
		try {
			is = FCConfig.getConfigInputStream(GUARD_RULES_CONFIG_FILE);
		} catch (Throwable e) {
			// the file is optional - FCConfig.getConfigInputStream() throws when it is absent
			logger.info("No " + GUARD_RULES_CONFIG_FILE + " found - only built-in guard rules are active");
			return loaded;
		}

		if (null == is)
			return loaded;

		GuardRuleParser parser = new GuardRuleParser(this.redirectHostAllowlist);

		BufferedReader reader = null;
		try {
			reader = new BufferedReader(new InputStreamReader(is, "UTF-8"));
			String line;
			int lineNumber = 0;
			while (null != (line = reader.readLine()))
			{
				lineNumber++;
				String trimmed = line.trim();
				if (0 == trimmed.length() || trimmed.startsWith("#"))
					continue;

				try {
					GuardRule rule = parser.parse(trimmed);
					checkNoSelfRedirect(rule);
					// counters are bound here, not by the parser: validate() and the portal parse a file to check it, and
					// binding there would rebuild a live bucket the candidate file changes
					rule.bindCounters();
					// read here for the same reason: a parse to check a file reads only what it is asked to
					rule.loadPages();
					loaded.add(rule);
				} catch (GuardConfigException e) {
					// one bad line must not cost the whole file
					logger.error("Skipping guard rule (" + GUARD_RULES_CONFIG_FILE + ":" + lineNumber + "): " + e.getMessage());
					loadProblems.add(GUARD_RULES_CONFIG_FILE + ":" + lineNumber + ": " + e.getMessage());
				}
			}
		} catch (Exception e) {
			logger.error("Can't read " + GUARD_RULES_CONFIG_FILE + " - loaded " + loaded.size() + " rule(s) before the failure", e);
			loadProblems.add("can't read " + GUARD_RULES_CONFIG_FILE + ": " + e.getMessage());
		} finally {
			close(reader);
			close(is);
		}

		return loaded;
	}

	/**
	 * Hosts an absolute redirect target may point at, from front-cache.default-domain and
	 * front-cache.guard-rules.allowed-redirect-hosts.
	 *
	 * This used to also add front-cache.domains. That key is retired (a node configured with it
	 * refuses to start), so the read is gone.
	 *
	 * front-cache.default-domain IS included, as of 2.9.0 - settling
	 * the follow-up left open by the multi-domain retirement, where the javadoc here claimed it was
	 * and the code never did it. It has to be now: ${url} and ${host} emit that hostname, so a rule
	 * redirecting to your own site would otherwise be refused at load time against an allowlist not
	 * containing the one name the node calls itself. It widens the allowlist by exactly the site the
	 * node already serves.
	 */
	private Set<String> allowedRedirectHosts()
	{
		Set<String> hosts = new HashSet<String>();

		addHosts(hosts, publicDomain());
		addHosts(hosts, FCConfig.getProperty("front-cache.guard-rules.allowed-redirect-hosts", ""));

		return hosts;
	}

	/**
	 * This site's public hostname, or null.
	 *
	 * Read from config rather than from FrontCacheEngine: the engine builds its GuardRuleEngine from
	 * its own constructor, so getFrontCache() would recurse or hand back a half-built instance.
	 * Mirrors FrontCacheEngine.getPublicDomain(), including its refusal to treat the
	 * FCConfig.DEFAULT_DOMAIN placeholder as a real hostname.
	 */
	private static String publicDomain()
	{
		String domain = FCConfig.getProperty("front-cache.default-domain", FCConfig.DEFAULT_DOMAIN);
		if (null == domain)
			return null;

		String trimmed = domain.trim();
		if (0 == trimmed.length() || FCConfig.DEFAULT_DOMAIN.equals(trimmed))
			return null;

		return trimmed;
	}

	private void addHosts(Set<String> hosts, String commaSeparated)
	{
		if (null == commaSeparated)
			return;

		for (String host : commaSeparated.split(","))
		{
			String trimmed = host.trim().toLowerCase();
			if (0 < trimmed.length())
				hosts.add(trimmed);
		}
	}

	/**
	 * Redirect-loop protection at load time: if a rule's own condition matches the URL it redirects
	 * to, every visit bounces forever. Best effort - a target carrying ${...} placeholders is
	 * checked with the placeholders removed. Public for a check of a candidate file where no engine runs.
	 *
	 * @throws GuardConfigException when it does
	 */
	public static void checkNoSelfRedirect(GuardRule rule)
	{
		GuardAction action = rule.getAction();
		if (GuardAction.Type.CHALLENGE == action.getType() && null != action.getOtherwise())
			action = action.getOtherwise(); // a challenge's own target is under /fc-x/, which it never challenges
		if (GuardAction.Type.PACE == action.getType())
			action = action.getPaceElse(); // a refused request sent where the rule paces would be refused again

		if (GuardAction.Type.REDIRECT != action.getType())
			return;

		String target = action.getTarget();
		if (null == target)
			return;

		RequestContext probe = probeContext(stripPlaceholders(target));
		if (null == probe)
			return;

		if (rule.matches(probe))
			throw new GuardConfigException("rule '" + rule.getName() + "' redirects to a URL its own condition matches ("
					+ target + ") - that is an infinite redirect loop");
	}

	/**
	 * Warns when a rule can terminate requests to the paths that must always work: the GSLB health
	 * check, the management servlet, the dashboard stream and the Prometheus scrape. All of them are
	 * commonly addressed by IP, which is exactly what an ip-access rule matches - a missing exemption
	 * turns that rule into an outage.
	 *
	 * The URL patterns come from web.xml (frontcache-server and the e2e webapps both map the IO
	 * servlet at /frontcache-io).
	 */
	private void warnOnMissingExemptions()
	{
		checkReachable("http://127.0.0.1/fc-ping.jsp", "GSLB health check (/fc-ping.jsp)");
		checkReachable("http://127.0.0.1/frontcache-io?action=ping", "management API (/frontcache-io) used by frontcache-agent, the console and replication");
		// Both paths, because the servlet answers on both and a rule that blocks only the legacy one
		// still breaks every console still asking for it.
		checkReachable("http://127.0.0.1/fc-dashboard.stream", "dashboard stream (/fc-dashboard.stream) read by the console");
		checkReachable("http://127.0.0.1/hystrix.stream", "dashboard stream on its pre-2.7 path (/hystrix.stream)");
		checkReachable("http://127.0.0.1/fc-metrics", "Prometheus scrape endpoint (/fc-metrics)");
	}

	private void checkReachable(String url, String what)
	{
		RequestContext probe = probeContext(url);
		if (null == probe)
			return;

		// countHits=false: a startup self-check must not show up as traffic in the hit counters the
		// console reports
		GuardOutcome outcome = evaluate(probe, false);
		if (outcome.isTerminal())
			logger.warn("Guard rule '" + outcome.getRule().getName() + "' would " + outcome.getAction()
					+ " the " + what + " - add an 'allow' rule for it ABOVE that rule in " + GUARD_RULES_CONFIG_FILE);
		// the slow lane answers nothing, but a held health check or scrape times out all the same
		for (GuardRule delayed : outcome.getDelayedMatches())
			logger.warn("Guard rule '" + delayed.getName() + "' would " + delayed.getAction()
					+ " the " + what + " - add an 'allow' rule for it ABOVE that rule in " + GUARD_RULES_CONFIG_FILE);
	}

	/**
	 * Minimal RequestContext for a URL, with no servlet request behind it - used for load-time loop
	 * detection and the exemption warnings. Predicates that need the servlet request (cookie,
	 * header, method) are null-safe and simply do not match here.
	 */
	static RequestContext probeContext(String url)
	{
		if (null == url)
			return null;

		int schemeIdx = url.indexOf("://");
		if (-1 == schemeIdx)
			return null;

		String protocol = url.substring(0, schemeIdx);
		String rest = url.substring(schemeIdx + 3);

		int pathIdx = rest.indexOf('/');
		String hostPort = (-1 < pathIdx) ? rest.substring(0, pathIdx) : rest;
		String pathAndQuery = (-1 < pathIdx) ? rest.substring(pathIdx) : "/";

		int portIdx = hostPort.lastIndexOf(':');
		String host = (-1 < portIdx && -1 == hostPort.indexOf(']')) ? hostPort.substring(0, portIdx) : hostPort;

		int queryIdx = pathAndQuery.indexOf('?');
		String uri = (-1 < queryIdx) ? pathAndQuery.substring(0, queryIdx) : pathAndQuery;
		String query = (-1 < queryIdx) ? pathAndQuery.substring(queryIdx) : "";

		RequestContext context = new RequestContext();
		// A probe is not traffic: predicates with side effects (the rate limiter) must do nothing
		// for it. evaluate()'s countHits flag cannot carry this - rule.matches() never sees it, and
		// checkNoSelfRedirect() calls matches() directly.
		context.setGuardProbe();
		context.setFrontCacheProtocol(protocol);
		context.setFrontCacheHost(host);
		context.setRequestURI(uri);
		context.setRequestQueryString(query);
		return context;
	}

	private static String stripPlaceholders(String target)
	{
		if (null == target || -1 == target.indexOf("${"))
			return target;

		return target.replaceAll("\\$\\{[^}]*\\}", "");
	}

	/**
	 * Runs the rules for one request. Never throws.
	 *
	 * @return a terminal outcome (reject/redirect/challenge), an allowed one (the allow rule that ended evaluation)
	 *         or CONTINUE, carrying any dry-run rules that matched so the caller can log them
	 */
	public GuardOutcome evaluate(RequestContext context)
	{
		return evaluate(context, true);
	}

	/**
	 * @param countHits false for synthetic probes (load-time self-checks), so they do not pollute
	 *                  the hit counters reported by the management API
	 */
	GuardOutcome evaluate(RequestContext context, boolean countHits)
	{
		List<GuardRule> rulesNow = this.rules;
		if (rulesNow.isEmpty())
			return GuardOutcome.CONTINUE;

		// a request's scores and marks are this evaluation's: a context evaluated again must not sum or tell twice
		GuardScores.clear(context);
		GuardMarks.clear(context);

		List<GuardRule> dryRunMatches = null;
		SlowLane slowLane = null; // the slow-lane and pace rules that held the request - null until one does
		java.util.Map<GuardRule, Long> dryRunHolds = null; // a dry-run pace's would-be wait - null until one has one

		for (GuardRule rule : rulesNow)
		{
			boolean matched;
			try {
				matched = rule.matches(context);
			} catch (Throwable e) {
				// fail open: a broken predicate degrades to "Frontcache as usual", never to a 500
				logger.error("Guard rule '" + rule.getName() + "' failed to evaluate - ignoring it for this request", e);
				if (countHits)
					GuardTraffic.ruleError(context); // the Guard card's one red
				continue;
			}

			if (!matched)
				continue;

			GuardAction action = rule.getAction();

			// A score rule (ideas O3) is a signal: it adds its weight to the request's score and evaluation goes on. A
			// client's own request only - an include and a probe are scored by nobody. It counts a hit, and that is all
			// anyone hears of it: no log line, no event, not a dry-run match (a signal fires on much of normal traffic).
			// A dry-run one counts its hits and adds nothing - how a signal joins a score already enforced.
			if (GuardAction.Type.SCORE == action.getType())
			{
				if (context.isGuardProbe() || !isHoldable(context))
					continue;
				if (countHits)
					rule.countHit();
				if (!rule.isDryRun())
					GuardScores.of(context).add(action.getScoreName(), action.getWeight(), rule);
				continue;
			}

			// A mark tells observing plugins the rule matched, and that is all: evaluation goes on, nothing is answered, no
			// failed-requests line. A client's own request only, as a score - an include and a probe are marked by nobody.
			// A dry-run one is a dry run like any other (below): its line, its event as dry-run.
			if (GuardAction.Type.MARK == action.getType())
			{
				if (context.isGuardProbe() || !isHoldable(context))
					continue;
				if (!rule.isDryRun())
				{
					if (countHits)
						rule.countHit();
					GuardMarks.add(context, rule);
					continue;
				}
			}

			// The slow lane only holds, so on a request that is never held - an include - it does nothing at all: no
			// hit, no dry-run line. A probe is let through, for the exemption warnings.
			if (GuardAction.Type.DELAY == action.getType() && !isHoldable(context))
				continue;

			// A pace takes the request's turn on its client's schedule. Within the rate it is served at once and the rule
			// does not act - no hit, no line; it acts when the request waits (held, like the slow lane) or its turn is past
			// max-wait (the else). An include is never paced, and a probe takes no turn: it sees the rule as holding.
			long paceWaitMicros = 0;
			if (GuardAction.Type.PACE == action.getType())
			{
				if (!isHoldable(context))
					continue;
				if (!context.isGuardProbe())
				{
					paceWaitMicros = takeTurn(action, context);
					if (0 >= paceWaitMicros)
						continue;
				}
			}
			boolean paceRefused = GuardAction.Type.PACE == action.getType()
					&& paceWaitMicros > action.getPace().getMaxWaitMillis() * 1000L;

			PluginEndpoints.Challenge challenge = null;
			if (GuardAction.Type.CHALLENGE == action.getType())
			{
				// Requests a challenge never applies to - the rule does not act and counts no hit: an include or
				// the provider's own path (a redirect there would loop), or a visitor who already holds a pass from
				// the provider's plugin (sending them to solve it again is the loop an operator who forgot
				// '!cookie-hmac:' would otherwise build).
				if (!isChallengeable(context))
					continue;
				challenge = PluginEndpoints.challenge(action.getProvider());
				if (null != challenge && holdsPass(context, challenge))
					continue;
			}

			if (countHits)
				rule.countHit();

			// a rule reading a score matched: the request log names what added to it
			if (!rule.getReadScores().isEmpty())
				GuardScores.named(context, rule);

			if (rule.isDryRun())
			{
				if (null == dryRunMatches)
					dryRunMatches = new ArrayList<GuardRule>(2);
				dryRunMatches.add(rule);
				if (null != slowLane)
					slowLane.order.add(rule);
				// its line's runtime: the turn it waited for - or nothing, for one it would have refused at once
				if (GuardAction.Type.PACE == action.getType())
				{
					if (null == dryRunHolds)
						dryRunHolds = new java.util.IdentityHashMap<GuardRule, Long>(2);
					dryRunHolds.put(rule, paceRefused ? 0L : toMillis(paceWaitMicros));
				}
				continue;
			}

			if (GuardAction.Type.PACE == action.getType())
			{
				if (!paceRefused)
				{
					// held for its turn, then served - joining the slow lane: a request is held once, for the longest
					if (null == slowLane)
						slowLane = new SlowLane(dryRunMatches);
					slowLane.add(rule, toMillis(paceWaitMicros));
					slowLane.pace(rule, toMillis(paceWaitMicros));
					continue;
				}
				// its turn is past max-wait: the else, at once, telling the client when its turn would be. Its turn is not
				// taken, so a client that backs off has it back.
				if (countHits)
					GuardPaceRegistry.countRefused(rule.getName());
				context.setGuardRetryAfterSeconds(retryAfterSeconds(paceWaitMicros));
				action = action.getPaceElse();
			}

			// delay:<d> alone answers nothing: noted, and evaluation goes on, as past a dry run
			if (GuardAction.Type.DELAY == action.getType())
			{
				if (null == slowLane)
					slowLane = new SlowLane(dryRunMatches);
				slowLane.add(rule, holdMillis(action, context));
				continue;
			}

			if (GuardAction.Type.ALLOW == action.getType())
				return SlowLane.pass(GuardOutcome.allowed(rule, dryRunMatches), slowLane, dryRunHolds);

			if (GuardAction.Type.CHALLENGE == action.getType())
			{
				if (null == challenge)
				{
					// The provider is absent - no started plugin offers it, or the node cannot sign a pass. A
					// redirect to a 404 would lock visitors out, so: the rule's 'else', or a dry run.
					reportUnavailable(rule, countHits);
					if (null == action.getOtherwise())
					{
						if (null == dryRunMatches)
							dryRunMatches = new ArrayList<GuardRule>(2);
						dryRunMatches.add(rule);
						if (null != slowLane)
							slowLane.order.add(rule);
						continue;
					}
					action = action.getOtherwise();
				}
				else if (!isRedirectable(context))
				{
					// A redirect would lose a POST's body: refuse it the way a rate limit does, with a time to retry.
					if (0 == context.getGuardRetryAfterSeconds())
						context.setGuardRetryAfterSeconds(CHALLENGE_RETRY_AFTER_SECONDS);
					return SlowLane.pass(GuardOutcome.terminal(rule, CHALLENGE_NOT_REDIRECTABLE, null, dryRunMatches), null,
							dryRunHolds);
				}
				else
					return SlowLane.pass(GuardOutcome.challenge(rule, challengeTarget(challenge.plugin(), action.getProvider(),
							context), challenge.plugin(), dryRunMatches), null, dryRunHolds);
			}

			String resolvedTarget = redirectTarget(rule, action, context);
			if (SKIP_RULE == resolvedTarget)
				continue;

			return SlowLane.pass(GuardOutcome.terminal(rule, action, resolvedTarget, dryRunMatches)
					.holding(holdMillis(action, context)), slowLane, dryRunHolds);
		}

		return SlowLane.pass(GuardOutcome.cont(dryRunMatches), slowLane, dryRunHolds);
	}

	/** {@link #redirectTarget}'s answer for a target the rule must not send - the rule does not act. */
	private static final String SKIP_RULE = new String("skip the rule");

	/**
	 * The target a redirect action sends this request to, placeholders expanded and checked.
	 *
	 * @return the target; null for an action that is not a redirect; {@link #SKIP_RULE} when the rule must not act
	 */
	private String redirectTarget(GuardRule rule, GuardAction action, RequestContext context)
	{
		if (GuardAction.Type.REDIRECT != action.getType())
			return null;

		String expanded = action.resolveTarget(context);
		String resolvedTarget = sanitizeTarget(rule, expanded);

		// sanitizeTarget() refused the target's own host - redirecting there would be an open
		// redirect, so the rule does not act and the request goes on to cache/origin
		if (null == resolvedTarget && null != expanded)
			return SKIP_RULE;

		// runtime loop guard: redirecting a URL to itself is a browser-side infinite loop.
		// Load-time detection catches the static cases; this catches the ones that only
		// appear once placeholders are expanded.
		if (null != resolvedTarget && resolvedTarget.equals(GuardAction.requestURL(context)))
		{
			logger.warn("Guard rule '" + rule.getName() + "' resolved to the request's own URL (" + resolvedTarget + ") - skipping it");
			return SKIP_RULE;
		}
		return resolvedTarget;
	}

	/**
	 * A paced request the node cannot hold - a hold bound is full ({@code GuardHold}): its pace's {@code else}, at once,
	 * with Retry-After at its turn. A pace that let the excess through when the node is full would reward the concurrent
	 * client it is for; a request the container cannot hold at all is served instead (that is the node's limit, not the
	 * client's), which is the caller's choice. The rule's hit was counted when it held the request.
	 *
	 * @param passed a non-terminal outcome whose {@link GuardOutcome#getPaceRule} held the request
	 * @return the terminal outcome to answer with; null when there is none (no pace, or its else redirect may not be sent)
	 */
	public GuardOutcome paceRefusal(GuardOutcome passed, RequestContext context)
	{
		GuardRule rule = passed.getPaceRule();
		if (null == rule)
			return null;
		GuardAction otherwise = rule.getAction().getPaceElse();
		String target = redirectTarget(rule, otherwise, context);
		if (SKIP_RULE == target)
			return null;
		context.setGuardRetryAfterSeconds(retryAfterSeconds(passed.getPaceWaitMillis() * 1000L));
		return GuardOutcome.terminal(rule, otherwise, target, passed.getDryRunMatches());
	}

	/**
	 * Takes this request's turn on the pace's schedule, keyed on the address the node resolved - or its network, with
	 * {@code key=prefix} (2.16.0) - as {@code rate:} is.
	 *
	 * @return the wait in microseconds ({@link PaceSchedule#take}); 0 - served now: within the rate, or not paced at all
	 *         (holds off, the schedule not bound, the address undecidable - fail open)
	 */
	private long takeTurn(GuardAction action, RequestContext context)
	{
		PaceSchedule schedule = action.getPaceSchedule();
		if (null == schedule || !paceEnabled || null == context.getRequest())
			return 0;
		PaceSpec spec = action.getPace();
		String key = spec.getKey().keyOf(context);
		if (null == key)
			return 0;
		return schedule.take(WindowLimiter.hash(spec.getBucket(), key), PaceSchedule.nowMicros(), spec.getToleranceMicros(),
				spec.getMaxWaitMillis() * 1000L);
	}

	/** Rounded up, so a request is never served ahead of its turn. */
	private static long toMillis(long micros) {
		return (micros + 999L) / 1000L;
	}

	/** Seconds to a turn, rounded up, at least 1. */
	private static int retryAfterSeconds(long micros) {
		return (int) Math.max(1L, Math.min(Integer.MAX_VALUE, (micros + 999_999L) / 1_000_000L));
	}

	/**
	 * The slow-lane rules one request matched, and the pace rules that held it for its turn: the longest hold among them (a
	 * request is held once, for the longest - ten overlapping slow rules do not hold it ten times as long), the order the
	 * log's guard column names them in, and the longest pace - whose else answers when the node cannot hold.
	 */
	private static final class SlowLane {

		final List<GuardRule> delayed = new ArrayList<GuardRule>(2);
		final List<GuardRule> order;
		GuardRule longest;
		long holdMillis;
		GuardRule paceRule;
		long paceMillis;

		SlowLane(List<GuardRule> dryRunsSoFar) {
			this.order = (null != dryRunsSoFar) ? new ArrayList<GuardRule>(dryRunsSoFar) : new ArrayList<GuardRule>(2);
		}

		void add(GuardRule rule, long pickMillis) {
			delayed.add(rule);
			order.add(rule);
			if (null == longest || pickMillis > holdMillis)
			{
				longest = rule;
				holdMillis = pickMillis;
			}
		}

		void pace(GuardRule rule, long waitMillis) {
			if (null == paceRule || waitMillis > paceMillis)
			{
				paceRule = rule;
				paceMillis = waitMillis;
			}
		}

		static GuardOutcome pass(GuardOutcome outcome, SlowLane slowLane, java.util.Map<GuardRule, Long> dryRunHolds) {
			if (null == slowLane)
				return (null == dryRunHolds) ? outcome : outcome.passing(null, null, null, 0, null, 0, dryRunHolds);
			return outcome.passing(slowLane.delayed, slowLane.order, slowLane.longest, slowLane.holdMillis, slowLane.paceRule,
					slowLane.paceMillis, dryRunHolds);
		}
	}

	/** @return true for a request a hold applies to - a client's own (top-level) one - or a load-time probe */
	private static boolean isHoldable(RequestContext context)
	{
		return context.isGuardProbe() || FCHeaders.COMPONENT_TOPLEVEL.equals(context.getRequestType());
	}

	/**
	 * How long a request's answer is held ({@code delay:<d> => ...}), or the request itself before it is served
	 * ({@code delay:<d>}, the slow lane): the action's delay, picked for this request - for a client's own request only. An include is the origin's page asking, not the visitor, and a held one would
	 * multiply the page's latency by its fragments; a load-time probe is not traffic.
	 *
	 * @return the hold in milliseconds, 0 for none
	 */
	public static long holdMillis(GuardAction action, RequestContext context)
	{
		if (null == action || !action.hasDelay() || null == context.getRequest()
				|| !FCHeaders.COMPONENT_TOPLEVEL.equals(context.getRequestType()))
			return 0;
		return action.pickDelayMillis();
	}

	/** What a challenge answers a request it cannot redirect (not a GET or HEAD). */
	static final GuardAction CHALLENGE_NOT_REDIRECTABLE = GuardAction.reject(429, "429 Too Many Requests");

	/** Retry-After on that 429 when no rate: predicate set one. */
	static final int CHALLENGE_RETRY_AFTER_SECONDS = 60;

	/**
	 * A top-level request outside {@code /fc-x/}. An include is a fragment of a page another rule already decided, and
	 * a redirect inside one would be served as the fragment; the provider's own path is what the visitor is being sent
	 * to.
	 */
	private static boolean isChallengeable(RequestContext context)
	{
		// no request type is a load-time probe - challengeable, so the exemption warnings see a challenge rule
		String requestType = context.getRequestType();
		return (null == requestType || FCHeaders.COMPONENT_TOPLEVEL.equals(requestType))
				&& !PluginEndpoints.isReserved(context.getRequestURI());
	}

	/** A GET or HEAD - or a probe, which has no method to refuse. */
	private static boolean isRedirectable(RequestContext context)
	{
		jakarta.servlet.http.HttpServletRequest request = context.getRequest();
		if (null == request)
			return true;
		try {
			String method = request.getMethod();
			return "GET".equals(method) || "HEAD".equals(method);
		} catch (Exception e) {
			return true; // a recycled request is an async include, which never gets this far
		}
	}

	private static boolean holdsPass(RequestContext context, PluginEndpoints.Challenge challenge)
	{
		for (String cookie : challenge.cookies())
			if (EvidenceCookies.holds(context, cookie))
				return true;
		return false;
	}

	/**
	 * {@code /fc-x/<plugin>/?p=<provider>&return=<path and query, encoded>} - relative, so it stays on whatever host
	 * the visitor reached, and the return address is a path on this site, never a host.
	 */
	static String challengeTarget(String plugin, String provider, RequestContext context)
	{
		String uri = context.getRequestURI();
		String query = context.getRequestQueryString();
		String back = ((null != uri && 0 < uri.length()) ? uri : "/") + ((null != query) ? query : "");
		return PluginEndpoints.PREFIX + plugin + "/?p=" + encode(provider) + "&return=" + encode(back);
	}

	/** ERROR once per rule object (once per reload) - the request that finds the provider absent is not the place to repeat it. */
	private void reportUnavailable(GuardRule rule, boolean countHits)
	{
		if (countHits && rule.firstUnavailableReport())
			logger.error("Guard rule '" + rule.getName() + "' challenges with '" + rule.getAction().getProvider() + "', which "
					+ unavailableReason(rule.getAction().getProvider()) + " - the rule acts as "
					+ ((null != rule.getAction().getOtherwise()) ? "its else action, " + rule.getAction().getOtherwise()
							: "a dry run (logged, nothing refused)"));
	}

	private static String unavailableReason(String provider)
	{
		if (!EvidenceCookies.isConfigured())
			return "cannot be passed: " + EvidenceCookies.SECRET_PROPERTY + " is not set, so no pass can be signed";
		return "no started plugin offers (a plugin names its providers in its manifest's 'challenges')";
	}

	/**
	 * Says, for every challenge rule, whether its provider can be used - at load, once the plugins have started (the
	 * engine's first load runs before them, so the engine calls this again after starting them). A rule found
	 * unavailable here is not reported again by the first request that meets it.
	 */
	public void checkChallengeProviders()
	{
		if (!PluginEndpoints.isRunning())
			return;

		for (GuardRule rule : this.rules)
		{
			if (GuardAction.Type.CHALLENGE != rule.getAction().getType())
				continue;
			String provider = rule.getAction().getProvider();
			PluginEndpoints.Challenge challenge = PluginEndpoints.challenge(provider);
			if (null != challenge)
				logger.info("Guard rule '" + rule.getName() + "' challenges with '" + provider + "', served by plugin '"
						+ challenge.plugin() + "' at " + PluginEndpoints.PREFIX + challenge.plugin() + "/");
			else if (rule.isDryRun())
				logger.warn("Guard rule '" + rule.getName() + "' (dry-run) challenges with '" + provider + "', which "
						+ unavailableReason(provider));
			else
				reportUnavailable(rule, true);
		}
	}

	/**
	 * Whether a plugin may send a visitor to {@code target} - the rule a guard rule's own redirect target is held to:
	 * a path on this site, or an absolute http(s) URL to an allowed redirect host (the site's public name, or
	 * {@code front-cache.guard-rules.allowed-redirect-hosts}).
	 */
	public boolean isAllowedRedirectTarget(String target)
	{
		if (null == target || 0 == target.length())
			return false;
		for (int i = 0; i < target.length(); i++)
		{
			char c = target.charAt(i);
			if (c <= ' ' || c == 0x7f || c == '\\')
				return false; // whitespace, control characters and backslashes are how a path turns into a host
		}
		if (target.startsWith("/"))
			return !target.startsWith("//");

		String host = hostOf(target);
		return null != host && this.redirectHostAllowlist.contains(host.toLowerCase());
	}

	/**
	 * Last line of defense for the host in a redirect we are about to send, applied AFTER the
	 * placeholders are expanded.
	 *
	 * GuardRuleParser.checkRedirectTarget validates the target as written in the config file, which
	 * is a load-time check on a static string. It cannot see a host that only appears at runtime -
	 * and ${url} / ${host} put one there, on every request. With front-cache.default-domain set that
	 * host is already the site's own (GuardAction.publicHost), so this normally finds nothing; it is
	 * what protects a node that names no public host, which is what a default FRONTCACHE_HOME does
	 * and what every example-site edge did when this was written.
	 *
	 * Two places a host can appear, handled differently because the consequences differ:
	 *
	 * <ul>
	 * <li>the target's OWN host - a bad one is an open redirect, so the rule is skipped and the
	 *     request carries on to cache/origin;</li>
	 * <li>an absolute URL inside a query parameter (return=, next=, from=) - a bad one leaks an
	 *     internal hostname and sends the visitor there after login. The parameter is rewritten onto
	 *     the public host when there is one, and dropped when there is not. NOT skipped: dropping
	 *     the guard means the abusive request reaches origin, which is the thing the rule exists to
	 *     stop, and losing a return= only costs the visitor their place.</li>
	 * </ul>
	 *
	 * Never throws - a failure here degrades to the unsanitized target, which is what shipped before.
	 *
	 * @return the target to send, or null to skip this rule
	 */
	String sanitizeTarget(GuardRule rule, String target)
	{
		if (null == target || 0 == target.length())
			return target;

		try {
			Set<String> allowed = this.redirectHostAllowlist;

			String targetHost = hostOf(target);
			if (null != targetHost && !allowed.contains(targetHost.toLowerCase()))
			{
				warnOnce(rule, targetHost, "redirect target host '" + targetHost + "' is not allowed"
						+ " - skipping the rule for requests that resolve to it");
				return null;
			}

			int queryIdx = target.indexOf('?');
			if (-1 == queryIdx)
				return target;

			String query = target.substring(queryIdx + 1);
			int fragmentIdx = query.indexOf('#');
			String fragment = "";
			if (-1 < fragmentIdx)
			{
				fragment = query.substring(fragmentIdx);
				query = query.substring(0, fragmentIdx);
			}

			String sanitizedQuery = sanitizeQuery(rule, query, allowed);
			if (sanitizedQuery.equals(query))
				return target;

			if (0 == sanitizedQuery.length())
				return target.substring(0, queryIdx) + fragment;

			return target.substring(0, queryIdx + 1) + sanitizedQuery + fragment;

		} catch (Exception e) {
			logger.error("Guard rule '" + rule.getName() + "': could not check the redirect target - sending it unchanged", e);
			return target;
		}
	}

	/**
	 * Rewrites or drops query parameters whose value is an absolute URL pointing somewhere we do not
	 * vouch for. Parameters that are not absolute URLs - the overwhelming majority - are passed
	 * through byte for byte, so a value this method does not understand is never mangled.
	 */
	private String sanitizeQuery(GuardRule rule, String query, Set<String> allowed)
	{
		StringBuilder sb = new StringBuilder(query.length());
		boolean first = true;

		// -1 keeps trailing empty segments, and an empty segment is passed through rather than
		// dropped: "unchanged" has to mean byte-identical, or the caller's equals() check turns a
		// no-op into a rewritten URL.
		for (String pair : query.split("&", -1))
		{
			int eq = pair.indexOf('=');
			String name = (-1 < eq) ? pair.substring(0, eq) : pair;
			String rawValue = (-1 < eq) ? pair.substring(eq + 1) : null;

			String replacement = pair;
			if (null != rawValue && 0 < rawValue.length())
			{
				String decoded = decode(rawValue);
				String embeddedHost = hostOf(decoded);

				if (null != embeddedHost && !allowed.contains(embeddedHost.toLowerCase()))
				{
					String publicDomain = publicDomain();
					if (null == publicDomain)
					{
						warnOnce(rule, embeddedHost, "redirect parameter '" + name + "' points at '" + embeddedHost
								+ "', which is not an allowed redirect host, and front-cache.default-domain names no"
								+ " public host to put there instead - dropping the parameter."
								+ " See docs/release-notes/2.9.0.md");
						continue; // drop it
					}

					warnOnce(rule, embeddedHost, "redirect parameter '" + name + "' points at '" + embeddedHost
							+ "', which is not an allowed redirect host - rewriting it onto '" + publicDomain + "'."
							+ " See docs/release-notes/2.9.0.md");

					replacement = name + "=" + encode(replaceHost(decoded, embeddedHost, publicDomain));
				}
			}

			if (!first)
				sb.append('&');
			sb.append(replacement);
			first = false;
		}

		return sb.toString();
	}

	/**
	 * @return the host of an absolute http(s) URL, without port or userinfo; null if the text is not
	 *         one (a relative path, a plain value, a mailto:, anything else)
	 */
	static String hostOf(String url)
	{
		if (null == url)
			return null;

		String lower = url.toLowerCase();
		int schemeEnd;
		if (lower.startsWith("http://"))
			schemeEnd = 7;
		else if (lower.startsWith("https://"))
			schemeEnd = 8;
		else
			return null;

		int hostEnd = url.length();
		for (int i = schemeEnd; i < url.length(); i++)
		{
			char c = url.charAt(i);
			if ('/' == c || '?' == c || '#' == c)
			{
				hostEnd = i;
				break;
			}
		}

		String authority = url.substring(schemeEnd, hostEnd);

		// userinfo - "https://www.example-site.com@evil.example.com/" is a URL whose host is
		// evil.example.com, and reading the part before the '@' as the host is the classic way to be
		// fooled by one
		int at = authority.lastIndexOf('@');
		if (-1 < at)
			authority = authority.substring(at + 1);

		int portIdx = authority.lastIndexOf(':');
		if (-1 < portIdx && -1 == authority.indexOf(']')) // strip :port, keep IPv6 literals intact
			authority = authority.substring(0, portIdx);

		return (0 < authority.length()) ? authority : null;
	}

	/**
	 * Swaps the host of an absolute URL, leaving scheme, port, path, query and fragment alone. The
	 * host is matched at its exact position rather than by string replacement, so a hostname that
	 * also occurs in the path or query is untouched.
	 */
	private static String replaceHost(String url, String host, String replacement)
	{
		int idx = url.toLowerCase().indexOf(host.toLowerCase());
		if (-1 == idx)
			return url;

		return url.substring(0, idx) + replacement + url.substring(idx + host.length());
	}

	private static String decode(String value)
	{
		try {
			return java.net.URLDecoder.decode(value, "UTF-8");
		} catch (Exception e) {
			return value; // malformed %-escape: treat it as opaque, which means hostOf() returns null
		}
	}

	private static String encode(String value)
	{
		try {
			return java.net.URLEncoder.encode(value, "UTF-8");
		} catch (Exception e) {
			return value;
		}
	}

	/**
	 * One WARN per rule/host pair, not per request. See MAX_REMEMBERED_WARNINGS.
	 */
	private void warnOnce(GuardRule rule, String host, String message)
	{
		String key = rule.getName() + "#" + host.toLowerCase();

		if (!warnedRedirectHosts.add(key))
			return;

		if (MAX_REMEMBERED_WARNINGS < warnedRedirectHosts.size())
			warnedRedirectHosts.clear(); // start over rather than grow without bound

		logger.warn("Guard rule '" + rule.getName() + "': " + message);
	}

	private void close(java.io.Closeable closeable)
	{
		if (null == closeable)
			return;

		try {
			closeable.close();
		} catch (IOException e) { }
	}

}
