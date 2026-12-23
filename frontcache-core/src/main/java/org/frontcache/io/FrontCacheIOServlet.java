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
package org.frontcache.io;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.frontcache.FCConfig;
import org.frontcache.FrontCacheEngine;
import org.frontcache.bots.BotClassifier;
import org.frontcache.bots.BotRule;
import org.frontcache.bots.BotRuleEntry;
import org.frontcache.cache.CacheManager;
import org.frontcache.cache.CacheProcessor;
import org.frontcache.cache.CacheStats;
import org.frontcache.core.FCHeaders;
import org.frontcache.core.FcNodeStats;
import org.frontcache.core.ApiKey;
import org.frontcache.management.ManagementGate;
import org.frontcache.management.ManagementGate.Decision;
import org.frontcache.management.ManagementGate.Outcome;
import org.frontcache.management.ManagementKeysReport;
import org.frontcache.management.ManagementScope;
import org.frontcache.management.ScopeTable;
import org.frontcache.management.ScopeTable.Requirement;
import org.frontcache.core.ClientIpResolver;
import org.frontcache.core.WebResponse;
import org.frontcache.guard.GuardJournal;
import org.frontcache.guard.GuardJournalEntry;
import org.frontcache.guard.GuardLogSearch;
import org.frontcache.guard.GuardLookup;
import org.frontcache.guard.GuardRule;
import org.frontcache.guard.GuardRuleEntry;
import org.frontcache.guard.LiveLists;
import org.frontcache.license.BuildInfo;
import org.frontcache.plugin.ManagementAction;
import org.frontcache.plugin.ManagementRequest;
import org.frontcache.plugin.event.CacheInvalidated;
import org.frontcache.plugin.host.CoreEvents;
import org.frontcache.plugin.host.FrontcachePlugins;
import org.frontcache.resilience.FcResilienceReload;
import org.frontcache.resilience.fr.FallbackConfigEntry;
import org.frontcache.resilience.fr.FallbackResolverFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;

public class FrontCacheIOServlet extends HttpServlet {

	private static final long serialVersionUID = 1L;

	protected Logger logger = LoggerFactory.getLogger(getClass());
	private ObjectMapper jsonMapper = new ObjectMapper();

	private static final String RESILIENCE_CONFIG_FILE = "resilience.properties";
	private static final String GUARD_RULES_CONFIG_FILE = "guard-rules.conf";
	private static final String BOTS_CONFIG_FILE = "bots.conf";
	private static final String DYNAMIC_URLS_CONFIG_FILE = "dynamic-urls.conf";
	private static final String FALLBACKS_CONFIG_FILE = "fallbacks.conf";

	FrontCacheEngine fcEngine = null;

	// guards against concurrent backups - only one index backup may run at a time
	private final AtomicBoolean backupInProgress = new AtomicBoolean(false);

	// guards against concurrent key dumps - only one dump-keys may run at a time
	private final AtomicBoolean dumpKeysInProgress = new AtomicBoolean(false);

	// get-cached-keys response buffer: one write per 64 KiB of keys, not one per key
	private static final int KEYS_BUFFER_SIZE = 64 * 1024;

	// the largest page get-cached-keys answers with limit: a page is buffered, so this bounds its
	// memory (100,000 URLs is ~10-20 MB) - a larger limit is served as this many, with more=true
	static final int MAX_KEYS_PAGE = 100_000;


	public FrontCacheIOServlet() {
	}

	@Override
	public void init(ServletConfig config) throws ServletException {
		super.init(config);

		fcEngine = FrontCacheEngine.getFrontCache();

		return;
	}

	@Override
	public void destroy() {
		super.destroy();
		FrontCacheEngine.destroy();
		fcEngine = null;
	}

	@Override
	protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException
	{
		process(req, resp);
		return;
	}


