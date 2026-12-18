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
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import jakarta.servlet.http.HttpServletRequest;

import org.frontcache.FCConfig;
import org.frontcache.core.Cidr;
import org.frontcache.core.CidrSet;
import org.frontcache.core.EdgeToken;
import org.frontcache.core.EvidenceCookies;
import org.frontcache.core.FCHeaders;
import org.frontcache.core.RequestContext;
import org.frontcache.core.TlsFingerprint;
import org.frontcache.guard.ratelimit.RateLimitPredicate;
import org.frontcache.guard.ratelimit.RateLimitSpec;

/**
 * Parses a single predicate expression from guard-rules.conf into a {@link GuardPredicate}.
 *
 * Grammar (see docs/guard-getting-started.md):
 *
 *   [!] host:ip
 *   [!] host~&lt;regex&gt;
 *   [!] ua~&lt;regex&gt;
 *   [!] ua-contains:&lt;literal&gt;        (case-insensitive)
 *   [!] client-ip:&lt;cidr|address|@file&gt;
 *   [!] uri~&lt;regex&gt;
 *   [!] query~&lt;regex&gt;
 *   [!] url~&lt;regex&gt;
 *   [!] method:&lt;GET|POST|...&gt;
 *   [!] client-type:&lt;bot|guest&gt;
 *   [!] cookie:&lt;name&gt;
 *   [!] cookie-hmac:&lt;name&gt;               (a valid, unexpired evidence cookie - see EvidenceCookies)
 *   [!] header:&lt;name&gt;[~&lt;regex&gt;]
 *   [!] request-type:&lt;toplevel|include|include-async&gt;
 *   [!] edge-token                        (carries this node's front-cache.edge-token; guard-rules.conf only)
 *   [!] ext:&lt;name&gt;[:&lt;argument&gt;]           (a started plugin's predicate - see ExtPredicate)
 *   [!] ja4:&lt;pattern&gt;[,&lt;pattern&gt;...]       (the visitor's TLS fingerprint - see TlsFingerprint, Ja4Pattern)
 *   [!] ja4:@&lt;file&gt;                    (patterns, one per line; @lists/... is a live list)
 *   [!] ja4~&lt;regex&gt;                    (find() over the 36-character normalised JA4)
 *       rate:&lt;limit&gt;/&lt;window&gt; [bucket=&lt;name&gt;] [scope=&lt;toplevel|all&gt;] [key=&lt;key&gt;] [count-if=&lt;outcome&gt;]
 *                                         [cost=request|origin-time]   (never negated; RateKey, RateOutcome; with
 *                                         cost=origin-time the limit is a time, e.g. rate:20s/1m)
 *
 * Regexes are compiled once, here, and matched with find() semantics - the same behaviour as
 * dynamic-urls.conf patterns.
 */
public class GuardPredicateFactory {

	/**
	 * Which config file a predicate is being parsed for. The grammar is shared; two predicates are
	 * not.
	 *
	 * <ul>
	 * <li>{@code client-type:} is refused in {@link #BOTS} because it is circular - classification
	 *     computes the value that predicate reads.</li>
	 * <li>{@code rate:} is refused in {@link #BOTS} because it counts. Classification runs for every
	 *     request including every include, before the guard rules, so metering there would spend a
	 *     visitor's budget once per fragment of their page. Rate-based reactions belong in
	 *     guard-rules.conf, which can read the classification back through {@code client-type:}.</li>
	 * </ul>
	 */
	public enum Scope {
		GUARD("guard-rules.conf"),
		BOTS("bots.conf");

		private final String file;

		private Scope(String file) {
			this.file = file;
		}

		public String getFile() {
			return file;
		}
	}

	/**
	 * Query strings are attacker-controlled and unbounded; a pathological one can make an
	 * innocent-looking regex backtrack for a long time on the request thread. Match against at most
	 * this many characters - anything longer is already handled by the uri-too-long guard.
	 */
	static final int MAX_MATCH_LENGTH = 8192;

