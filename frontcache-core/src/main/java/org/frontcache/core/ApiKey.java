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
package org.frontcache.core;

import java.util.concurrent.atomic.AtomicBoolean;

import org.frontcache.FCConfig;
import org.frontcache.management.ManagementKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.servlet.http.HttpServletRequest;

/**
 * The {@code front-cache.api-key} check, in one place.
 *
 * This is the management API's <b>only</b> access control - the thing that decides whether a caller
 * may invalidate a cache, dump its keys or read its metrics. There used to be a
 * {@code front-cache.management.port} check in front of it, which was never a boundary: it compared
 * the port the caller ADDRESSED, taken from the Host header. It is gone; restricting which connector
 * answers management traffic is the reverse proxy's job.
 *
 * Extracted because there was one implementation in {@code FrontCacheIOServlet} and a second endpoint
 * needed the same rule, and two implementations of one security check is one too many - the copy is
 * always the one that goes stale.
 *
 * <h2>The property was {@code front-cache.site-key} through 2.8</h2>
 *
 * Renamed, with NO fallback to the old name: a node whose {@code frontcache.properties} still says
 * {@code front-cache.site-key} reads no key at all and comes up with its management API, dashboard
 * stream and {@code /fc-metrics} OPEN. Rename the property when you upgrade. The credential on the
 * wire did not change, so callers - agent, console, peer nodes, Prometheus - need no coordination
 * with this; only the node's own config file does.
 *
 * <h2>{@code Authorization: Bearer <api-key>} is the way to send it</h2>
 *
 * One form, everywhere: the agent, the console, {@code FrontCacheClient}, node-to-node replication and
 * a Prometheus scrape all use it. It is a standard scheme with standard tooling, and it is the only
 * form <b>Prometheus can send at all</b> - a scrape_config offers basic_auth, authorization and
 * oauth2, and no way to set an arbitrary header - which is what settled the choice between the two.
 *
 * <h2>The legacy {@code x-frontcache-site-key} header, for one release</h2>
 *
 * That header was the Frontcache convention through 2.6 and is still accepted, deprecated, with a
 * warning naming the caller. It cannot simply be dropped: {@code frontcache-agent} is a published
 * artifact embedded in customer applications, the console is deployed separately from the fleet, and
 * nodes replicate to each other - so at any moment some caller is older than the node it is calling,
 * and a node that refused the old header would break all of them on upgrade rather than at a time
 * anyone chose. Same treatment {@code get-hystrix-configs} got in 2.7. Remove once every supported
 * caller is 2.7 or later.
 *
 * <h2>The SSE stream's check is stricter, on purpose</h2>
 *
 * {@code FCUtils.isAuthorizedApiKeyHeader} - used by {@code FcSampleSseServlet} - is a third spelling
 * of this, and it is NOT the same rule: it refuses a request when the node is not keyed at all, where
 * this returns true. Folding them together would have to pick one of those, and both directions are a
 * behaviour change on somebody's node - the stream would open where it is closed today, or the
 * management API would close where it is open. Left as it is, and written down here, because the
 * difference is invisible at both call sites. As of 2.17.0 both go through the same authentication
 * ({@code ManagementGate}, the stream needing {@code read}), which ended the stream's
 * {@code String.equals} against a copy of the key taken at engine init.
 *
 * <h2>Read per request</h2>
 *
 * Rather than cached at servlet init, so that reloading a node's configuration changes the key that is
 * actually enforced. A property read per management request costs nothing measurable.
 *
 * <h2>Named keys (2.17.0)</h2>
 *
 * {@code conf/management-keys.conf} adds named, scoped keys beside this one ({@link ManagementKeys}); this key is
 * the {@code master} key, every scope. The three rules here keep their three answers on a node with no keys file -
 * {@code ApiKeyTest} is the upgrade test - and become questions asked of {@link ManagementKeys} on a node with one:
 *
 * <ul>
 * <li><b>The node is keyed when this property is set OR the keys file exists</b> ({@link #isConfigured()}) - the
 * file's existence, never its parsing, so a typo in it cannot open a node with no master key.</li>
 * <li>{@link #isAuthorized} and {@link #isAuthorizedToWrite} accept any valid key, master or named; WHICH call a key
 * may make is the scope gate's ({@code ManagementGate}, {@code ScopeTable}).</li>
 * <li>{@code front-cache.api-key.previous} is accepted beside a current key - the edge token's rotation - and
 * ignored with a WARN without one.</li>
 * <li>The deprecated {@code x-frontcache-site-key} header carries {@code master} and nothing else.</li>
 * </ul>
 */
public class ApiKey {

	/** Public so a refusal message can name the property the operator has to set. */
	public static final String API_KEY_PROPERTY = "front-cache.api-key";

	/** Accepted beside {@link #API_KEY_PROPERTY}, never instead of it - a rolling rotation of {@code master}. */
	public static final String PREVIOUS_API_KEY_PROPERTY = "front-cache.api-key.previous";

	private static final String BEARER = "Bearer ";

	private static final Logger logger = LoggerFactory.getLogger(ApiKey.class);

	/** Package-private so a test can assert the warning fires, and fires once. */
	static final AtomicBoolean legacyHeaderLogged = new AtomicBoolean(false);

	private ApiKey() { }

	/** @return the configured API key, or "" when the node has none */
	public static String configured()
	{
		String key = FCConfig.getProperty(API_KEY_PROPERTY, "");
		return (null == key) ? "" : key.trim();
	}