	private void process(HttpServletRequest request, HttpServletResponse response) throws ServletException, IOException
	{

		String action = request.getParameter("action");
		if (null == action)
			action = "";

		// THE access control here - restricting which connector answers management traffic is the reverse
		// proxy's job. Who the caller is (front-cache.api-key = master, or a named key of
		// conf/management-keys.conf) and whether that key holds the scope this action needs are one decision,
		// shared with /fc-metrics and the dashboard stream (ManagementGate), read per request so a reloaded
		// key is the one enforced. An un-keyed node lets every call through here, as it always has; the
		// writes refuse it themselves (set-config, put-to-cache, a plugin's write gate).
		ManagementAction pluginAction = FrontcachePlugins.managementAction(action);
		Requirement requirement = ScopeTable.required(action,
				FrontcacheAction.INVALIDATE.equals(action) ? request.getParameter("filter") : null,
				null != pluginAction);
		Decision decision = ManagementGate.check(request, requirement, true);
		if (Outcome.DENIED_CREDENTIAL == decision.outcome())
		{
			response.getOutputStream().write(jsonMapper.writeValueAsBytes(new AccessDeniedActionResponse()));
			return;
		}
		if (Outcome.DENIED_SCOPE == decision.outcome())
		{
			response.getOutputStream().write(jsonMapper.writeValueAsBytes(new ScopeDeniedActionResponse(
					ManagementGate.sanitizedAction(action), decision.grant().name(), requirement.requiredScope())));
			return;
		}

		ActionResponse aResponse = null;
		switch (action)
		{
		case FrontcacheAction.INVALIDATE:
			aResponse = invalidate(request);
			break;

		case FrontcacheAction.GET_CACHE_STATE:
			aResponse = getCacheStatus(request);
			break;

		case FrontcacheAction.GET_NODE_STATS:
			aResponse = getNodeStats(request);
			break;

		case FrontcacheAction.GET_CACHED_KEYS:
			getCachedKeys(request, response);
			return;

		case FrontcacheAction.GET_FROM_CACHE:
			aResponse = getFromCache(request);
			break;

		case FrontcacheAction.PUT_TO_CACHE:
			aResponse = putToCache(request);
			break;

		case FrontcacheAction.DUMP_KEYS:
			aResponse = startDumpKeys(request);
			break;

		case FrontcacheAction.RELOAD:
			aResponse = reload(request);
			break;

		case FrontcacheAction.GET_KEY_INFO:
			aResponse = ManagementKeysReport.keyInfo(decision);
			break;

		case FrontcacheAction.GET_MANAGEMENT_KEYS:
			aResponse = ManagementKeysReport.managementKeys();
			break;

		case FrontcacheAction.RELOAD_MANAGEMENT_KEYS:
			aResponse = ManagementKeysReport.reload();
			break;

		case FrontcacheAction.RELOAD_FALLBACKS:
			aResponse = reloadFallbacks(request);
			break;

		case FrontcacheAction.GET_FALLBACK_CONFIGS:
			aResponse = getFallbackConfigs(request);
			break;

		case FrontcacheAction.GET_FALLBACKS_CONFIG:
			aResponse = getFallbacksConfig(request);
			break;

		case FrontcacheAction.GET_BOTS:
			aResponse = getBots(request);
			break;

		case FrontcacheAction.GET_BOTS_CONFIG:
			aResponse = getBotsConfig(request);
			break;

		case FrontcacheAction.RELOAD_BOTS:
			aResponse = reloadBots(request);
			break;

		case FrontcacheAction.GET_DYNAMIC_URLS:
			aResponse = getDynamicURLs(request);
			break;

		case FrontcacheAction.GET_DYNAMIC_URLS_CONFIG:
			aResponse = getDynamicURLsConfig(request);
			break;

		case FrontcacheAction.GET_RESILIENCE_CONFIGS:
		case FrontcacheAction.GET_HYSTRIX_CONFIGS: // pre-2.7 alias, see FrontcacheAction
			aResponse = getResilienceConfigs(request);
			break;

		case FrontcacheAction.GET_GUARD_RULES:
			aResponse = getGuardRules(request);
			break;

		case FrontcacheAction.GET_GUARD_CONFIG:
			aResponse = getGuardConfig(request);
			break;

		case FrontcacheAction.GUARD_LOOKUP:
			aResponse = guardLookup(request);
			break;

		case FrontcacheAction.RELOAD_GUARD_RULES:
			aResponse = reloadGuardRules(request);
			break;

		case FrontcacheAction.SET_CONFIG:
			aResponse = setConfig(request);
			break;

		case FrontcacheAction.RELOAD_RESILIENCE:
			aResponse = reloadResilience(request);
			break;

		case FrontcacheAction.RELOAD_DYNAMIC_URLS:
			aResponse = reloadDynamicURLs(request);
			break;

		case FrontcacheAction.GET_PLUGIN_CONFIG:
			aResponse = getPluginConfig(request, decision);
			break;

		case FrontcacheAction.RELOAD_PLUGIN_CONFIG:
			aResponse = reloadPluginConfig(request);
			break;

		case FrontcacheAction.PATCH:
			aResponse = patch(request);
			break;

		case FrontcacheAction.PURGE:
			aResponse = purge(request);
			break;

		case FrontcacheAction.BACKUP_INDEX:
			aResponse = backupIndex(request);
			break;

		case FrontcacheAction.HELP:
			aResponse = new HelpActionResponse(helpDescriptions());
			break;

		default:
			// A plugin's action (the Pro jar's license and warmer actions) - consulted only after every
			// name the core owns, so a plugin can never shadow one. No plugin answering it means the
			// ping below: the "unknown action" contract, which a console already reads as "this node
			// does not have it".
			if (null != pluginAction)
			{
				ServletManagementRequest pluginRequest = new ServletManagementRequest(action, request, response, decision);
				aResponse = pluginAction.handle(pluginRequest);
				// a plugin declares no writes: its call is state-changing when it asked the write gate and passed
				if (pluginRequest.wroteAuthorized)
					ManagementGate.called(decision, ManagementGate.sanitizedAction(action), ManagementScope.PLUGINS.id(),
							null == aResponse ? "streamed" : aResponse.getResponseStatus());
				if (null == aResponse)
					return; // streamed
				break;
			}
			aResponse = new PingActionResponse();
		}

		if (requirement.changesState())
			ManagementGate.called(decision, action, requirement.requiredScope(), aResponse.getResponseStatus());

		response.getOutputStream().write(jsonMapper.writeValueAsBytes(aResponse));
	}

	/**
	 *
	 * @param req
	 * @return
	 */
	private ActionResponse invalidate(HttpServletRequest req)
	{
		String filter = req.getParameter("filter");
		ActionResponse aResponse = new InvalidateActionResponse(filter);
		if (null == filter)
		{
			aResponse.setResponseStatus(ActionResponse.RESPONSE_STATUS_ERROR);
			return aResponse;
		}

		if (ScopeTable.isWholeNode(filter))
		{
			// "*" empties this node - including entries pushed in by index replication, which used to
			// survive it because they carry the SOURCE edge's domain and the delete was domain-scoped.
			CacheManager.getInstance().removeFromCacheAll();
			logger.info("Invalidation for filter: {} (whole node)", filter);
			CoreEvents.cacheInvalidated(CacheInvalidated.SCOPE_ALL, null);

			return aResponse;
		}

		CacheManager.getInstance().removeFromCache(filter);

		logger.info("Invalidation for filter: " + filter);
		CoreEvents.cacheInvalidated(CacheInvalidated.SCOPE_FILTER, filter);
		return aResponse;
	}

	/**
	 *
	 * @param req
	 * @return
	 */
	private ActionResponse getCacheStatus(HttpServletRequest req)
	{
		Map<String, String> state = CacheManager.getInstance().getCacheStatus();
		ActionResponse aResponse = new CacheStatusActionResponse(state);

		return aResponse;
	}

	/**
	 * The pollable view - see {@link NodeStatsActionResponse}.
	 *
	 * Reads through {@link CacheManager#existingInstance()}, not {@code getInstance()}: this action is
	 * on a console's poll loop, and a node whose cache has not started yet must not have it started BY
	 * being polled - that would open the Lucene index and take its write lock. The same rule the
	 * metrics exporter follows. With no cache yet, the cache numbers report as unknown and the JVM
	 * numbers still answer.
	 *
	 * @param req
	 * @return
	 */
	private ActionResponse getNodeStats(HttpServletRequest req)
	{
		CacheProcessor processor = CacheManager.existingInstance();
		CacheStats cacheStats = (null == processor) ? CacheStats.NOT_TRACKED : processor.getCacheStats();

		NodeStatsActionResponse stats = new NodeStatsActionResponse(cacheStats, FcNodeStats.current());
		stats.setModules(FrontcachePlugins.ids());
		stats.setPlugins(FrontcachePlugins.stats());
		stats.setTlsFingerprint(TlsFingerprintStats.current());
		BuildInfo build = BuildInfo.current();
		stats.setVersion(build.getVersion());
		stats.setReleaseDate((null == build.getReleaseDate()) ? null : build.getReleaseDate().toString());
		return stats;
	}