	private static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(GuardPredicateFactory.class);

	private static final Pattern IPV4 = Pattern.compile("^\\d{1,3}(?:\\.\\d{1,3}){3}$");

	private static final String EDGE_TOKEN = "edge-token";

	private static final String JA4 = "ja4";

	private GuardPredicateFactory() {
	}

	/**
	 * @param expression single predicate as written in the config, e.g. "!cookie:hruc"
	 * @return compiled predicate
	 * @throws GuardConfigException on unknown predicate type or invalid regex
	 */
	public static GuardPredicate parse(String expression)
	{
		return parse(expression, Scope.GUARD);
	}

	/**
	 * @param expression single predicate as written in the config, e.g. "!cookie:hruc"
	 * @param scope      which file it came from - see {@link Scope}
	 * @return compiled predicate
	 * @throws GuardConfigException on unknown predicate type or invalid regex
	 */
	public static GuardPredicate parse(String expression, Scope scope)
	{
		return parse(expression, scope, org.frontcache.bots.VisitorTypes.active());
	}

	/**
	 * @param visitorTypes the vocabulary {@code client-type:} is checked against - the node's loaded one, or, for a
	 *                     validator with no node (the portal), the declarations of the bots.conf beside the rules
	 */
	public static GuardPredicate parse(String expression, Scope scope, org.frontcache.bots.VisitorTypes visitorTypes)
	{
		String expr = (null != expression) ? expression.trim() : "";
		if (0 == expr.length())
			throw new GuardConfigException("empty predicate");

		boolean negated = false;
		if (expr.startsWith("!"))
		{
			negated = true;
			expr = expr.substring(1).trim();
		}

		GuardPredicate predicate = parsePositive(expr, scope, visitorTypes);

		if (!negated)
			return predicate;

		// A counting predicate cannot be negated: "!rate:" would read as admission control, would
		// count on the ALLOWED path, and would then let evaluation continue past it.
		if (predicate instanceof RateLimitPredicate)
			throw new GuardConfigException("rate predicate cannot be negated in '!" + expr
					+ "' - write the rule around the over-limit case and use an 'allow' rule above it for exemptions");

		final GuardPredicate delegate = predicate;
		final String described = "!" + delegate.describe();
		return new GuardPredicate() {
			@Override
			public boolean test(RequestContext context) {
				return !delegate.test(context);
			}

			@Override
			public String describe() {
				return described;
			}

			@Override
			public ExtPredicate pluginPredicate() {
				return delegate.pluginPredicate();
			}

			@Override
			public boolean mayHaveNoAnswer() {
				return delegate.mayHaveNoAnswer();
			}

			@Override
			public String readsScore() {
				return delegate.readsScore();
			}

			@Override
			public boolean namesAddress(String address) {
				return delegate.namesAddress(address);
			}

			// a negated ja4 predicate exempts the requests whose stack is NOT a listed one - not anyone's to claim
		};
	}