	/** @return {@code master}'s previous value, accepted during a rotation, or "" */
	public static String previous()
	{
		String key = FCConfig.getProperty(PREVIOUS_API_KEY_PROPERTY, "");
		return (null == key) ? "" : key.trim();
	}

	/**
	 * @return true when this node is keyed: it has an API key, or a {@code conf/management-keys.conf} (which
	 *         keys it whatever it parses to). When it is neither, the management API has no access control
	 *         at all.
	 */
	public static boolean isConfigured()
	{
		return configured().length() > 0 || ManagementKeys.get().present();
	}

	/**
	 * @param request the inbound request
	 * @return true when the request carries a valid key of this node - its API key or a named key - or when
	 *         the node is not keyed (the historical default - an unconfigured node is open, and says so at
	 *         startup rather than refusing traffic on upgrade)
	 */
	public static boolean isAuthorized(HttpServletRequest request)
	{
		if (!isConfigured())
			return true;

		return null != authenticate(request).grant();
	}

	/**
	 * Who the request's credential is: a grant (master or a named key), or none.
	 *
	 * @param request the inbound request
	 */
	public static ManagementKeys.Authentication authenticate(HttpServletRequest request)
	{
		Presented presented = presentedCredential(request);
		if (null == presented)
			return ManagementKeys.get().authenticate(null, false, null);

		return ManagementKeys.get().authenticate(presented.credential(), presented.legacy(), peer(request));
	}

	/** The caller's address as the node resolves it (trusted proxies honoured) - for reports and logs only. */
	public static String peer(HttpServletRequest request)
	{
		if (null == request)
			return null;
		try {
			return ClientIpResolver.getInstance().resolve(request);
		} catch (RuntimeException e) {
			return request.getRemoteAddr();
		}
	}

	/**
	 * The stricter rule, for management calls that WRITE.
	 *
	 * <h2>Why an un-keyed node is refused here and allowed by {@link #isAuthorized}</h2>
	 *
	 * An un-keyed node is open, deliberately, and that is tolerable for reads and for cache
	 * invalidation. Accepting arbitrary content into conf/guard-rules.conf (redirects, rate limits,
	 * allowed redirect hosts), conf/bots.conf (who is classified how, hence what is cached and for how
	 * long) or conf/resilience.properties (the timeouts and breakers in front of the origin) is a
	 * different thing: it is remote configuration of how the node handles requests.
	 *
	 * And the un-keyed state is usually <b>accidental</b> - a 2.9.0 upgrade that left
	 * {@code front-cache.site-key} in the properties file produces a node with no key at all and no
	 * failure to notice. Writes must not be what that state silently enables.
	 *
	 * This is the third rule in the family, alongside {@code FCUtils.isAuthorizedApiKeyHeader} for the
	 * SSE stream (see the class comment above), and it lives here so there is only one spelling of it.
	 *
	 * With named keys (2.17.0) "carries it" is "carries a valid key": which writes that key may make is the
	 * scope gate's, which runs first - {@code set-config} needs {@code config}, and a plugin's write gate
	 * ({@code ManagementRequest.isAuthorizedToWrite}) is asked of {@code plugins} instead of this.
	 *
	 * @return true when the node is keyed AND the request carries a valid key
	 */
	public static boolean isAuthorizedToWrite(HttpServletRequest request)
	{
		if (!isConfigured())
			return false;

		return isAuthorized(request);
	}

	/**
	 * The credential the caller presented, or null.
	 *
	 * Public because the SSE stream reads the same credential and applies a different rule to it (see
	 * the class javadoc) - so the two share how a caller SENDS the key while keeping their own answers
	 * about what it means.
	 *
	 * @param request the inbound request
	 * @return the API key the caller sent, by the current or the legacy route, or null
	 */
	public static String presented(HttpServletRequest request)
	{
		Presented presented = presentedCredential(request);
		return (null == presented) ? null : presented.credential();
	}

	/** A credential and the route it came by. */
	public record Presented(String credential, boolean legacy) {
	}

	/**
	 * @return the credential the caller sent and whether it came on the deprecated header (which carries
	 *         {@code master} only), or null
	 */
	public static Presented presentedCredential(HttpServletRequest request)
	{
		if (null == request)
			return null;

		String authorization = request.getHeader("Authorization");
		if (null != authorization && authorization.regionMatches(true, 0, BEARER, 0, BEARER.length()))
		{
			String credentials = authorization.substring(BEARER.length()).trim();
			if (credentials.length() > 0)
				return new Presented(credentials, false);
		}

		String legacy = legacyHeader(request);
		return (null == legacy) ? null : new Presented(legacy, true);
	}

	/**
	 * The pre-2.7 header. Warned about once rather than per request - a fleet mid-upgrade would
	 * otherwise fill a log with it - and the message names the caller, because "something still uses
	 * the old header" is only actionable if you can tell what.
	 */
	@SuppressWarnings("deprecation")
	private static String legacyHeader(HttpServletRequest request)
	{
		String header = request.getHeader(FCHeaders.X_FRONTCACHE_SITE_KEY);
		if (null == header || 0 == header.trim().length())
			return null;

		if (legacyHeaderLogged.compareAndSet(false, true))
			logger.warn("A caller is authenticating with the deprecated " + FCHeaders.X_FRONTCACHE_SITE_KEY
					+ " header (User-Agent: " + request.getHeader("User-Agent") + ", from "
					+ request.getRemoteAddr() + "). Send 'Authorization: Bearer <api-key>' instead;"
					+ " the old header is accepted for one more release.");

		return header.trim();
	}

}