	/**
	 *
	 * @param req
	 * @return
	 */
	private void getCachedKeys(HttpServletRequest req, HttpServletResponse resp)
	{
		writeKeysResponse(CacheManager.getInstance(), req.getParameter("prefix"), req.getParameter("after"),
				req.getParameter("limit"), resp);
	}

	/**
	 * {@code get-cached-keys}: the cached keys, one per line, UTF-8, in
	 * {@link org.frontcache.cache.CachedKeys#ORDER} - optionally only those starting with
	 * {@code prefix} and sorting after {@code after}. Two modes, chosen by {@code limit}:
	 * <ul>
	 * <li><b>no {@code limit}</b> - the whole listing, streamed: written as the cache lists it and
	 * never collected, so a large L2 index need not fit in the heap. A failure part way is a
	 * truncated body - the status is already committed - so it is logged with how far it got. This
	 * is the pre-paging answer, unchanged for every existing caller.</li>
	 * <li><b>{@code limit}</b> - one page of at most {@code limit} keys (capped at
	 * {@link #MAX_KEYS_PAGE}), buffered - bounded by the cap - so the answer can carry
	 * {@code x-frontcache-keys-count} and {@code x-frontcache-keys-more} and a failure is a
	 * {@code 500}, never a short page that reads as the last one. The next page is
	 * {@code after=<the last key received>}. {@code more} is exact: the walk asks for one key more
	 * than the page holds.</li>
	 * </ul>
	 */
	static void writeKeysResponse(CacheProcessor processor, String prefix, String after, String limitParam,
			HttpServletResponse resp)
	{
		prefix = emptyToNull(prefix);
		after = emptyToNull(after);

		if (null == limitParam)
		{
			streamKeys(processor, prefix, after, resp);
			return;
		}

		int limit;
		try {
			limit = Integer.parseInt(limitParam.trim());
		} catch (NumberFormatException e) {
			limit = 0;
		}

		try {
			if (0 >= limit)
			{
				resp.sendError(HttpServletResponse.SC_BAD_REQUEST, "limit must be a positive number, was: " + limitParam);
				return;
			}
			limit = Math.min(limit, MAX_KEYS_PAGE);

			List<String> page = new ArrayList<String>(Math.min(limit + 1, 1024));
			try {
				processor.forEachCachedKey(prefix, after, limit + 1, page::add);
			} catch (IOException | RuntimeException e) {
				LoggerFactory.getLogger(FrontCacheIOServlet.class).error("get-cached-keys page failed: {}", e.toString());
				resp.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "listing cached keys failed: " + e);
				return;
			}

			boolean more = page.size() > limit;
			if (more)
				page.remove(page.size() - 1);

			resp.setContentType("text/plain; charset=UTF-8");
			resp.setHeader(FCHeaders.X_FRONTCACHE_KEYS_COUNT, String.valueOf(page.size()));
			resp.setHeader(FCHeaders.X_FRONTCACHE_KEYS_MORE, String.valueOf(more));
			try (Writer out = new BufferedWriter(new OutputStreamWriter(resp.getOutputStream(), StandardCharsets.UTF_8), KEYS_BUFFER_SIZE)) {
				for (String key : page)
					writeKeyLine(out, key);
			}
		} catch (IOException | UncheckedIOException e) {
			// the client went away mid-page: nothing to answer
			LoggerFactory.getLogger(FrontCacheIOServlet.class).debug("get-cached-keys page not delivered: {}", e.toString());
		}
	}

	private static void streamKeys(CacheProcessor processor, String prefix, String after, HttpServletResponse resp)
	{
		resp.setContentType("text");
		long[] written = {0};
		try (Writer out = new BufferedWriter(new OutputStreamWriter(resp.getOutputStream(), StandardCharsets.UTF_8), KEYS_BUFFER_SIZE)) {
			processor.forEachCachedKey(prefix, after, Integer.MAX_VALUE, key -> {
				writeKeyLine(out, key);
				written[0]++;
			});
		} catch (Exception e) {
			LoggerFactory.getLogger(FrontCacheIOServlet.class).error("get-cached-keys failed after {} keys: {}", written[0], e.toString());
		}
	}

	private static String emptyToNull(String s)
	{
		return (null == s || s.isEmpty()) ? null : s;
	}

	/**
	 * @param req
	 * @return
	 */
	private ActionResponse getFromCache(HttpServletRequest req)
	{
		String key = req.getParameter("key");
		if (null == key)
			return new GetFromCacheActionResponse(key);

		WebResponse webResponse = CacheManager.getInstance().getFromCache(key, null); // admin lookup - no request context
		GetFromCacheActionResponse actionResponse = new GetFromCacheActionResponse(key, webResponse);

		return actionResponse;
	}

	/**
	 * Stores a WebResponse entry into the local cache.
	 * Used by the index-replication feature to push entries from a source edge
	 * to a target edge.
	 *
	 * @param req must carry {@code key}, {@code domain}, and {@code webResponse} (JSON) parameters
	 * @return PutToCacheActionResponse with OK or ERROR status
	 */
	private ActionResponse putToCache(HttpServletRequest req)
	{
		// Under the write rule (2.17.0), as set-config is: it stores a response the node then SERVES to
		// visitors, and an un-keyed node is usually un-keyed by accident - which must not be what lets
		// anyone who reaches /frontcache-io plant a page. On a keyed node the gate already asked for 'cache'.
		if (!ApiKey.isAuthorizedToWrite(req))
		{
			PutToCacheActionResponse refused = new PutToCacheActionResponse(req.getParameter("key"));
			refused.setResponseStatus(ActionResponse.RESPONSE_STATUS_ERROR);
			refused.setErrorDescription("put-to-cache requires a configured API key (" + ApiKey.API_KEY_PROPERTY
					+ " or conf/management-keys.conf) - it stores what visitors are served, which an un-keyed node"
					+ " does not accept");
			return refused;
		}

		String key = req.getParameter("key");
		String webResponseJson = req.getParameter("webResponse");

		if (key == null || webResponseJson == null)
		{
			PutToCacheActionResponse aResponse = new PutToCacheActionResponse(key);
			aResponse.setResponseStatus(ActionResponse.RESPONSE_STATUS_ERROR);
			aResponse.setErrorDescription("Required parameters: key, webResponse");
			return aResponse;
		}

		// A `domain` parameter from an older client is accepted and ignored - entries are not
		// domain-scoped any more, so there is nothing to map it onto.
		PutToCacheActionResponse aResponse = new PutToCacheActionResponse(key);

		try
		{
			WebResponse webResponse = jsonMapper.readValue(webResponseJson, WebResponse.class);
			CacheManager.getInstance().putToCache(key, webResponse);
			logger.info("put-to-cache: key={}", key);
		}
		catch (Exception e)
		{
			logger.error("put-to-cache failed: key={}", key, e);
			aResponse.setResponseStatus(ActionResponse.RESPONSE_STATUS_ERROR);
			aResponse.setErrorDescription(e.getMessage());
		}

		return aResponse;
	}


	/**
	 * Dumps cached keys to a file under ./warmer asynchronously.
	 * <p>
	 * Only one dump may run at a time - if a dump is already in progress the request is
	 * rejected and no new dump is started.
	 * <p>
	 * The response names the file before it exists: it appears, complete, when the dump ends -
	 * see {@link #writeKeysFile(CacheProcessor, String, File)}. An optional {@code prefix} dumps only
	 * the keys starting with it.
	 *
	 * @param req
	 * @return
	 */
	private ActionResponse startDumpKeys(HttpServletRequest req)
	{
		// reject if a dump is already running (only flip false -> true wins)
		if (!dumpKeysInProgress.compareAndSet(false, true))
		{
			DumpKeysActionResponse aResponse = new DumpKeysActionResponse();
			aResponse.setAlreadyInProgress();
			return aResponse;
		}

		final DateFormat logTimeDateFormat = new SimpleDateFormat("yyyyMMdd_HHmmss");
		final String frontcacheHome = System.getProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY);
		if (null == frontcacheHome)
		{
			// checked here, not in the thread: a failure before the thread starts would leave the
			// flag set and refuse every later dump until a restart
			dumpKeysInProgress.set(false);
			DumpKeysActionResponse aResponse = new DumpKeysActionResponse();
			aResponse.setResponseStatus(ActionResponse.RESPONSE_STATUS_ERROR);
			aResponse.setErrorDescription("FRONTCACHE_HOME is not set - nowhere to write the dump");
			return aResponse;
		}
		final String filePath = "warmer/keys_" + logTimeDateFormat.format(new Date()) + ".txt";
		final File keysDumpFile = new File(new File(frontcacheHome), filePath);
		final String prefix = emptyToNull(req.getParameter("prefix"));

		Thread t = new Thread(() -> {
			try {
				writeKeysFile(CacheManager.getInstance(), prefix, keysDumpFile);
			} catch (Throwable e) {
				// writeKeysFile has logged an IOException already; anything else (an Error included,
				// which is how an OutOfMemoryError used to end a dump) is logged here
				if (!(e instanceof IOException))
					logger.error("dump-keys to " + keysDumpFile + " failed", e);
			} finally {
				dumpKeysInProgress.set(false);
			}
		}, "fc-dump-keys");
		t.setDaemon(true); // must not hold a shutting-down node open
		t.start();

		DumpKeysActionResponse aResponse = new DumpKeysActionResponse();
		aResponse.setOutputFile(filePath);

		return aResponse;
	}

	/**
	 * Writes every key {@code processor} lists (only those starting with {@code prefix}, when one is
	 * given) to {@code target}, one per line, UTF-8, in key order, and returns how many. The keys are
	 * streamed ({@link CacheProcessor#forEachCachedKey}), so memory does not grow with the number of
	 * keys.
	 * <p>
	 * Written to {@code <target>.tmp} and moved onto {@code target} only once the listing completed,
	 * so a file under the name the response gave is always a whole dump: a dump that fails part way
	 * leaves nothing behind (the temp file is deleted) rather than a truncated list nothing marks as
	 * truncated. The move stays in one directory, which is what makes {@code ATOMIC_MOVE} legal.
	 */
	static long writeKeysFile(CacheProcessor processor, String prefix, File target) throws IOException
	{
		Path targetPath = target.toPath();
		Path tmp = targetPath.resolveSibling(targetPath.getFileName() + ".tmp");
		long started = System.nanoTime();
		long[] written = {0};
		boolean complete = false;
		try {
			Files.createDirectories(targetPath.toAbsolutePath().getParent());
			try (Writer out = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
				processor.forEachCachedKey(prefix, null, Integer.MAX_VALUE, key -> {
					writeKeyLine(out, key);
					written[0]++;
				});
			}
			Files.move(tmp, targetPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
			complete = true;
		} catch (IOException | RuntimeException e) {
			IOException failure = (e instanceof UncheckedIOException) ? ((UncheckedIOException) e).getCause()
					: (e instanceof IOException) ? (IOException) e : new IOException(e.toString(), e);
			LoggerFactory.getLogger(FrontCacheIOServlet.class).error(
					"dump-keys to {} failed after {} keys, nothing written: {}", target, written[0], failure.toString());
			throw failure;
		} finally {
			// in a finally, not the catch: an Error (an OutOfMemoryError in a custom processor) must
			// not leave a partial temp file either
			if (!complete)
				try {
					Files.deleteIfExists(tmp);
				} catch (IOException ignored) {
					// the failure being reported is the one that matters
				}
		}

		LoggerFactory.getLogger(FrontCacheIOServlet.class).info("dump-keys: {} keys written to {} in {} ms",
				written[0], target, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
		return written[0];
	}

	/** One key and its line break - a {@code Consumer} cannot throw {@code IOException}, so it travels unchecked. */
	private static void writeKeyLine(Writer out, String key)
	{
		try {
			out.write(key);
			out.write('\n');
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/**
	 *
	 * @param req
	 * @return
	 */
	private ActionResponse reload(HttpServletRequest req)
	{
		FrontCacheEngine.reload();

		ActionResponse aResponse = new ReloadActionResponse();
		return aResponse;
	}

	/**
	 *
	 * @param req
	 * @return
	 */
	private ActionResponse reloadFallbacks(HttpServletRequest req)
	{
		FallbackResolverFactory.destroy();
		FallbackResolverFactory.init(FrontCacheEngine.getFrontCache().getFcHttpClient());

		ActionResponse aResponse = new ReloadFallbacksActionResponse();
		return aResponse;
	}

	/**
	 *
	 * @param req
	 * @return
	 */
	private ActionResponse getFallbackConfigs(HttpServletRequest req)
	{
		FallbackResolverFactory.init(FrontCacheEngine.getFrontCache().getFcHttpClient());

		GetFallbackConfigActionResponse aResponse = new GetFallbackConfigActionResponse();
		aResponse.setFallbackEntries(FallbackResolverFactory.getInstance().getFallbackEntries());

		return aResponse;
	}

	/**
	 * Bot keywords, as a flat set. The console aggregates several edges, so it keys these by EDGE - the
	 * per-domain keying this used to carry was a leftover of multi-domain support and always held one
	 * entry. The response still emits the legacy map alongside for an older console; see
	 * {@link LegacyDomainKeyedField}.
	 *
	 * @param req
	 * @return
	 */
	private ActionResponse getBots(HttpServletRequest req)
	{
		BotClassifier classifier = BotClassifier.getInstance();

		List<BotRuleEntry> botRules = new ArrayList<BotRuleEntry>();
		for (BotRule rule : classifier.getRules())
			botRules.add(rule.toEntry());

		GetBotsActionResponse aResponse = new GetBotsActionResponse();
		// The bare keywords keep their own field and their pre-2.9.0 meaning - a console older than
		// the rules renders that one and must not suddenly see rule names in it.
		aResponse.setBotKeywords(classifier.getKeywords());
		aResponse.setBotRules(botRules);
		aResponse.setVisitorTypes(classifier.getVisitorTypeEntries());

		return aResponse;
	}

	/**
	 * Reads the raw ./conf/bots.conf file (comments and empty lines preserved) so it can be displayed
	 * as-is in the console, next to the parsed view {@link #getBots} serves.
	 *
	 * Worth having both: the parsed view shows what is deciding, this one shows what the operator
	 * wrote. A line the parser skipped - a commented-out rule, a typo that made it a bare keyword -
	 * is visible here and nowhere else.
	 *
	 * The tolerant read matters as much as it does for guard-rules.conf: conf/bots.conf is optional
	 * and {@code FCConfig.getConfigInputStream} signals a missing file by throwing, so a node without
	 * one has to produce the "not found" response rather than a failed action.
	 *
	 * @param req
	 * @return
	 */
	private ActionResponse getBotsConfig(HttpServletRequest req)
	{
		GetBotsConfigActionResponse aResponse = new GetBotsConfigActionResponse();

		String raw = readConfigFile(BOTS_CONFIG_FILE);

		if (null == raw)
		{
			aResponse.setResponseStatus(ActionResponse.RESPONSE_STATUS_ERROR);
			aResponse.setErrorDescription(BOTS_CONFIG_FILE + " not found");
		} else {
			aResponse.setBotsConfig(view(req, ConfigFile.BOTS, raw, aResponse));
		}

		return aResponse;
	}

	/**
	 * Re-reads conf/bots.conf without restarting the node. Rules are rebuilt, so hit counters start
	 * from zero again - the same contract as reload-guard-rules.
	 *
	 * @param req
	 * @return
	 */
	private ActionResponse reloadBots(HttpServletRequest req)
	{
		BotClassifier.reload();

		return new ReloadBotsActionResponse();
	}

	/**
	 * Guard rules in evaluation order (built-ins first, then conf/guard-rules.conf), each with the
	 * number of requests it matched since start - which is how you tell a rule that is doing work
	 * from one that can be deleted.
	 *
	 * @param req
	 * @return
	 */
	private ActionResponse getGuardRules(HttpServletRequest req)
	{
		List<GuardRuleEntry> guardRules = new ArrayList<GuardRuleEntry>();
		for (GuardRule rule : FrontCacheEngine.getFrontCache().getGuardRuleEngine().getRules())
			guardRules.add(rule.toEntry());

		GetGuardRulesActionResponse aResponse = new GetGuardRulesActionResponse();
		aResponse.setGuardRules(guardRules);

		return aResponse;
	}

	/**
	 * {@code guard-lookup} (2.17.0): {@code request-id=<id>} - the journal's entries of that id and what holds
	 * each address they name; {@code address=<ip>} - the journal's entries of that address and what holds it. Exactly one
	 * of the two. A request id of another shape than a node makes is refused, never searched; an address is an address,
	 * never a block (the console's Defense screen finds blocks).
	 *
	 * <p>{@code day=<yyyy-MM-dd>}, with a request id only, also searches that day's failed-requests log on the node
	 * ({@link GuardLogSearch}, bounded and one at a time) - the files are the node's logging config's, never a
	 * parameter's - and explains the addresses its lines name as well.
	 */
	private ActionResponse guardLookup(HttpServletRequest req)
	{
		GuardLookupActionResponse aResponse = new GuardLookupActionResponse();
		aResponse.setNode(FCConfig.getProperty(FCConfig.FRONTCACHE_ID_KEY));

		String requestId = trimmed(req.getParameter("request-id"));
		String address = trimmed(req.getParameter("address"));
		String dayText = trimmed(req.getParameter("day"));
		if ((null == requestId) == (null == address))
			return lookupError(aResponse, "give exactly one of 'request-id' and 'address'");
		LocalDate day = null;
		if (null != dayText)
		{
			if (null == requestId)
				return lookupError(aResponse, "'day' searches the failed-requests log for a request id - give it with 'request-id'");
			day = day(dayText);
			if (null == day)
				return lookupError(aResponse, "'day' is not a day - yyyy-MM-dd");
		}

		List<String> addresses = new ArrayList<String>();
		if (null != requestId)
		{
			if (!GuardLookup.isRequestId(requestId))
				return lookupError(aResponse, "'request-id' is not a request id - [A-Za-z0-9._-], at most 64 characters");
			aResponse.setQuery(GuardLookupActionResponse.BY_REQUEST_ID);
			aResponse.setValue(requestId);
			aResponse.setEntries(GuardJournal.byRequestId(requestId, GuardLookup.MAX_BY_REQUEST_ID));
			for (GuardJournalEntry entry : aResponse.getEntries())
				if (null != entry.address() && !addresses.contains(entry.address()) && addresses.size() < GuardLookup.MAX_ADDRESSES)
					addresses.add(entry.address());
			if (null != day)
			{
				aResponse.setLog(GuardLogSearch.search(requestId, day));
				// a log line's address is as the log wrote it - explained only when it is one address
				for (GuardJournalEntry entry : aResponse.getLog().entries())
				{
					String logged = GuardLookup.canonical(entry.address());
					if (null != logged && !addresses.contains(logged) && addresses.size() < GuardLookup.MAX_ADDRESSES)
						addresses.add(logged);
				}
			}
		} else {
			String canonical = GuardLookup.canonical(address);
			if (null == canonical)
				return lookupError(aResponse, "'address' is not an IP address");
			aResponse.setQuery(GuardLookupActionResponse.BY_ADDRESS);
			aResponse.setValue(canonical);
			aResponse.setEntries(GuardJournal.byAddress(canonical, GuardLookup.MAX_BY_ADDRESS));
			addresses.add(canonical);
		}

		aResponse.setSince(GuardJournal.since());
		aResponse.setFailed(GuardJournal.failed());
		aResponse.setCoverage(GuardJournal.coverage());

		List<GuardRule> guardRules = FrontCacheEngine.getFrontCache().getGuardRuleEngine().getRules();
		List<BotRule> botRules = BotClassifier.getInstance().getRules();
		File lists = FCConfig.getWritableConfigFile(LiveLists.DIRECTORY);
		List<GuardLookup.AddressFacts> facts = new ArrayList<GuardLookup.AddressFacts>();
		for (String each : addresses)
			facts.add(GuardLookup.facts(each, guardRules, botRules, lists, ClientIpResolver.getInstance()));
		aResponse.setAddresses(facts);
		return aResponse;
	}

	/** {@code yyyy-MM-dd}, a real day - else null. */
	private static LocalDate day(String text)
	{
		if (!text.matches("\\d{4}-\\d{2}-\\d{2}"))
			return null;
		try {
			return LocalDate.parse(text);
		} catch (DateTimeParseException e) {
			return null;
		}
	}

	private static ActionResponse lookupError(GuardLookupActionResponse aResponse, String description)
	{
		aResponse.setResponseStatus(ActionResponse.RESPONSE_STATUS_ERROR);
		aResponse.setErrorDescription(description);
		return aResponse;
	}

	private static String trimmed(String value)
	{
		if (null == value)
			return null;
		String trimmed = value.trim();
		return trimmed.isEmpty() ? null : trimmed;
	}

	/**
	 * Re-reads conf/guard-rules.conf without restarting the node. Rules are rebuilt, so hit counters
	 * start from zero again.
	 *
	 * @param req
	 * @return
	 */
	private ActionResponse reloadGuardRules(HttpServletRequest req)
	{
		FrontCacheEngine.getFrontCache().getGuardRuleEngine().reload();

		ActionResponse aResponse = new ReloadGuardRulesActionResponse();
		return aResponse;
	}

	/**
	 * Dynamic-URL patterns, keyed by domain for the console - see {@link #getBots}. One entry.
	 *
	 * @param req
	 * @return
	 */
	private ActionResponse getDynamicURLs(HttpServletRequest req)
	{
		GetDynamicURLsActionResponse aResponse = new GetDynamicURLsActionResponse();
		aResponse.setDynamicUrlPatterns(FCConfig.getDynamicURLs());

		return aResponse;
	}

	/**
	 * Reads the raw ./conf/fallbacks.conf file (comments and empty lines preserved) so it can be
	 * displayed as-is in the console, where {@link #getFallbackConfigs} used to supply the parsed
	 * entries.
	 *
	 * Same tolerant read as the other raw-file actions: the file is optional and
	 * {@code FCConfig.getConfigInputStream} signals a missing one by throwing.
	 *
	 * @param req
	 * @return
	 */
	private ActionResponse getFallbacksConfig(HttpServletRequest req)
	{
		GetFallbacksConfigActionResponse aResponse = new GetFallbacksConfigActionResponse();

		String raw = readConfigFile(FALLBACKS_CONFIG_FILE);

		if (null == raw)
		{
			aResponse.setResponseStatus(ActionResponse.RESPONSE_STATUS_ERROR);
			aResponse.setErrorDescription(FALLBACKS_CONFIG_FILE + " not found");
		} else {
			aResponse.setFallbacksConfig(view(req, ConfigFile.FALLBACKS, raw, aResponse));
		}

		return aResponse;
	}

	/**
	 * Reads the raw ./conf/dynamic-urls.conf file (comments and empty lines preserved) so it can be
	 * displayed as-is in the console, where {@link #getDynamicURLs} used to supply a bare list of the
	 * patterns parsed out of it.
	 *
	 * Same tolerant read as the other two raw-file actions: the file is optional and
	 * {@code FCConfig.getConfigInputStream} signals a missing one by throwing.
	 *
	 * @param req
	 * @return
	 */
	private ActionResponse getDynamicURLsConfig(HttpServletRequest req)
	{
		GetDynamicURLsConfigActionResponse aResponse = new GetDynamicURLsConfigActionResponse();

		String raw = readConfigFile(DYNAMIC_URLS_CONFIG_FILE);

		if (null == raw)
		{
			aResponse.setResponseStatus(ActionResponse.RESPONSE_STATUS_ERROR);
			aResponse.setErrorDescription(DYNAMIC_URLS_CONFIG_FILE + " not found");
		} else {
			aResponse.setDynamicURLsConfig(view(req, ConfigFile.DYNAMIC_URLS, raw, aResponse));
		}

		return aResponse;
	}

	/**
	 * Reads the raw ./conf/resilience.properties file (comments and empty lines preserved) so it can be
	 * displayed as-is in the console.
	 *
	 * The pre-2.7 ./conf/hystrix.properties fallback that used to be here is gone, in step with
	 * {@code FcResilienceConfig}, and the two must stay in step: this action shows the operator the file
	 * the node is actually using, so reading a different one than the engine reads would make the console
	 * lie in exactly the situation - a half-finished upgrade - where it is being consulted.
	 *
	 * Answers both {@code get-resilience-configs} and the pre-2.7 {@code get-hystrix-configs}, and the
	 * response carries the value under both field names - the console is a separate deployment, so both
	 * directions of version skew have to work.
	 *
	 * @param req
	 * @return
	 */
	private ActionResponse getResilienceConfigs(HttpServletRequest req)
	{
		GetResilienceConfigActionResponse aResponse = new GetResilienceConfigActionResponse();

		String raw = readConfigFile(RESILIENCE_CONFIG_FILE);

		if (null == raw)
		{
			aResponse.setResponseStatus(ActionResponse.RESPONSE_STATUS_ERROR);
			aResponse.setErrorDescription(RESILIENCE_CONFIG_FILE + " not found");
		} else {
			aResponse.setResilienceConfig(view(req, ConfigFile.RESILIENCE, raw, aResponse));
		}

		return aResponse;
	}

	/**
	 * Writes one config file and applies it - see {@link FrontcacheAction#SET_CONFIG}.
	 *
	 * Parameter extraction only; {@link ConfigWriteAction} is the operation, so it can be tested
	 * without a servlet container or a live engine. The one thing decided here is the authorization,
	 * because it is the only part that needs the request: {@code isAuthorizedToWrite} is stricter than
	 * the check {@link #process} already ran, which lets an un-keyed node through.
	 */
	private ActionResponse setConfig(HttpServletRequest req)
	{
		String applyParam = req.getParameter("apply");
		boolean apply = (null == applyParam) || Boolean.parseBoolean(applyParam);

		return ConfigWriteAction.perform(
				req.getParameter("file"),
				req.getParameter("content"),
				req.getParameter("baseHash"),
				apply,
				ApiKey.isAuthorizedToWrite(req));
	}

	private ActionResponse reloadResilience(HttpServletRequest req)
	{
		ReloadResilienceActionResponse aResponse = new ReloadResilienceActionResponse();
		aResponse.setWarnings(new ArrayList<String>(FcResilienceReload.reload().warnings()));
		return aResponse;
	}

	/**
	 * The file a plugin's manifest names - never a name the caller sent.
	 *
	 * <p>Raw only to a key that may write it, which could replace it anyway. Everybody else gets the masked view
	 * <b>whatever they ask for</b> (2.17.0): a parameter would leave a credential one forgotten flag away from a
	 * monitoring key - and an un-keyed node handed the file to anyone.
	 */
	private ActionResponse getPluginConfig(HttpServletRequest req, Decision decision)
	{
		GetPluginConfigActionResponse aResponse = new GetPluginConfigActionResponse();
		String plugin = req.getParameter("plugin");
		aResponse.setPlugin(plugin);

		String fileName = FrontcachePlugins.configFile(plugin);
		if (null == fileName)
		{
			aResponse.setResponseStatus(ActionResponse.RESPONSE_STATUS_ERROR);
			aResponse.setErrorDescription((null == plugin) ? "'plugin' is required"
					: "no plugin '" + plugin + "' with a config on this node");
			return aResponse;
		}
		aResponse.setFile(fileName);
		aResponse.setSecrets(FrontcachePlugins.configSecrets(plugin).id());
		String raw = readConfigFile(fileName);
		if (decision.has(ManagementScope.CONFIG) && !isRedactedAsked(req))
		{
			aResponse.setRedacted(Boolean.FALSE);
			aResponse.setPluginConfig(raw);
			return aResponse;
		}

		FrontcachePlugins.MaskedConfig view = FrontcachePlugins.maskedConfig(plugin, (null == raw) ? "" : raw,
				"drop".equals(req.getParameter("comments")));
		if (null != view.refusal())
		{
			aResponse.setResponseStatus(ActionResponse.RESPONSE_STATUS_ERROR);
			aResponse.setErrorDescription(view.refusal());
			return aResponse;
		}
		aResponse.masked(view.masked(), view.commentsMasked());
		aResponse.setPluginConfig((null == raw) ? null : view.text());
		return aResponse;
	}

	/** {@code redacted}: anything but {@code false} asks for the masked view. */
	private static boolean isRedactedAsked(HttpServletRequest req)
	{
		String redacted = req.getParameter("redacted");
		return null != redacted && !"false".equalsIgnoreCase(redacted.trim());
	}

	/**
	 * One of the five core files, masked when the caller asks (2.17.0). By parameter and not by scope, unlike a
	 * plugin's: these files are what a {@code read} key exists to read, and a credential in a rule is the exception.
	 */
	private static String view(HttpServletRequest req, ConfigFile file, String raw, ConfigViewActionResponse aResponse)
	{
		if (!isRedactedAsked(req))
			return raw;
		ConfigRedaction.View view = ConfigRedaction.of(file, raw);
		aResponse.masked(view.masked(), view.commentsMasked());
		return view.text();
	}

	/**
	 * Like the core's own reload actions, gated by the API key only: it applies what is already on disk, which only
	 * a write - {@code set-config}, gated more strictly - or the node's operator can have put there.
	 */
	private ActionResponse reloadPluginConfig(HttpServletRequest req)
	{
		ReloadPluginConfigActionResponse aResponse = new ReloadPluginConfigActionResponse();
		String plugin = req.getParameter("plugin");
		aResponse.setPlugin(plugin);

		FrontcachePlugins.ConfigReload reload = FrontcachePlugins.reloadConfig(plugin);
		aResponse.setFile(reload.file());
		aResponse.setApplied(reload.ok());
		aResponse.setState(reload.state());
		aResponse.setErrors(reload.errors());
		if (!reload.ok())
		{
			aResponse.setResponseStatus(ActionResponse.RESPONSE_STATUS_ERROR);
			aResponse.setErrorDescription(String.join("; ", reload.errors()));
		}
		return aResponse;
	}

	private ActionResponse reloadDynamicURLs(HttpServletRequest req)
	{
		ReloadDynamicUrlsActionResponse aResponse = new ReloadDynamicUrlsActionResponse();
		aResponse.setPatternCount(FCConfig.reloadDynamicURLs());
		return aResponse;
	}

	/**
	 * @return the file's contents, or null when it is not there or cannot be read.
	 *
	 * The catch is Exception and not IOException on purpose: {@code FCConfig.getConfigInputStream}
	 * signals "nowhere on disk or classpath" by THROWING a RuntimeException, not by returning null. With
	 * a narrower catch, a missing conf/resilience.properties escaped this method before the legacy file
	 * name was ever tried, and the whole action failed - which is exactly what happens on a node still
	 * running the pre-2.7 file name, i.e. every node mid-upgrade. Same trap, and same fix, as
	 * {@code FcResilienceConfig.read}.
	 */
	private String readConfigFile(String fileName)
	{
		try (InputStream is = FCConfig.getConfigInputStream(fileName))
		{
			return (null == is) ? null : new String(is.readAllBytes(), StandardCharsets.UTF_8);

		} catch (Exception e) {
			logger.debug("Can't read " + fileName, e);
			return null;
		}
	}

	/**
	 * Reads the raw ./conf/guard-rules.conf file (comments and empty lines
	 * preserved) so it can be displayed as-is in the console.
	 *
	 * @param req
	 * @return
	 */
	private ActionResponse getGuardConfig(HttpServletRequest req)
	{
		GetGuardConfigActionResponse aResponse = new GetGuardConfigActionResponse();

		// Same tolerant read as the resilience config above. This method used to catch only IOException,
		// so on a node with no conf/guard-rules.conf - which is optional, and absent on both e2e nodes -
		// the RuntimeException from getConfigInputStream escaped the action entirely instead of producing
		// the "not found" response the branch below was written for.
		String raw = readConfigFile(GUARD_RULES_CONFIG_FILE);

		if (null == raw)
		{
			aResponse.setResponseStatus(ActionResponse.RESPONSE_STATUS_ERROR);
			aResponse.setErrorDescription(GUARD_RULES_CONFIG_FILE + " not found");
		} else {
			aResponse.setGuardConfig(view(req, ConfigFile.GUARD_RULES, raw, aResponse));
		}

		return aResponse;
	}

	/**
	 *
	 * @param req
	 * @return
	 */
	private ActionResponse patch(HttpServletRequest req)
	{

		Runnable r = new Runnable() {
			public void run() {
				CacheManager.getInstance().patch();
			}
		};

		Thread t = new Thread(r);
		t.start();

		PatchActionResponse aResponse = new PatchActionResponse();
		return aResponse;
	}

	/**
	 * Purge expired entries from the cache. Runs asynchronously since it may scan
	 * the whole cache (L1 + L2).
	 *
	 * @param req
	 * @return
	 */
	private ActionResponse purge(HttpServletRequest req)
	{
		Runnable r = new Runnable() {
			public void run() {
				CacheManager.getInstance().purge();
				CoreEvents.cacheInvalidated(CacheInvalidated.SCOPE_PURGE, null);
			}
		};

		Thread t = new Thread(r);
		t.start();

		PurgeActionResponse aResponse = new PurgeActionResponse();
		return aResponse;
	}

	/**
	 * Backs up the on-disk (L2) index to a zip archive at the edge. Runs asynchronously
	 * since archiving a large index may take a while; the created archive name is logged at the edge.
	 * <p>
	 * Only one backup may run at a time - if a backup is already in progress the request is
	 * rejected and no new backup is started.
	 *
	 * @param req
	 * @return
	 */
	private ActionResponse backupIndex(HttpServletRequest req)
	{
		// reject if a backup is already running (only flip false -> true wins)
		if (!backupInProgress.compareAndSet(false, true))
		{
			BackupActionResponse aResponse = new BackupActionResponse();
			aResponse.setAlreadyInProgress();
			return aResponse;
		}

		Runnable r = new Runnable() {
			public void run() {
				try {
					String backupArchive = CacheManager.getInstance().backup();
					logger.info("index backup completed: {}", backupArchive);
				} catch (Exception e) {
					logger.error("index backup failed", e);
				} finally {
					backupInProgress.set(false);
				}
			}
		};

		Thread t = new Thread(r);
		t.start();

		BackupActionResponse aResponse = new BackupActionResponse();
		return aResponse;
	}

	/** The core's actions and every started module's, for {@code help}. */
	private static Map<String, String> helpDescriptions()
	{
		Map<String, String> descriptions = new java.util.TreeMap<>(FrontcachePlugins.managementActionDescriptions());
		descriptions.putAll(FrontcacheAction.actionsDescriptionMap); // the core's description wins a clash
		return descriptions;
	}

	/** A management call as a {@link ManagementAction} sees it - see {@link ManagementRequest}. */
	private static final class ServletManagementRequest implements ManagementRequest
	{
		private final String action;
		private final HttpServletRequest req;
		private final HttpServletResponse resp;
		private final Decision decision;

		/** Whether the plugin asked the write gate and was let through - its call then changed state. */
		boolean wroteAuthorized;

		ServletManagementRequest(String action, HttpServletRequest req, HttpServletResponse resp, Decision decision)
		{
			this.action = action;
			this.req = req;
			this.resp = resp;
			this.decision = decision;
		}

		@Override
		public String action() {
			return action;
		}

		@Override
		public String parameter(String name) {
			return req.getParameter(name);
		}

		@Override
		public InputStream body() throws IOException {
			return req.getInputStream();
		}

		@Override
		public boolean isSecure() {
			return req.isSecure();
		}

		@Override
		public int localPort() {
			return req.getLocalPort();
		}

		/**
		 * Keyed, and this call's key holds {@code plugins} (2.17.0) - on a node with no keys file that is the
		 * api-key, as it always was. A {@code read} key reaches a plugin's action and is refused here.
		 */
		@Override
		public boolean isAuthorizedToWrite() {
			boolean authorized = Outcome.ALLOWED == decision.outcome() && decision.has(ManagementScope.PLUGINS);
			if (authorized)
				wroteAuthorized = true;
			return authorized;
		}

		@Override
		public String keyName() {
			return null == decision.grant() ? null : decision.grant().name();
		}

		@Override
		public boolean hasScope(String scope) {
			ManagementScope wanted = ManagementScope.of(scope);
			return null != wanted && decision.has(wanted);
		}

		@Override
		public OutputStream openRawOutput(String contentType, String fileName) throws IOException {
			resp.setContentType(contentType);
			if (null != fileName)
				resp.setHeader("Content-Disposition", "attachment; filename=\"" + fileName + "\"");
			return resp.getOutputStream();
		}
	}

	/**
	 *
	 */
	@Override
	protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
		process(req, resp);
		return;
	}

}