	private static GuardPredicate parsePositive(String expr, Scope scope, org.frontcache.bots.VisitorTypes visitorTypes)
	{
		// The one predicate that takes no argument: it asks about the hop, not about the request's
		// content. Checked first, so the type:value / type~regex parsing below never sees it.
		if (EDGE_TOKEN.equals(expr) || expr.startsWith(EDGE_TOKEN + ":") || expr.startsWith(EDGE_TOKEN + "~"))
			return parseEdgeToken(expr, scope);

		int tilde = expr.indexOf('~');
		int colon = expr.indexOf(':');

		// type~regex  (no colon before the tilde)
		if (-1 < tilde && (-1 == colon || colon > tilde))
		{
			String type = expr.substring(0, tilde).trim();
			String regex = expr.substring(tilde + 1).trim();
			Pattern pattern = compile(regex, expr);

			switch (type)
			{
			case "host":
				return regexPredicate(expr, pattern, ctx -> ctx.getFrontCacheHost());
			case "ua":
				// sugar for header:User-Agent~<regex>, which bots.conf writes on most of its lines.
				// Reads the memoized value rather than the header, so a recycled request degrades to
				// "no user agent" instead of throwing.
				return regexPredicate(expr, pattern, ctx -> ctx.getUserAgent());
			case "uri":
				return regexPredicate(expr, pattern, ctx -> ctx.getRequestURI());
			case "query":
				return regexPredicate(expr, pattern, ctx -> ctx.getRequestQueryString());
			case "url":
				return regexPredicate(expr, pattern, ctx -> GuardAction.requestURL(ctx));
			case JA4:
				return fingerprintPredicate(expr, ja4 -> pattern.matcher(ja4).find());
			default:
				throw new GuardConfigException("unknown predicate '" + type + "' in '" + expr + "'");
			}
		}

		if (-1 == colon)
			throw new GuardConfigException("malformed predicate '" + expr + "' (expected type:value or type~regex)");

		String type = expr.substring(0, colon).trim();
		String arg = expr.substring(colon + 1).trim();

		switch (type)
		{
		case "host":
			if (!"ip".equals(arg))
				throw new GuardConfigException("unknown host predicate '" + arg + "' in '" + expr + "' (only host:ip is supported)");
			return simplePredicate(expr, ctx -> isIpLiteral(ctx.getFrontCacheHost()));

		case "method":
		{
			final String method = arg.toUpperCase();
			return simplePredicate(expr, ctx -> {
				HttpServletRequest request = ctx.getRequest();
				return (null != request) && method.equals(request.getMethod());
			});
		}

		case "client-type":
		{
			if (Scope.BOTS == scope)
				throw new GuardConfigException("'" + expr + "' cannot be used in " + scope.getFile()
						+ " - classification is what computes the client type, so a rule reading it here is circular."
						+ " Write the classification here and the reaction in guard-rules.conf");

			// is-a: a request is its visitor type and that type's root, so client-type:guest keeps matching every
			// type 'like guest' and no existing rule loses part of its population. "Plain guests" is a negation:
			// client-type:guest ; !client-type:customer.
			final String name = arg.toLowerCase(java.util.Locale.ROOT);
			org.frontcache.bots.VisitorTypes types = visitorTypes;
			if (!types.isKnown(name))
				throw new GuardConfigException("'" + expr + "' names no visitor type this node knows - expected "
						+ types.describeKnown() + ", or a type bots.conf declares with '"
						+ org.frontcache.bots.VisitorTypes.DIRECTIVE + " " + name + " like <bot|guest>'"
						+ ("browser".equals(name) ? " ('browser' was renamed to 'guest' in 2.9.0)" : ""));
			return simplePredicate(expr, ctx -> org.frontcache.bots.VisitorTypes.isA(ctx.getVisitorType(), ctx.getClientType(), name));
		}

		case "ua-contains":
		{
			// The bare-keyword form of bots.conf. Case-INSENSITIVE as of 2.9.0: the pre-2.9.0
			// String.contains() meant a file listing 'Googlebot' did not match 'googlebot/2.1',
			// which was a latent bug rather than a contract.
			if (0 == arg.length())
				throw new GuardConfigException("ua-contains predicate needs a value in '" + expr + "'");

			final String needle = arg.toLowerCase();
			return simplePredicate(expr, ctx -> {
				String userAgent = ctx.getUserAgent();
				return (null != userAgent) && cap(userAgent).toLowerCase().contains(needle);
			});
		}

		case "client-ip":
		{
			if (arg.startsWith("@") && LiveLists.isLive(arg.substring(1).trim()))
			{
				// a list under conf/lists/: read through LiveLists, so a plugin's writeList reaches this rule at once
				checkConfPath(arg.substring(1).trim(), expr);
				final LiveLists.LiveList list = LiveLists.addresses(arg.substring(1).trim(), expr);
				return addressPredicate(expr, list::contains, ctx -> list.contains(ctx.getResolvedClientIP()));
			}

			// indexed: the address is parsed once and looked up, not compared with every block of an @file
			final CidrSet blocks = CidrSet.of(parseClientIpArgument(arg, expr));
			return addressPredicate(expr, blocks::contains, ctx -> {
				// Resolved through ClientIpResolver, NOT FCUtils.getClientIP(): the latter believes
				// thirteen client-supplied headers, so a client could put itself inside any block
				// named here just by sending one.
				String address = ctx.getResolvedClientIP();
				if (null == address)
					return false; // undecidable (recycled request, no trusted proxy answer) - never a match

				return blocks.contains(address);
			});
		}

		case "cookie":
		{
			final String cookieName = arg;
			if (0 == cookieName.length())
				throw new GuardConfigException("cookie predicate needs a name in '" + expr + "'");
			return simplePredicate(expr, ctx -> ctx.getCookieNames().contains(cookieName));
		}

		case "cookie-hmac":
			return parseCookieHmac(arg, expr);

		case JA4:
			return parseJa4(arg, expr);

		case "ext":
			// a plugin's predicate (E3): the name and argument here, the plugin's own parse once plugins have started
			return ExtPredicate.parse(arg, expr);

		case "request-type":
		{
			// toplevel | include | include-async - set by FrontCacheEngine.init() from the
			// X-Frontcache-Request-Id / X-Frontcache-Include-Level headers
			final String requestType = arg;
			if (0 == requestType.length())
				throw new GuardConfigException("request-type predicate needs a value in '" + expr
						+ "' (" + FCHeaders.COMPONENT_TOPLEVEL + ", " + FCHeaders.COMPONENT_INCLUDE
						+ " or " + FCHeaders.COMPONENT_ASYNC_INCLUDE + ")");
			return simplePredicate(expr, ctx -> requestType.equals(ctx.getRequestType()));
		}

		case "score":
			if (Scope.BOTS == scope)
				throw new GuardConfigException("'" + expr + "' cannot be used in " + scope.getFile()
						+ " - a score is added to by guard rules, which run after classification. Read it in guard-rules.conf");
			return ScorePredicate.parse(arg, expr);

		case "rate":
			if (Scope.BOTS == scope)
				throw new GuardConfigException("'" + expr + "' cannot be used in " + scope.getFile()
						+ " - it counts, and classification runs for every request including every include,"
						+ " so it would spend a visitor's budget once per fragment of their page."
						+ " Put the rate rule in guard-rules.conf and select on client-type: there");

			// The bucket defaults to the rule name, which is not known here - GuardRuleParser binds
			// it (and resolves the limiter) once it has parsed the whole line.
			return new RateLimitPredicate(RateLimitSpec.parse(arg, expr));

		case "header":
		{
			// header:<name> or header:<name>~<regex>
			int headerTilde = arg.indexOf('~');
			checkNotFingerprintHeader((-1 == headerTilde) ? arg : arg.substring(0, headerTilde), expr);
			if (-1 == headerTilde)
			{
				final String headerName = arg;
				return simplePredicate(expr, ctx -> null != header(ctx, headerName));
			}

			final String headerName = arg.substring(0, headerTilde).trim();
			final Pattern pattern = compile(arg.substring(headerTilde + 1).trim(), expr);
			return simplePredicate(expr, ctx -> {
				String value = header(ctx, headerName);
				return (null != value) && pattern.matcher(cap(value)).find();
			});
		}

		default:
			throw new GuardConfigException("unknown predicate '" + type + "' in '" + expr + "'");
		}
	}

	/**
	 * {@code edge-token}: the request carried this node's {@code front-cache.edge-token}, i.e. it came
	 * from a Frontcache of the same chain rather than straight from a client. Written negated on a
	 * second-layer node - {@code !edge-token} is "reached me directly". See {@link EdgeToken}.
	 *
	 * Refused, so the rule is skipped with an ERROR like any other unparseable rule, in two cases:
	 *
	 * <ul>
	 * <li>On a node with no token. {@code !edge-token} would then match EVERY request - the edge's
	 *     included - and a rule meant to send direct traffic back to the main route would send all of
	 *     it, which on a second layer is a redirect loop through the edge. Refusing is also what makes
	 *     the console's Save refuse such a file, since {@code ConfigFileValidator} parses through
	 *     here.</li>
	 * <li>In bots.conf. The token identifies the hop, not the visitor, and the client type is about
	 *     the visitor - an edge's request is classified on what the edge propagates, not on the fact
	 *     that it came from an edge.</li>
	 * </ul>
	 */
	private static GuardPredicate parseEdgeToken(String expr, Scope scope)
	{
		if (!EDGE_TOKEN.equals(expr))
			throw new GuardConfigException("'" + expr + "' takes no argument - write '" + EDGE_TOKEN + "' or '!"
					+ EDGE_TOKEN + "'");

		if (Scope.BOTS == scope)
			throw new GuardConfigException("'" + expr + "' cannot be used in " + scope.getFile()
					+ " - it identifies the hop a request came through, not the visitor; put it in guard-rules.conf");

		if (!EdgeToken.isConfigured())
			throw new GuardConfigException("'" + expr + "' needs " + EdgeToken.EDGE_TOKEN_PROPERTY + " in frontcache.properties"
					+ " - without a token no request carries one, so '!" + EDGE_TOKEN + "' would match every request");

		return simplePredicate(expr, ctx -> ctx.isEdgeTokenValid());
	}

	/**
	 * {@code cookie-hmac:<name>}: the request carries a cookie of that name whose value the node's secret signed and
	 * whose expiry is ahead - evidence a client cannot produce, unlike {@code cookie:<name>}, which any client can set.
	 * What a guard rule exempts or favours on a cookie must be decided by this one. In both files; see
	 * {@link EvidenceCookies} for the value's format.
	 *
	 * Refused, so the rule is skipped with an ERROR, on a node with no usable
	 * {@value EvidenceCookies#SECRET_PROPERTY}: nothing could verify, and a predicate that is silently always false
	 * makes {@code !cookie-hmac:} match everyone - a challenge for every visitor, forever.
	 */
	private static GuardPredicate parseCookieHmac(String name, String expr)
	{
		if (0 == name.length())
			throw new GuardConfigException("cookie-hmac predicate needs a cookie name in '" + expr + "'");
		if (!EvidenceCookies.NAME.matcher(name).matches())
			throw new GuardConfigException("'" + name + "' is not a cookie name in '" + expr + "'");
		if (!EvidenceCookies.isConfigured())
			throw new GuardConfigException("'" + expr + "' needs " + EvidenceCookies.SECRET_PROPERTY + " ("
					+ EvidenceCookies.MIN_SECRET_LENGTH + " characters or more) in frontcache.properties - without a"
					+ " secret no cookie can be verified, so '!" + expr + "' would match every request");

		return simplePredicate(expr, ctx -> EvidenceCookies.holds(ctx, name));
	}

	/**
	 * Parses the argument of a {@code client-ip:} predicate: one or more comma-separated blocks, or
	 * {@code @<file>} naming a list under FRONTCACHE_HOME/conf.
	 *
	 * The file form exists because published crawler ranges are hundreds of CIDRs, refreshed by the
	 * vendor: inlining them makes the rules file unreadable and puts an ops cron job inside a file
	 * humans edit. One block per line, '#' comments and blank lines skipped.
	 *
	 * A file that is missing, empty or entirely unparseable fails THIS RULE at load time. That is
	 * deliberate: a client-ip rule with nothing in it silently matches nothing, and a rule that
	 * silently matches nothing is worse than a rule the log says was skipped.
	 */
	private static List<Cidr> parseClientIpArgument(String arg, String expr)
	{
		if (0 == arg.length())
			throw new GuardConfigException("client-ip predicate needs an address, a CIDR block or @file in '" + expr + "'");

		if (!arg.startsWith("@"))
		{
			List<Cidr> blocks = new ArrayList<Cidr>();
			for (String token : arg.split(","))
			{
				String trimmed = token.trim();
				if (0 == trimmed.length())
					continue;

				Cidr block = Cidr.parse(trimmed);
				if (null == block)
					throw new GuardConfigException("'" + trimmed + "' is not an address or CIDR block in '" + expr
							+ "' - expected e.g. 203.0.113.7 or 66.249.64.0/19");

				blocks.add(block);
			}

			if (blocks.isEmpty())
				throw new GuardConfigException("client-ip predicate needs an address, a CIDR block or @file in '" + expr + "'");

			return blocks;
		}

		return loadClientIpFile(arg.substring(1).trim(), expr);
	}

	private static List<Cidr> loadClientIpFile(String name, String expr)
	{
		checkConfPath(name, expr);

		List<Cidr> blocks = new ArrayList<Cidr>();
		InputStream is = null;
		BufferedReader reader = null;

		try {
			// FCConfig.getConfigInputStream() signals "file absent" by THROWING - hence the catch of
			// Exception rather than IOException, the same trap the IO servlet's readConfigFile has.
			is = FCConfig.getConfigInputStream(name);
			if (null == is)
				throw new GuardConfigException("can't read conf/" + name + " named by '" + expr + "'");

			reader = new BufferedReader(new InputStreamReader(is, "UTF-8"));
			String line;
			int lineNumber = 0;
			while (null != (line = reader.readLine()))
			{
				lineNumber++;
				String trimmed = line.trim();
				if (0 == trimmed.length() || trimmed.startsWith("#"))
					continue;

				Cidr block = Cidr.parse(trimmed);
				if (null == block)
				{
					// one bad line does not void the list - but it is never silent
					logger.error("Ignoring unparseable entry '" + trimmed + "' (conf/" + name + ":" + lineNumber
							+ ") named by '" + expr + "' - expected an address or address/prefix");
					continue;
				}

				blocks.add(block);
			}
		} catch (GuardConfigException e) {
			throw e;
		} catch (Exception e) {
			throw new GuardConfigException("can't read conf/" + name + " named by '" + expr + "': " + e.getMessage(), e);
		} finally {
			close(reader);
			close(is);
		}

		if (blocks.isEmpty())
			throw new GuardConfigException("conf/" + name + " named by '" + expr + "' holds no usable address blocks"
					+ " - a client-ip rule with an empty list matches nothing, silently");

		return blocks;
	}

	/**
	 * A config file names a list to read, not a capability to read the filesystem: the name is resolved under
	 * FRONTCACHE_HOME/conf by FCConfig, so anything that could climb out of it is refused before it gets there.
	 */
	private static void checkConfPath(String name, String expr)
	{
		if (0 == name.length() || name.startsWith("/") || name.startsWith("\\")
				|| -1 < name.indexOf("..") || -1 < name.indexOf(':') || -1 < name.indexOf('\\'))
			throw new GuardConfigException("'@" + name + "' in '" + expr
					+ "' must be a plain path under FRONTCACHE_HOME/conf, e.g. @bot-networks/googlebot.txt");
	}

	private static void close(java.io.Closeable closeable)
	{
		if (null == closeable)
			return;

		try {
			closeable.close();
		} catch (Exception e) { /* ignored */ }
	}

	/**
	 * {@code ja4:<pattern>[,<pattern>...]} or {@code ja4:@<file>} - the visitor's TLS fingerprint ({@link TlsFingerprint})
	 * against JA4 patterns ({@link Ja4Pattern}). A file under {@code conf/lists/} is a live list
	 * ({@link LiveLists#fingerprints}); any other is read here, and refused when missing or empty, as a
	 * {@code client-ip:@file} is. Allowed in both files: it counts nothing.
	 */
	private static GuardPredicate parseJa4(String arg, String expr)
	{
		if (0 == arg.length())
			throw new GuardConfigException("ja4 predicate needs a JA4 pattern or @file in '" + expr + "'");

		if (arg.startsWith("@"))
		{
			String name = arg.substring(1).trim();
			checkConfPath(name, expr);
			if (LiveLists.isLive(name))
			{
				final LiveLists.LiveList list = LiveLists.fingerprints(name, expr);
				return fingerprintPredicate(expr, list::matchesFingerprint);
			}
			final Ja4Pattern.PatternSet patterns = loadJa4File(name, expr);
			return fingerprintPredicate(expr, patterns::matches);
		}

		List<Ja4Pattern> patterns = new ArrayList<Ja4Pattern>();
		for (String token : arg.split(","))
		{
			if (0 == token.trim().length())
				continue;
			try {
				patterns.add(Ja4Pattern.parse(token));
			} catch (IllegalArgumentException e) {
				throw new GuardConfigException(e.getMessage() + " in '" + expr + "'");
			}
		}
		if (patterns.isEmpty())
			throw new GuardConfigException("ja4 predicate needs a JA4 pattern or @file in '" + expr + "'");

		final Ja4Pattern.PatternSet set;
		try {
			set = Ja4Pattern.PatternSet.of(patterns);
		} catch (IllegalArgumentException e) {
			throw new GuardConfigException(e.getMessage() + " in '" + expr + "'");
		}
		return fingerprintPredicate(expr, set::matches);
	}

	private static Ja4Pattern.PatternSet loadJa4File(String name, String expr)
	{
		List<Ja4Pattern> patterns = new ArrayList<Ja4Pattern>();
		try (InputStream is = FCConfig.getConfigInputStream(name)) {
			if (null == is)
				throw new GuardConfigException("can't read conf/" + name + " named by '" + expr + "'");
			BufferedReader reader = new BufferedReader(new InputStreamReader(is, "UTF-8"));
			String line;
			int lineNumber = 0;
			while (null != (line = reader.readLine()))
			{
				lineNumber++;
				String trimmed = line.trim();
				if (0 == trimmed.length() || trimmed.startsWith("#"))
					continue;
				try {
					patterns.add(Ja4Pattern.parse(trimmed));
				} catch (IllegalArgumentException e) {
					logger.error("Ignoring entry (conf/" + name + ":" + lineNumber + ") named by '" + expr + "': "
							+ e.getMessage());
				}
			}
		} catch (GuardConfigException e) {
			throw e;
		} catch (Exception e) {
			// FCConfig.getConfigInputStream() signals "file absent" by throwing
			throw new GuardConfigException("can't read conf/" + name + " named by '" + expr + "': " + e.getMessage(), e);
		}

		if (patterns.isEmpty())
			throw new GuardConfigException("conf/" + name + " named by '" + expr + "' holds no usable JA4 patterns"
					+ " - a ja4 rule with an empty list matches nothing, silently");
		try {
			return Ja4Pattern.PatternSet.of(patterns);
		} catch (IllegalArgumentException e) {
			throw new GuardConfigException("conf/" + name + " named by '" + expr + "': " + e.getMessage());
		}
	}

	/**
	 * A {@code ja4} predicate: <b>no answer</b> ({@link PredicateUndecided#NO_VALUE}) unless the request's fingerprint
	 * is {@link TlsFingerprint.State#PRESENT} - so a rule naming one does not match, negated or not, for a plain-HTTP
	 * request, an include, a node whose terminator does not fingerprint, and a client that sent its own header.
	 * {@code !ja4~...} is "has a fingerprint, and it is not this one", never "or has none": a predicate that answered
	 * false on absence would make every negated rule match the whole site the day the terminator stops fingerprinting.
	 */
	private static GuardPredicate fingerprintPredicate(String described, java.util.function.Predicate<String> test)
	{
		return new GuardPredicate() {
			@Override
			public boolean test(RequestContext context) {
				String ja4 = context.getTlsFingerprint();
				if (null == ja4)
					throw PredicateUndecided.NO_VALUE;
				return test.test(ja4);
			}

			@Override
			public String describe() {
				return described;
			}

			@Override
			public boolean mayHaveNoAnswer() {
				return true;
			}

			@Override
			public boolean isFingerprintExemption() {
				return true;
			}
		};
	}

	/**
	 * {@code header:} on the configured fingerprint header is refused: it would read the raw value - a client's, when
	 * the peer is not trusted - one predicate away from {@code ja4:}, which reads it only from a trusted proxy.
	 */
	private static void checkNotFingerprintHeader(String name, String expr)
	{
		if (TlsFingerprint.isFingerprintHeader(name))
			throw new GuardConfigException("'" + expr + "' reads " + name + ", the header this node reads the TLS"
					+ " fingerprint from (" + TlsFingerprint.HEADER_PROPERTY + ") - a header any client can send;"
					+ " write ja4:<pattern> or ja4~<regex>, which read it only from a trusted proxy");
	}

	/**
	 * A Host that is an IP literal rather than a name: scanners address the node directly, real
	 * clients arrive through DNS. Covers IPv4 (160.202.254.65) and IPv6 (the servlet container
	 * strips the brackets, so "0:0:0:0:0:0:0:1" arrives as-is).
	 */
	static boolean isIpLiteral(String host)
	{
		if (null == host || 0 == host.length())
			return false;

		if (-1 < host.indexOf(':'))  // IPv6 literal - a DNS name can never contain ':'
			return true;

		return IPV4.matcher(host).matches();
	}

	private static String header(RequestContext context, String name)
	{
		HttpServletRequest request = context.getRequest();
		if (null == request)
			return null;

		try {
			return request.getHeader(name);
		} catch (Exception e) {
			return null; // recycled request (async include) - undecidable, treat as absent
		}
	}

	private static String cap(String value)
	{
		if (null == value)
			return "";

		return (value.length() > MAX_MATCH_LENGTH) ? value.substring(0, MAX_MATCH_LENGTH) : value;
	}

	private interface ContextValue {
		String get(RequestContext context);
	}

	private interface ContextTest {
		boolean test(RequestContext context);
	}

	private static GuardPredicate regexPredicate(String described, Pattern pattern, ContextValue value)
	{
		return new GuardPredicate() {
			@Override
			public boolean test(RequestContext context) {
				String v = value.get(context);
				return (null != v) && pattern.matcher(cap(v)).find();
			}

			@Override
			public String describe() {
				return described;
			}
		};
	}

	/** A {@code client-ip:} predicate - one that can say whether its blocks hold an address ({@link GuardPredicate#namesAddress}). */
	private static GuardPredicate addressPredicate(String described, java.util.function.Predicate<String> holds, ContextTest test)
	{
		return new GuardPredicate() {
			@Override
			public boolean test(RequestContext context) {
				return test.test(context);
			}

			@Override
			public String describe() {
				return described;
			}

			@Override
			public boolean namesAddress(String address) {
				return null != address && holds.test(address);
			}
		};
	}

	private static GuardPredicate simplePredicate(String described, ContextTest test)
	{
		return new GuardPredicate() {
			@Override
			public boolean test(RequestContext context) {
				return test.test(context);
			}

			@Override
			public String describe() {
				return described;
			}
		};
	}

	private static Pattern compile(String regex, String expr)
	{
		try {
			return Pattern.compile(regex);
		} catch (PatternSyntaxException e) {
			throw new GuardConfigException("invalid regex in '" + expr + "': " + e.getMessage(), e);
		}
	}

}
