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
package org.frontcache.client;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HeaderElement;
import org.apache.hc.core5.http.message.MessageSupport;
import org.apache.hc.core5.http.HttpRequest;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.NameValuePair;
import org.apache.hc.core5.http.ProtocolException;
import org.apache.hc.client5.http.classic.HttpClient;
import org.apache.hc.client5.http.protocol.RedirectStrategy;
import org.apache.hc.client5.http.cookie.StandardCookieSpec;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.core5.http.io.SocketConfig;
import org.apache.hc.core5.util.Timeout;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.entity.UrlEncodedFormEntity;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.classic.methods.HttpUriRequest;
import org.apache.hc.client5.http.ConnectionKeepAliveStrategy;
import org.apache.hc.client5.http.impl.DefaultHttpRequestRetryStrategy;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.core5.http.message.MessageSupport;
import org.apache.hc.core5.http.message.BasicNameValuePair;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.frontcache.core.FCHeaders;
import org.frontcache.core.FCUtils;
import org.frontcache.core.WebResponse;
import org.frontcache.guard.GuardRuleEntry;
import org.frontcache.resilience.fr.FallbackConfigEntry;
import org.frontcache.bots.BotRuleEntry;
import org.frontcache.cache.CacheProcessor;
import org.frontcache.io.ActionResponse;
import org.frontcache.io.GetKeyInfoActionResponse;
import org.frontcache.io.GetManagementKeysActionResponse;
import org.frontcache.io.ReloadManagementKeysActionResponse;
import org.frontcache.io.ConfigFile;
import org.frontcache.io.ConfigWriteAction;
import org.frontcache.io.GetPluginConfigActionResponse;
import org.frontcache.io.ReloadDynamicUrlsActionResponse;
import org.frontcache.io.ReloadPluginConfigActionResponse;
import org.frontcache.io.ReloadResilienceActionResponse;
import org.frontcache.io.SetConfigActionResponse;
import org.frontcache.io.BackupActionResponse;
import org.frontcache.io.CacheStatusActionResponse;
import org.frontcache.io.DumpKeysActionResponse;
import org.frontcache.io.FrontcacheAction;
import org.frontcache.io.GetBotsActionResponse;
import org.frontcache.io.GetBotsConfigActionResponse;
import org.frontcache.io.GetDynamicURLsActionResponse;
import org.frontcache.io.GetDynamicURLsConfigActionResponse;
import org.frontcache.io.GetFallbackConfigActionResponse;
import org.frontcache.io.GetFallbacksConfigActionResponse;
import org.frontcache.io.GetFromCacheActionResponse;
import org.frontcache.io.GetGuardRulesActionResponse;
import org.frontcache.io.GuardLookupActionResponse;
import org.frontcache.io.GetGuardConfigActionResponse;
import org.frontcache.io.GetResilienceConfigActionResponse;
import org.frontcache.io.NodeStatsActionResponse;
import org.frontcache.io.PutToCacheActionResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;

public class FrontCacheClient {

	private String frontCacheURL;

	private String frontCacheURI;

	private String apiKey = "";

	private final static String IO_URI = "frontcache-io";

	private ObjectMapper jsonMapper = new ObjectMapper();

	private HttpClient client;

	private Logger logger = LoggerFactory.getLogger(FrontCacheClient.class);

	public static int CONNECTION_TIMEOUT = 5000;


	/**
	 * Connections this client may hold, in total and per target node.
	 *
	 * Set explicitly because {@code HttpClients.custom()} otherwise installs Apache's defaults -
	 * <b>20 total, 2 per route</b>. Two per route is the binding constraint here: every call from this
	 * client goes to ONE node, so it is a hard ceiling of two concurrent management calls no matter how
	 * many threads ask. Cache replication (which issues a get + a put per key) and the console's
	 * fan-out across edges both run into it.
	 *
	 * FrontCacheEngine.newClient() has always sized its pool deliberately for the same reason; this
	 * brings the management/replication clients in line.
	 */
	private static final int CONNECTIONS_MAX_TOTAL = 64;
	private static final int CONNECTIONS_MAX_PER_ROUTE = 32;

	private static PoolingHttpClientConnectionManager newConnectionManager() {
		PoolingHttpClientConnectionManager connectionManager = new PoolingHttpClientConnectionManager();
		connectionManager.setMaxTotal(CONNECTIONS_MAX_TOTAL);
		connectionManager.setDefaultMaxPerRoute(CONNECTIONS_MAX_PER_ROUTE);

		// HttpClient 5 moved these off RequestConfig - socket read timeout to SocketConfig, connect
		// timeout to ConnectionConfig, both on the connection manager. RequestConfig.setResponseTimeout
		// is NOT the old socket timeout - it bounds the wait for the response head, not each read.
		connectionManager.setDefaultSocketConfig(SocketConfig.custom()
				.setSoTimeout(Timeout.ofMilliseconds(CONNECTION_TIMEOUT))
				.build());
		connectionManager.setDefaultConnectionConfig(ConnectionConfig.custom()
				.setConnectTimeout(Timeout.ofMilliseconds(CONNECTION_TIMEOUT))
				.build());

		return connectionManager;
	}

	private FrontCacheClient(String frontcacheURL) {
		final RequestConfig requestConfig = RequestConfig.custom()
				.setCookieSpec(StandardCookieSpec.IGNORE)
				.build();

	    client = HttpClients.custom()
				.setConnectionManager(newConnectionManager())
				.setDefaultRequestConfig(requestConfig)
				// Management calls are not idempotent (invalidate, put-to-cache) - never retry them.
				// 4.5 said this as DefaultHttpRequestRetryHandler(0, false).
				.disableAutomaticRetries()
				.setKeepAliveStrategy(FCUtils.keepAliveStrategy())
				// A management endpoint must never be followed to somewhere else.
				.disableRedirectHandling()
				.build();

		this.frontCacheURL = frontcacheURL;

		if (frontcacheURL.endsWith("/"))
			this.frontCacheURI = frontcacheURL + IO_URI;
		else
			this.frontCacheURI = frontcacheURL + "/" + IO_URI;
	}

	/**
	 *
	 * @param frontcacheURL
	 * @param apiKey
	 */
	public FrontCacheClient(String frontcacheURL, String apiKey) {
		this(frontcacheURL);
		this.apiKey = apiKey;
	}

	/**
	 * Invalidates cached entries - the {@code invalidate} action. The filter is text, never a pattern: on disk (L2, the
	 * default tier) it removes the entry of exactly that path (scheme and host ignored) and every entry the origin tagged
	 * with it ({@code x-frontcache-component-tags}); in memory (entries stored with cache-level L1) every key containing
	 * it. {@code "*"} empties the node. A product's pages and fragments are cleared by the tag they share.
	 *
	 * @param filter a path, a tag, or {@code "*"}
	 * @return the node's answer, or {@code ERROR <message>} when it could not be asked
	 */
	public String removeFromCache(String filter)
	{
		List<NameValuePair> urlParameters = new ArrayList<NameValuePair>();
		urlParameters.add(new BasicNameValuePair("action", FrontcacheAction.INVALIDATE));
		urlParameters.add(new BasicNameValuePair("filter", filter));

		try {
			return requestFrontCache(urlParameters);
		} catch (Exception e) {
			e.printStackTrace();
			return "ERROR " + e.getMessage();
		}
	}

	/**
	 *
	 * @return
	 */
	public String removeFromCacheAll()
	{
		List<NameValuePair> urlParameters = new ArrayList<NameValuePair>();
		urlParameters.add(new BasicNameValuePair("action", FrontcacheAction.INVALIDATE));
		urlParameters.add(new BasicNameValuePair("filter", "*"));

		try {
			return requestFrontCache(urlParameters);
		} catch (Exception e) {
			e.printStackTrace();
			return "ERROR " + e.getMessage();
		}
	}

	/**
	 * Triggers purge of expired entries on the edge.
	 *
	 * @return raw edge response, or an error message string
	 */
	public String purge()
	{
		List<NameValuePair> urlParameters = new ArrayList<NameValuePair>();
		urlParameters.add(new BasicNameValuePair("action", FrontcacheAction.PURGE));

		try {
			return requestFrontCache(urlParameters);
		} catch (Exception e) {
			e.printStackTrace();
			return "ERROR " + e.getMessage();
		}
	}

	/**
	 * Triggers a backup of the on-disk (L2) index on the edge.
	 *
	 * @return BackupActionResponse with the status message, or null if the edge is not available
	 */
	public BackupActionResponse backup()
	{
		List<NameValuePair> urlParameters = new ArrayList<NameValuePair>();
		urlParameters.add(new BasicNameValuePair("action", FrontcacheAction.BACKUP_INDEX));

		try {
			String responseStr = requestFrontCache(urlParameters);
			BackupActionResponse actionResponse = jsonMapper.readValue(responseStr.getBytes(), BackupActionResponse.class);
			return actionResponse;

		} catch (Exception e) {
			e.printStackTrace();
		}

		return null;
	}

	public Map<String, String> getCacheState()
	{
		CacheStatusActionResponse actionResponse = getCacheStateActionResponse();

		if (null == actionResponse)
			return null;

		return actionResponse.getCacheStatus();

	}

	/**
	 *
	 * @return
	 */
	public CacheStatusActionResponse getCacheStateActionResponse()
	{
		List<NameValuePair> urlParameters = new ArrayList<NameValuePair>();
		urlParameters.add(new BasicNameValuePair("action", FrontcacheAction.GET_CACHE_STATE));
		String responseStr = null;
		try {
			responseStr = requestFrontCache(urlParameters);
			CacheStatusActionResponse actionResponse = jsonMapper.readValue(responseStr.getBytes(), CacheStatusActionResponse.class);
			return actionResponse;

		} catch (Exception e) {
			logger.error("Can't parse response. JSON format is expected for " + responseStr, e);
		}

		return null;
	}

	/**
	 * The cheap, pollable view of a node - cache sizes per tier plus JVM heap, CPU and uptime.
	 *
	 * <h2>The fallback is the point</h2>
	 *
	 * The console upgrades independently of the fleet, in either order, so this has to work against a
	 * node that has never heard of {@code get-node-stats}. Such a node answers an unrecognized action
	 * with a PING response rather than an error, which would otherwise render as a panel of dashes with
	 * nothing in any log. Detecting the ping and retrying with {@code get-cache-state} gets the one
	 * number an older node does have - the entry count - and leaves the rest {@code UNKNOWN} so the
	 * console can show it as "not reported" instead of zero.
	 *
	 * Same shape as {@link #getResilienceConfigActionResponse()}, which does this for the 2.7 rename.
	 *
	 * @return the node's stats, or null when the edge could not be reached at all
	 */
	public NodeStatsActionResponse getNodeStatsActionResponse()
	{
		NodeStatsActionResponse actionResponse = nodeStatsActionResponse();

		if (null != actionResponse && FrontcacheAction.PING.equals(actionResponse.getAction()))
		{
			logger.debug(getFrontCacheURL() + " does not know " + FrontcacheAction.GET_NODE_STATS
					+ " - it predates 2.8; falling back to " + FrontcacheAction.GET_CACHE_STATE);
			return fromCacheState(getCacheStateActionResponse());
		}

		return actionResponse;
	}

	private NodeStatsActionResponse nodeStatsActionResponse()
	{
		List<NameValuePair> urlParameters = new ArrayList<NameValuePair>();
		urlParameters.add(new BasicNameValuePair("action", FrontcacheAction.GET_NODE_STATS));
		String responseStr = null;
		try {
			responseStr = requestFrontCache(urlParameters);
			return jsonMapper.readValue(responseStr.getBytes(), NodeStatsActionResponse.class);

		} catch (Exception e) {
			logger.error("Can't parse response. JSON format is expected for " + responseStr, e);
		}

		return null;
	}

	/**
	 * What a pre-2.8 node can tell us, in the post-2.8 shape.
	 *
	 * {@code get-cache-state} returns a display map whose values are strings; only the total entry
	 * count is worth lifting out of it. Everything else stays UNKNOWN - deliberately, because the
	 * per-tier keys in that map ({@code cached-entries-L1}) exist but are the expensive tier counts,
	 * and reporting some of a node's numbers as though they were all of them is how a half-filled panel
	 * gets mistaken for a half-empty cache.
	 */
	private NodeStatsActionResponse fromCacheState(CacheStatusActionResponse cacheState)
	{
		if (null == cacheState || null == cacheState.getCacheStatus())
			return null;

		NodeStatsActionResponse response = new NodeStatsActionResponse();
		response.setAction(FrontcacheAction.GET_CACHE_STATE);   // says which action actually answered
		response.setResponseStatus(ActionResponse.RESPONSE_STATUS_OK);

		String cachedEntries = cacheState.getCacheStatus().get(CacheProcessor.CACHED_ENTRIES);
		if (null != cachedEntries)
		{
			try {
				response.setCachedEntries(Long.parseLong(cachedEntries.trim()));
			} catch (NumberFormatException e) {
				logger.debug("Can't read " + CacheProcessor.CACHED_ENTRIES + "=" + cachedEntries
						+ " from " + getFrontCacheURL());
			}
		}

		return response;
	}

	/**
	 * Writes keys to provided output stream
	 *
	 * @param os
	 * @return
	 */
	public boolean getCachedKeys(OutputStream os)
	{
		boolean success = true;
		List<NameValuePair> urlParameters = new ArrayList<NameValuePair>();
		urlParameters.add(new BasicNameValuePair("action", FrontcacheAction.GET_CACHED_KEYS));

		HttpPost post = new HttpPost(frontCacheURI);

//    	post.addHeader("Accept-Encoding", "gzip");

		if (null != apiKey)
			post.addHeader("Authorization", "Bearer " + apiKey);

		InputStream is = null;
		ClassicHttpResponse response = null;
		try {
			post.setEntity(new UrlEncodedFormEntity(urlParameters));
			response = client.executeOpen(null, post, null);
			is = response.getEntity().getContent();
	        int bytesRead = 0;
	        int bufferSize = 4000;
	         byte[] byteBuffer = new byte[bufferSize];
	         while ((bytesRead = is.read(byteBuffer)) != -1) {
	             os.write(byteBuffer, 0, bytesRead);
	         }
		} catch (Exception e) {
			success = false;
			e.printStackTrace();
		} finally {
			try {
				if (null != is)
					is.close();
			} catch (IOException e) {
				e.printStackTrace();
			}
			// close the response too: if getContent() threw, 'is' is null and the connection would leak
			try {
				if (null != response)
					response.close();
			} catch (IOException e) {
				e.printStackTrace();
			}
		}

		return success;
	}

	/**
	 * One page of the node's cached keys: at most {@code limit} keys starting with {@code prefix}
	 * (null = all) and sorting after {@code after} (null = from the first), in the node's key order.
	 * Walk a listing by passing {@link CachedKeysPage#nextAfter()} back while
	 * {@link CachedKeysPage#isMore()} - or let {@link #forEachCachedKey} do it. A node caps a page at
	 * 100,000 keys and answers a larger {@code limit} with that many.
	 * <p>
	 * Unlike {@link #getCachedKeys(OutputStream)}, which streams the whole listing, a page is bounded,
	 * and a failure is an exception rather than a short listing that reads as complete: the node
	 * says how many keys the page holds, and a page that arrives with fewer is refused.
	 *
	 * @throws CachedKeysPage.PagingNotSupportedException when the node predates paging - it ignores
	 *         {@code limit} and lists every key, which this method does not read
	 * @throws CachedKeysPage.RefusedException when the node answered JSON instead of keys - a refused key
	 * @throws IOException on any other failure: an HTTP error, a truncated page
	 */
	public CachedKeysPage getCachedKeysPage(String prefix, String after, int limit) throws IOException
	{
		if (0 >= limit)
			throw new IllegalArgumentException("limit must be positive: " + limit);

		List<NameValuePair> urlParameters = new ArrayList<NameValuePair>();
		urlParameters.add(new BasicNameValuePair("action", FrontcacheAction.GET_CACHED_KEYS));
		urlParameters.add(new BasicNameValuePair("limit", String.valueOf(limit)));
		if (null != prefix && !prefix.isEmpty())
			urlParameters.add(new BasicNameValuePair("prefix", prefix));
		if (null != after && !after.isEmpty())
			urlParameters.add(new BasicNameValuePair("after", after));

		HttpPost post = new HttpPost(frontCacheURI);
		if (null != apiKey)
			post.addHeader("Authorization", "Bearer " + apiKey);
		post.setEntity(new UrlEncodedFormEntity(urlParameters, StandardCharsets.UTF_8));

		ClassicHttpResponse response = client.executeOpen(null, post, null);
		try {
			if (200 != response.getCode())
				throw new IOException("get-cached-keys page from " + frontCacheURI + ": HTTP " + response.getCode());

			Header countHeader = response.getFirstHeader(FCHeaders.X_FRONTCACHE_KEYS_COUNT);
			BufferedReader reader = new BufferedReader(new InputStreamReader(response.getEntity().getContent(), StandardCharsets.UTF_8));
			if (null == countHeader)
			{
				// no paging headers: an un-keyed refusal (one JSON line) or a node that predates paging and
				// is now streaming every key. Read one line to tell them apart, then drop the connection -
				// closing the stream instead would read the rest of the listing to keep it reusable.
				String firstLine = reader.readLine();
				post.cancel();
				if (null != firstLine && firstLine.startsWith("{"))
					throw new CachedKeysPage.RefusedException("get-cached-keys page refused by " + frontCacheURI + ": "
							+ (firstLine.length() > 200 ? firstLine.substring(0, 200) + "..." : firstLine), firstLine);
				throw new CachedKeysPage.PagingNotSupportedException(frontCacheURI
						+ " answered without paging - it predates paged get-cached-keys");
			}

			int expected;
			try {
				expected = Integer.parseInt(countHeader.getValue().trim());
			} catch (NumberFormatException e) {
				throw new IOException("get-cached-keys page from " + frontCacheURI + ": bad key count " + countHeader.getValue());
			}

			List<String> keys = new ArrayList<String>(Math.min(expected, 100_000));
			String line;
			while (null != (line = reader.readLine()))
				if (!line.isEmpty())
					keys.add(line);

			if (keys.size() != expected)
				throw new IOException("get-cached-keys page from " + frontCacheURI + " truncated: "
						+ keys.size() + " of " + expected + " keys arrived");

			Header moreHeader = response.getFirstHeader(FCHeaders.X_FRONTCACHE_KEYS_MORE);
			return new CachedKeysPage(keys, null != moreHeader && "true".equalsIgnoreCase(moreHeader.getValue().trim()));
		} finally {
			try {
				response.close();
			} catch (IOException e) {
				// a cancelled exchange fails to close; the answer (or the exception in flight) is what counts
			}
		}
	}

	/**
	 * Every cached key starting with {@code prefix} (null = all), page by page, to {@code sink} - so
	 * the caller holds one page of {@code pageSize} keys at a time, never the listing. Returns how many.
	 * Throws as {@link #getCachedKeysPage} does, part way included: what the sink received by then is
	 * an incomplete listing.
	 */
	public long forEachCachedKey(String prefix, int pageSize, Consumer<String> sink) throws IOException
	{
		long count = 0;
		String after = null;
		while (true)
		{
			CachedKeysPage page = getCachedKeysPage(prefix, after, pageSize);
			for (String key : page.getKeys())
				sink.accept(key);
			count += page.getKeys().size();

			if (!page.isMore() || null == page.nextAfter())
				return count;
			after = page.nextAfter();
		}
	}

	/**
	 * Triggers dumping of cached keys to a file on the edge (./warmer dir).
	 *
	 * @return DumpKeysActionResponse with the status message, or null if the edge is not available
	 */
	public DumpKeysActionResponse dumpKeys()
	{
		List<NameValuePair> urlParameters = new ArrayList<NameValuePair>();
		urlParameters.add(new BasicNameValuePair("action", FrontcacheAction.DUMP_KEYS));

		try {
			String responseStr = requestFrontCache(urlParameters);
			DumpKeysActionResponse actionResponse = jsonMapper.readValue(responseStr.getBytes(), DumpKeysActionResponse.class);
			return actionResponse;

		} catch (Exception e) {
			e.printStackTrace();
		}

		return null;
	}

	/**
	 *
	 * @return
	 */
	public GetFallbackConfigActionResponse getFallbackConfigsActionResponse()
	{
		List<NameValuePair> urlParameters = new ArrayList<NameValuePair>();
		urlParameters.add(new BasicNameValuePair("action", FrontcacheAction.GET_FALLBACK_CONFIGS));

		try {
			String responseStr = requestFrontCache(urlParameters);
			GetFallbackConfigActionResponse actionResponse = jsonMapper.readValue(responseStr.getBytes(), GetFallbackConfigActionResponse.class);
			return actionResponse;

		} catch (Exception e) {
			e.printStackTrace();
		}

		return null;
	}

	/**
	 * @return the fallback entries this edge has loaded, or null when the edge could not be reached
	 */
	public Set<FallbackConfigEntry> getFallbackEntries()
	{
		GetFallbackConfigActionResponse actionResponse = getFallbackConfigsActionResponse();

		if (null == actionResponse)
			return null;

		return actionResponse.getFallbackEntries();
	}

	/**
	 * @deprecated pre-2.7 shape: a single-entry map keyed by domain. Use {@link #getFallbackEntries()}.
	 */
	@Deprecated
	public Map <String, Set<FallbackConfigEntry>> getFallbackConfigs()
	{
		GetFallbackConfigActionResponse actionResponse = getFallbackConfigsActionResponse();

		if (null == actionResponse)
			return null;

		return actionResponse.getFallbackConfigs();
	}


	/**
	 *
	 * @return
	 */
	public GetBotsActionResponse getBotsActionResponse()
	{
		List<NameValuePair> urlParameters = new ArrayList<NameValuePair>();
		urlParameters.add(new BasicNameValuePair("action", FrontcacheAction.GET_BOTS));

		try {
			String responseStr = requestFrontCache(urlParameters);
			GetBotsActionResponse actionResponse = jsonMapper.readValue(responseStr.getBytes(), GetBotsActionResponse.class);
			return actionResponse;

		} catch (Exception e) {
			e.printStackTrace();
		}

		return null;
	}

	/**
	 * @return the bot user-agent keywords this edge is using, or null when the edge could not be reached
	 */
	public Set<String> getBotKeywords()
	{
		GetBotsActionResponse actionResponse = getBotsActionResponse();

		if (null == actionResponse)
			return null;

		return actionResponse.getBotKeywords();
	}

	/**
	 * @return the bot classification rules this edge is running, in evaluation order and with their
	 *         hit counts, or null when the edge could not be reached OR is older than 2.9.0 (which
	 *         knows only {@link #getBotKeywords()})
	 */
	public List<BotRuleEntry> getBotRules()
	{
		GetBotsActionResponse actionResponse = getBotsActionResponse();

		if (null == actionResponse)
			return null;

		return actionResponse.getBotRules();
	}

	/**
	 * @deprecated pre-2.7 shape: a single-entry map keyed by domain. Use {@link #getBotKeywords()}.
	 */
	@Deprecated
	public Map<String, Set<String>> getBots()
	{
		GetBotsActionResponse actionResponse = getBotsActionResponse();

		if (null == actionResponse)
			return null;

		return actionResponse.getBots();
	}


	/**
	 *
	 * @return
	 */
	public GetDynamicURLsActionResponse getDynamicURLsActionResponse()
	{
		List<NameValuePair> urlParameters = new ArrayList<NameValuePair>();
		urlParameters.add(new BasicNameValuePair("action", FrontcacheAction.GET_DYNAMIC_URLS));

		try {
			String responseStr = requestFrontCache(urlParameters);
			GetDynamicURLsActionResponse actionResponse = jsonMapper.readValue(responseStr.getBytes(), GetDynamicURLsActionResponse.class);
			return actionResponse;

		} catch (Exception e) {
			e.printStackTrace();
		}

		return null;
	}

	/**
	 * @return the never-cached URL patterns this edge is using, or null when the edge could not be reached
	 */
	public Set<String> getDynamicUrlPatterns()
	{
		GetDynamicURLsActionResponse actionResponse = getDynamicURLsActionResponse();

		if (null == actionResponse)
			return null;

		return actionResponse.getDynamicUrlPatterns();
	}

	/**
	 * @deprecated pre-2.7 shape: a single-entry map keyed by domain. Use {@link #getDynamicUrlPatterns()}.
	 */
	@Deprecated
	public Map<String, Set<String>> getDynamicURLs()
	{
		GetDynamicURLsActionResponse actionResponse = getDynamicURLsActionResponse();

		if (null == actionResponse)
			return null;

		return actionResponse.getDynamicURLs();
	}

	/**
	 * The raw conf/fallbacks.conf of this edge - what the console's Fallback Config screen renders.
	 * The parsed counterpart is {@link #getFallbackEntries()}; note the two action names are one
	 * letter apart, see {@code FrontcacheAction.GET_FALLBACKS_CONFIG}.
	 *
	 * @return the response, which carries either the file or a "not found" error; null if the edge
	 *         could not be reached at all
	 */
	public GetFallbacksConfigActionResponse getFallbacksConfigActionResponse()
	{
		List<NameValuePair> urlParameters = new ArrayList<NameValuePair>();
		urlParameters.add(new BasicNameValuePair("action", FrontcacheAction.GET_FALLBACKS_CONFIG));

		try {
			String responseStr = requestFrontCache(urlParameters);
			GetFallbacksConfigActionResponse actionResponse = jsonMapper.readValue(responseStr.getBytes(), GetFallbacksConfigActionResponse.class);
			return actionResponse;

		} catch (Exception e) {
			e.printStackTrace();
		}

		return null;
	}

	public String getFallbacksConfig()
	{
		GetFallbacksConfigActionResponse actionResponse = getFallbacksConfigActionResponse();

		if (null == actionResponse)
			return null;

		return actionResponse.getFallbacksConfig();
	}

	/**
	 * The raw conf/dynamic-urls.conf of this edge - what the console's Dynamic URLs screen renders.
	 * The parsed counterpart is {@link #getDynamicURLsActionResponse()}.
	 *
	 * @return the response, which carries either the file or a "not found" error; null if the edge
	 *         could not be reached at all
	 */
	public GetDynamicURLsConfigActionResponse getDynamicURLsConfigActionResponse()
	{
		List<NameValuePair> urlParameters = new ArrayList<NameValuePair>();
		urlParameters.add(new BasicNameValuePair("action", FrontcacheAction.GET_DYNAMIC_URLS_CONFIG));

		try {
			String responseStr = requestFrontCache(urlParameters);
			GetDynamicURLsConfigActionResponse actionResponse = jsonMapper.readValue(responseStr.getBytes(), GetDynamicURLsConfigActionResponse.class);
			return actionResponse;

		} catch (Exception e) {
			e.printStackTrace();
		}

		return null;
	}

	public String getDynamicURLsConfig()
	{
		GetDynamicURLsConfigActionResponse actionResponse = getDynamicURLsConfigActionResponse();

		if (null == actionResponse)
			return null;

		return actionResponse.getDynamicURLsConfig();
	}

	/**
	 * The raw conf/bots.conf of this edge - what the console's Bot Configs screen renders. The parsed
	 * counterpart is {@link #getBotsActionResponse()}.
	 *
	 * @return the response, which carries either the file or a "not found" error; null if the edge
	 *         could not be reached at all
	 */
	public GetBotsConfigActionResponse getBotsConfigActionResponse()
	{
		List<NameValuePair> urlParameters = new ArrayList<NameValuePair>();
		urlParameters.add(new BasicNameValuePair("action", FrontcacheAction.GET_BOTS_CONFIG));

		try {
			String responseStr = requestFrontCache(urlParameters);
			GetBotsConfigActionResponse actionResponse = jsonMapper.readValue(responseStr.getBytes(), GetBotsConfigActionResponse.class);
			return actionResponse;

		} catch (Exception e) {
			e.printStackTrace();
		}

		return null;
	}

	public String getBotsConfig()
	{
		GetBotsConfigActionResponse actionResponse = getBotsConfigActionResponse();

		if (null == actionResponse)
			return null;

		return actionResponse.getBotsConfig();
	}

	/**
	 *
	 * @return guard rules this edge is running, in evaluation order, with hit counts
	 */
	public GetGuardRulesActionResponse getGuardRulesActionResponse()
	{
		List<NameValuePair> urlParameters = new ArrayList<NameValuePair>();
		urlParameters.add(new BasicNameValuePair("action", FrontcacheAction.GET_GUARD_RULES));

		try {
			String responseStr = requestFrontCache(urlParameters);
			GetGuardRulesActionResponse actionResponse = jsonMapper.readValue(responseStr.getBytes(), GetGuardRulesActionResponse.class);
			return actionResponse;

		} catch (Exception e) {
			e.printStackTrace();
		}

		return null;
	}

	/**
	 * {@code guard-lookup} (2.17.0): what this edge did to a request id, or an address, and what holds the address now.
	 *
	 * @param requestId the request id, or null
	 * @param address   the address, or null - exactly one of the two
	 * @return the answer; {@link #isPing} when the edge predates the action (never "nothing found"); null when the edge
	 *         could not be reached
	 */
	public GuardLookupActionResponse guardLookup(String requestId, String address)
	{
		return guardLookup(requestId, address, null);
	}

	/**
	 * {@code guard-lookup} with {@code day=}: a request id's answer and that day's failed-requests log searched on the
	 * edge ({@code GuardLookupActionResponse.getLog()}) - for a ticket older than the journal reaches. The edge may read
	 * for up to {@link org.frontcache.guard.GuardLogSearch#TIME_LIMIT_MILLIS} before it answers, so this call waits
	 * that long and {@link #CONNECTION_TIMEOUT} more, where every other call gives up after {@link #CONNECTION_TIMEOUT}.
	 *
	 * @param day {@code yyyy-MM-dd}, or null - no log search, as {@link #guardLookup(String, String)}
	 * @return as {@link #guardLookup(String, String)}; a 2.17.0 node that predates the log search answers without
	 *         {@code log} - null there means "not searched", never "nothing found"
	 */
	public GuardLookupActionResponse guardLookup(String requestId, String address, String day)
	{
		Map<String, String> params = new java.util.LinkedHashMap<String, String>();
		params.put("action", FrontcacheAction.GUARD_LOOKUP);
		if (null != requestId)
			params.put("request-id", requestId);
		if (null != address)
			params.put("address", address);
		if (null == day)
			return call(params, GuardLookupActionResponse.class);
		params.put("day", day);
		String responseStr = null;
		try {
			responseStr = requestFrontCache(toPairs(params),
					Timeout.ofMilliseconds(org.frontcache.guard.GuardLogSearch.TIME_LIMIT_MILLIS + CONNECTION_TIMEOUT));
			return jsonMapper.readValue(responseStr.getBytes(), GuardLookupActionResponse.class);
		} catch (Exception e) {
			logger.error("Can't parse response. JSON format is expected for " + responseStr, e);
		}
		return null;
	}

	public List<GuardRuleEntry> getGuardRules()
	{
		GetGuardRulesActionResponse actionResponse = getGuardRulesActionResponse();

		if (null == actionResponse)
			return null;

		return actionResponse.getGuardRules();
	}

	/**
	 *
	 * @return
	 */
	public GetGuardConfigActionResponse getGuardConfigActionResponse()
	{
		List<NameValuePair> urlParameters = new ArrayList<NameValuePair>();
		urlParameters.add(new BasicNameValuePair("action", FrontcacheAction.GET_GUARD_CONFIG));

		try {
			String responseStr = requestFrontCache(urlParameters);
			GetGuardConfigActionResponse actionResponse = jsonMapper.readValue(responseStr.getBytes(), GetGuardConfigActionResponse.class);
			return actionResponse;

		} catch (Exception e) {
			e.printStackTrace();
		}

		return null;
	}

	public String getGuardConfig()
	{
		GetGuardConfigActionResponse actionResponse = getGuardConfigActionResponse();

		if (null == actionResponse)
			return null;

		return actionResponse.getGuardConfig();
	}

	/**
	 * Asks for the raw resilience config, falling back to the pre-2.7 action name when the edge does
	 * not recognize the current one.
	 *
	 * The fallback is needed because an unknown action is not an error on the wire: the management
	 * servlet answers it with a ping response, which would render the console's panel empty with
	 * nothing in any log to explain why. A ping is therefore the signal to retry with the old name -
	 * a precise test, since this client never sends {@code ping} itself.
	 *
	 * @return the response, or null when the edge could not be reached
	 */
	public GetResilienceConfigActionResponse getResilienceConfigActionResponse()
	{
		GetResilienceConfigActionResponse actionResponse = resilienceConfigActionResponse(FrontcacheAction.GET_RESILIENCE_CONFIGS);

		if (null != actionResponse && FrontcacheAction.PING.equals(actionResponse.getAction()))
		{
			logger.debug(getFrontCacheURL() + " does not know " + FrontcacheAction.GET_RESILIENCE_CONFIGS
					+ " - it predates 2.7; retrying with " + FrontcacheAction.GET_HYSTRIX_CONFIGS);
			return resilienceConfigActionResponse(FrontcacheAction.GET_HYSTRIX_CONFIGS);
		}

		return actionResponse;
	}

	private GetResilienceConfigActionResponse resilienceConfigActionResponse(String action)
	{
		List<NameValuePair> urlParameters = new ArrayList<NameValuePair>();
		urlParameters.add(new BasicNameValuePair("action", action));

		try {
			String responseStr = requestFrontCache(urlParameters);
			return jsonMapper.readValue(responseStr.getBytes(), GetResilienceConfigActionResponse.class);

		} catch (Exception e) {
			e.printStackTrace();
		}

		return null;
	}

	/**
	 * @return the raw contents of the edge's conf/resilience.properties, or null when the edge could
	 *         not be reached
	 */
	public String getResilienceConfig()
	{
		GetResilienceConfigActionResponse actionResponse = getResilienceConfigActionResponse();

		if (null == actionResponse)
			return null;

		return actionResponse.getResilienceConfig();
	}

	/**
	 * The raw content of any of the five editable config files, by logical id.
	 *
	 * Dispatches to the per-file getters rather than replacing them: each one carries its own
	 * wire-format compatibility (the resilience getter retries with the pre-2.7 action name, the
	 * others read a field an older node may not send), and folding that into one call would drop it.
	 *
	 * @return the file's content, null when the edge could not be reached or has no such file
	 */
	public String getConfigFile(ConfigFile configFile)
	{
		switch (configFile)
		{
		case RESILIENCE:
			return getResilienceConfig();
		case GUARD_RULES:
			return getGuardConfig();
		case BOTS:
			return getBotsConfig();
		case DYNAMIC_URLS:
			return getDynamicURLsConfig();
		case FALLBACKS:
			return getFallbacksConfig();
		}

		return null;
	}

	/**
	 * Writes one config file on the edge and applies it.
	 *
	 * <h2>A ping means the node predates this action</h2>
	 *
	 * An unrecognized action is answered with a ping, not an error, so without this check a save to an
	 * older node would parse into a response with {@code responseStatus=OK} and {@code written=false}
	 * - i.e. the console would report a success that never happened. That is the worst outcome
	 * available here, and a mixed fleet is the normal state: the console upgrades independently of the
	 * nodes, in either order.
	 *
	 * @param baseHash sha-256 of the content being replaced, or null to skip the concurrency check
	 * @return the outcome, or null when the edge could not be reached at all
	 */
	public SetConfigActionResponse setConfig(ConfigFile configFile, String content, String baseHash, boolean apply)
	{
		return setConfig(configFile.getId(), configFile.getFileName(), content, baseHash, apply);
	}

	/**
	 * Writes a plugin's config on the edge and applies it - {@code set-config} with {@code file=plugin:<id>}, so
	 * every gate of {@link #setConfig(ConfigFile, String, String, boolean)} applies. A node that predates plugin
	 * configs refuses the id as an unknown file.
	 *
	 * @param fileName the file as {@link #getPluginConfig} named it, for messages only
	 * @return the outcome, or null when the edge could not be reached at all
	 */
	public SetConfigActionResponse setPluginConfig(String pluginId, String fileName, String content, String baseHash,
			boolean apply)
	{
		return setConfig(ConfigWriteAction.PLUGIN_PREFIX + pluginId, fileName, content, baseHash, apply);
	}

	/**
	 * A plugin's config on the edge: raw when this client's key may write it, and masked otherwise -
	 * {@code redacted} says which (2.17.0; absent from an older node, whose answer is raw).
	 *
	 * @return the answer - status ERROR when the edge has no such plugin, {@code pluginConfig} null when its file is
	 *         absent - or null when the edge could not be reached. A node that predates the action (a ping) is
	 *         answered as one with no such plugin.
	 */
	public GetPluginConfigActionResponse getPluginConfig(String pluginId)
	{
		return getPluginConfig(Map.of("action", FrontcacheAction.GET_PLUGIN_CONFIG,
				"plugin", (null == pluginId) ? "" : pluginId), pluginId);
	}

	private GetPluginConfigActionResponse getPluginConfig(Map<String, String> params, String pluginId)
	{
		GetPluginConfigActionResponse response = call(params, GetPluginConfigActionResponse.class);
		if (null == response || !isPing(response))
			return response;

		GetPluginConfigActionResponse none = new GetPluginConfigActionResponse();
		none.setPlugin(pluginId);
		none.setResponseStatus(ActionResponse.RESPONSE_STATUS_ERROR);
		none.setErrorDescription("this node predates plugin configs");
		return none;
	}

	/**
	 * A plugin's config on the edge with its credentials masked (2.17.0) - for whoever is not going to write it.
	 *
	 * @return as {@link #getPluginConfig}, and {@code pluginConfig} is the masked view or null: a node that predates the
	 *         view answers the raw file to this very call, and that answer is dropped for an ERROR
	 */
	public GetPluginConfigActionResponse getPluginConfigRedacted(String pluginId)
	{
		GetPluginConfigActionResponse response = getPluginConfig(Map.of("action", FrontcacheAction.GET_PLUGIN_CONFIG,
				"plugin", (null == pluginId) ? "" : pluginId, "redacted", "true"), pluginId);
		if (null == response || !ActionResponse.RESPONSE_STATUS_OK.equals(response.getResponseStatus())
				|| Boolean.TRUE.equals(response.getRedacted()))
			return response;

		GetPluginConfigActionResponse unsupported = new GetPluginConfigActionResponse();
		unsupported.setPlugin(pluginId);
		unsupported.setFile(response.getFile());
		unsupported.setResponseStatus(ActionResponse.RESPONSE_STATUS_ERROR);
		unsupported.setErrorDescription("this node predates 2.17.0 and cannot mask the secrets in the file");
		return unsupported;
	}

	/**
	 * Re-reads a plugin's config on the edge - {@code reload-plugin-config?plugin=<id>}: the file already on the node's
	 * disk, applied (a running plugin keeps the config it had when it refuses the new one; one whose last start failed
	 * on its config is started).
	 *
	 * @return the answer - {@code applied} false with status ERROR and the reasons in {@code errors} when the plugin
	 *         refused it or has no config - or null when the edge could not be reached. A node that predates the
	 *         action (a ping) is answered as an ERROR, never as a reload that succeeded.
	 */
	public ReloadPluginConfigActionResponse reloadPluginConfig(String pluginId)
	{
		ReloadPluginConfigActionResponse response = call(Map.of("action", FrontcacheAction.RELOAD_PLUGIN_CONFIG,
				"plugin", (null == pluginId) ? "" : pluginId), ReloadPluginConfigActionResponse.class);
		if (null == response || !isPing(response))
			return response;

		ReloadPluginConfigActionResponse none = new ReloadPluginConfigActionResponse();
		none.setPlugin(pluginId);
		none.setResponseStatus(ActionResponse.RESPONSE_STATUS_ERROR);
		none.setErrorDescription("this node predates plugin configs");
		return none;
	}

	/**
	 * {@code get-key-info} (2.17.0): the name and scopes of the key this client sends.
	 *
	 * @return the answer; for a node that predates the action (a ping) one marked {@code legacy} - one key, scopes
	 *         unknown, never "every scope confirmed"; null when the edge could not be reached. A refused key is an
	 *         ERROR answer.
	 */
	public GetKeyInfoActionResponse getKeyInfo()
	{
		GetKeyInfoActionResponse response = call(Map.of("action", FrontcacheAction.GET_KEY_INFO),
				GetKeyInfoActionResponse.class);
		if (null == response || !isPing(response))
			return response;

		GetKeyInfoActionResponse legacy = new GetKeyInfoActionResponse();
		legacy.setKeyed(true);
		legacy.setLegacy(true);
		return legacy;
	}

	/**
	 * {@code get-management-keys} (2.17.0, {@code read}): every key's name, scopes, ends and last use, and the keys
	 * file's state - never a key or a hash.
	 *
	 * @return the answer, an ERROR for a node that predates it (never an empty list read as "no keys"), or null when
	 *         the edge could not be reached
	 */
	public GetManagementKeysActionResponse getManagementKeys()
	{
		GetManagementKeysActionResponse response = call(Map.of("action", FrontcacheAction.GET_MANAGEMENT_KEYS),
				GetManagementKeysActionResponse.class);
		if (null == response || !isPing(response))
			return response;

		GetManagementKeysActionResponse none = new GetManagementKeysActionResponse();
		none.setResponseStatus(ActionResponse.RESPONSE_STATUS_ERROR);
		none.setErrorDescription("this node predates management keys");
		return none;
	}

	/**
	 * {@code reload-management-keys} (2.17.0, {@code config}): re-reads {@code conf/management-keys.conf} now.
	 *
	 * @return the answer - {@code applied} false with the reasons when the file was refused - an ERROR for a node
	 *         that predates it, or null when the edge could not be reached
	 */
	public ReloadManagementKeysActionResponse reloadManagementKeys()
	{
		ReloadManagementKeysActionResponse response = call(Map.of("action", FrontcacheAction.RELOAD_MANAGEMENT_KEYS),
				ReloadManagementKeysActionResponse.class);
		if (null == response || !isPing(response))
			return response;

		ReloadManagementKeysActionResponse none = new ReloadManagementKeysActionResponse();
		none.setResponseStatus(ActionResponse.RESPONSE_STATUS_ERROR);
		none.setErrorDescription("this node predates management keys");
		return none;
	}

	private SetConfigActionResponse setConfig(String fileId, String fileName, String content, String baseHash, boolean apply)
	{
		List<NameValuePair> urlParameters = new ArrayList<NameValuePair>();
		urlParameters.add(new BasicNameValuePair("action", FrontcacheAction.SET_CONFIG));
		urlParameters.add(new BasicNameValuePair("file", fileId));
		urlParameters.add(new BasicNameValuePair("content", (null == content) ? "" : content));
		urlParameters.add(new BasicNameValuePair("apply", Boolean.toString(apply)));

		if (null != baseHash && 0 < baseHash.trim().length())
			urlParameters.add(new BasicNameValuePair("baseHash", baseHash.trim()));

		String responseStr = null;
		try {
			responseStr = requestFrontCache(urlParameters);
			SetConfigActionResponse actionResponse = jsonMapper.readValue(responseStr.getBytes(), SetConfigActionResponse.class);

			if (FrontcacheAction.PING.equals(actionResponse.getAction()))
			{
				logger.debug(getFrontCacheURL() + " does not know " + FrontcacheAction.SET_CONFIG
						+ " - it predates config editing");

				SetConfigActionResponse unsupported = new SetConfigActionResponse();
				unsupported.setFile(fileName);
				unsupported.refuse("this node does not support editing config files - upgrade it, or edit"
						+ " conf/" + fileName + " on the node and reload");
				return unsupported;
			}

			return actionResponse;

		} catch (Exception e) {
			logger.error("Can't parse response. JSON format is expected for " + responseStr, e);
		}

		return null;
	}

	// ---- generic management calls - for modules, whose actions this client does not name ----

	/**
	 * One management call, answered as JSON. The action is {@code params.get("action")}.
	 *
	 * <b>A node that does not know the action answers a ping</b>, which parses into any response class
	 * with {@code responseStatus=OK} - so a caller must check {@link #isPing} before reading the answer
	 * as a success. That is how a module's client tells "this node has no such action" (a Community node,
	 * or one that predates it) from an answer.
	 *
	 * @return the answer, or null when the node could not be reached or did not answer JSON
	 */
	public <T extends ActionResponse> T call(Map<String, String> params, Class<T> type)
	{
		String responseStr = null;
		try {
			responseStr = requestFrontCache(toPairs(params));
			return jsonMapper.readValue(responseStr.getBytes(), type);
		} catch (Exception e) {
			logger.error("Can't parse response. JSON format is expected for " + responseStr, e);
		}
		return null;
	}

	/**
	 * A management call whose payload is the request BODY, with the parameters in the query string.
	 * Jetty refuses a form body over 200,000 bytes (on the console's container and the node's), so a
	 * large payload cannot be a form field.
	 *
	 * @param length the body's length, or -1 to send it chunked
	 * @return as {@link #call}
	 */
	public <T extends ActionResponse> T callWithBody(Map<String, String> queryParams, InputStream body, long length,
			String contentType, Class<T> type)
	{
		try {
			org.apache.hc.core5.net.URIBuilder uri = new org.apache.hc.core5.net.URIBuilder(frontCacheURI);
			for (Map.Entry<String, String> p : queryParams.entrySet())
				uri.addParameter(p.getKey(), p.getValue());

			HttpPost post = new HttpPost(uri.build());
			if (null != apiKey)
				post.addHeader("Authorization", "Bearer " + apiKey);
			post.setEntity(new org.apache.hc.core5.http.io.entity.InputStreamEntity(body, length,
					org.apache.hc.core5.http.ContentType.parse(contentType)));

			String responseStr;
			try (ClassicHttpResponse response = client.executeOpen(null, post, null))
			{
				responseStr = org.apache.hc.core5.http.io.entity.EntityUtils.toString(response.getEntity());
			}
			return jsonMapper.readValue(responseStr, type);
		} catch (Exception e) {
			logger.error("Can't send " + queryParams.get("action") + " to " + getFrontCacheURL(), e);
			return null;
		}
	}

	/**
	 * A management call whose answer may be a raw body: streamed into {@code os} - never through
	 * memory - when its {@code Content-Type} starts with {@code rawContentTypePrefix}, otherwise read as
	 * JSON (a refusal, or a ping from a node that does not know the action).
	 *
	 * @return null when the body was streamed, otherwise the JSON answer
	 * @throws IOException when the node could not be reached or the answer could not be read
	 */
	public <T extends ActionResponse> T callStreaming(Map<String, String> params, String rawContentTypePrefix,
			OutputStream os, Class<T> type) throws IOException
	{
		HttpPost post = new HttpPost(frontCacheURI);
		if (null != apiKey)
			post.addHeader("Authorization", "Bearer " + apiKey);
		post.setEntity(new UrlEncodedFormEntity(toPairs(params)));

		try (ClassicHttpResponse response = client.executeOpen(null, post, null))
		{
			org.apache.hc.core5.http.Header contentType = response.getFirstHeader("Content-Type");
			if (null == contentType || !contentType.getValue().startsWith(rawContentTypePrefix))
			{
				String body;
				try {
					body = org.apache.hc.core5.http.io.entity.EntityUtils.toString(response.getEntity());
				} catch (org.apache.hc.core5.http.ParseException e) {
					throw new IOException(e);
				}
				return jsonMapper.readValue(body, type);
			}
			response.getEntity().getContent().transferTo(os);
			return null;
		}
	}

	/**
	 * What came back from a management call, before anybody read it as an answer.
	 *
	 * @param httpStatus a node answers 200, a refusal included; anything else is usually another server's
	 * @param body       as it arrived
	 */
	public record RawAnswer(int httpStatus, String body) {
	}

	/** An answer longer than its caller takes - the edge did answer. */
	public static final class AnswerTooLargeException extends IOException {
		private static final long serialVersionUID = 1L;

		public AnswerTooLargeException(int maxBytes) {
			super("the answer is over " + maxBytes + " bytes");
		}
	}

	/**
	 * One management call, its answer as it arrived - for a caller that must tell silence from a refusal, or pass on
	 * fields a newer node adds, which {@link #call} drops. Nothing is logged: the caller has the exception.
	 *
	 * @param responseTimeoutMillis how long to wait for the answer; {@link #CONNECTION_TIMEOUT} is every other call's
	 * @param maxBytes              the longest body to read
	 * @throws AnswerTooLargeException when the body is longer; the rest of it is not read
	 * @throws IOException when the node could not be reached or did not answer in time
	 */
	public RawAnswer callRaw(Map<String, String> params, long responseTimeoutMillis, int maxBytes) throws IOException
	{
		HttpPost post = new HttpPost(frontCacheURI);
		post.setEntity(new UrlEncodedFormEntity(toPairs(params), StandardCharsets.UTF_8));
		return raw(post, responseTimeoutMillis, maxBytes);
	}

	/** The node's Prometheus scrape, {@code /fc-metrics}, as {@link #callRaw} answers. Its refusals are HTTP statuses. */
	public RawAnswer metricsRaw(long responseTimeoutMillis, int maxBytes) throws IOException
	{
		return raw(new org.apache.hc.client5.http.classic.methods.HttpGet(
				frontCacheURL + (frontCacheURL.endsWith("/") ? "" : "/") + "fc-metrics"), responseTimeoutMillis, maxBytes);
	}

	private RawAnswer raw(org.apache.hc.client5.http.classic.methods.HttpUriRequestBase request, long responseTimeoutMillis,
			int maxBytes) throws IOException
	{
		request.setConfig(RequestConfig.custom()
				.setCookieSpec(StandardCookieSpec.IGNORE)
				.setResponseTimeout(Timeout.ofMilliseconds(responseTimeoutMillis))
				.build());
		if (null != apiKey)
			request.addHeader("Authorization", "Bearer " + apiKey);

		try (ClassicHttpResponse response = client.executeOpen(null, request, null))
		{
			// the bytes, not EntityUtils.toString: without a charset in the Content-Type - a node's JSON names none -
			// that reads ISO-8859-1
			byte[] body = (null == response.getEntity()) ? new byte[0]
					: response.getEntity().getContent().readNBytes(maxBytes + 1);
			if (maxBytes < body.length)
			{
				request.cancel();   // or closing the response reads the rest of it
				throw new AnswerTooLargeException(maxBytes);
			}
			return new RawAnswer(response.getCode(), new String(body, StandardCharsets.UTF_8));
		}
	}

	/** Whether {@code response} is the ping a node answers an action it does not know with. */
	public static boolean isPing(ActionResponse response)
	{
		return null != response && FrontcacheAction.PING.equals(response.getAction());
	}

	private static List<NameValuePair> toPairs(Map<String, String> params)
	{
		List<NameValuePair> pairs = new ArrayList<NameValuePair>();
		for (Map.Entry<String, String> p : params.entrySet())
			pairs.add(new BasicNameValuePair(p.getKey(), p.getValue()));
		return pairs;
	}

	/**
	 * Reloads the edge's conf/resilience.properties.
	 *
	 * @return the outcome - {@code getWarnings()} carries what could not be applied - or null when the
	 *         edge could not be reached
	 */
	public ReloadResilienceActionResponse reloadResilience()
	{
		List<NameValuePair> urlParameters = new ArrayList<NameValuePair>();
		urlParameters.add(new BasicNameValuePair("action", FrontcacheAction.RELOAD_RESILIENCE));

		String responseStr = null;
		try {
			responseStr = requestFrontCache(urlParameters);
			return jsonMapper.readValue(responseStr.getBytes(), ReloadResilienceActionResponse.class);

		} catch (Exception e) {
			logger.error("Can't parse response. JSON format is expected for " + responseStr, e);
		}

		return null;
	}

	/**
	 * Reloads the edge's conf/dynamic-urls.conf.
	 *
	 * @return the outcome - {@code getPatternCount()} is how many patterns survived the parse - or
	 *         null when the edge could not be reached
	 */
	public ReloadDynamicUrlsActionResponse reloadDynamicURLs()
	{
		List<NameValuePair> urlParameters = new ArrayList<NameValuePair>();
		urlParameters.add(new BasicNameValuePair("action", FrontcacheAction.RELOAD_DYNAMIC_URLS));

		String responseStr = null;
		try {
			responseStr = requestFrontCache(urlParameters);
			return jsonMapper.readValue(responseStr.getBytes(), ReloadDynamicUrlsActionResponse.class);

		} catch (Exception e) {
			logger.error("Can't parse response. JSON format is expected for " + responseStr, e);
		}

		return null;
	}

	/** @deprecated pre-2.7 name of {@link #getResilienceConfigActionResponse()} */
	@Deprecated
	public GetResilienceConfigActionResponse getHystrixConfigActionResponse()
	{
		return getResilienceConfigActionResponse();
	}

	/** @deprecated pre-2.7 name of {@link #getResilienceConfig()} */
	@Deprecated
	public String getHystrixConfig()
	{
		return getResilienceConfig();
	}


	/**
	 *
	 * @return
	 */
	public GetFromCacheActionResponse getFromCacheActionResponse(String key)
	{
		List<NameValuePair> urlParameters = new ArrayList<NameValuePair>();
		urlParameters.add(new BasicNameValuePair("action", FrontcacheAction.GET_FROM_CACHE));
		urlParameters.add(new BasicNameValuePair("key", key));

		try {
			String responseStr = requestFrontCache(urlParameters);
			logger.debug("getFromCache(" + this + ") -> done");
			GetFromCacheActionResponse actionResponse = jsonMapper.readValue(responseStr.getBytes(), GetFromCacheActionResponse.class);
			return actionResponse;

		} catch (Exception e) {
			e.printStackTrace();
		}

		return null;
	}

	public WebResponse getFromCache(String key)
	{
		GetFromCacheActionResponse actionResponse = getFromCacheActionResponse(key);

		if (null == actionResponse)
			return null;

		return actionResponse.getValue();
	}

	/**
	 * Pushes a WebResponse entry into the remote node's cache.
	 * Used by the replication engine to write entries from a source edge to a target edge.
	 *
	 * @param key         the cache key (normalised path)
	 * @param webResponse the entry to store
	 * @return true if the entry was stored successfully
	 */
	public boolean putToCache(String key, WebResponse webResponse)
	{
		List<NameValuePair> urlParameters = new ArrayList<NameValuePair>();
		urlParameters.add(new BasicNameValuePair("action", FrontcacheAction.PUT_TO_CACHE));
		urlParameters.add(new BasicNameValuePair("key", key));

		try {
			String json = jsonMapper.writeValueAsString(webResponse);
			urlParameters.add(new BasicNameValuePair("webResponse", json));

			String responseStr = requestFrontCache(urlParameters);
			PutToCacheActionResponse actionResponse =
					jsonMapper.readValue(responseStr.getBytes(), PutToCacheActionResponse.class);
			return ActionResponse.RESPONSE_STATUS_OK.equals(actionResponse.getResponseStatus());
		} catch (Exception e) {
			logger.error("putToCache failed: key={}", key, e);
			return false;
		}
	}

	/**
	 * Fetches all cached keys from the remote node and returns them as a Set.
	 * Used by the replication engine to compute the diff between source and target.
	 *
	 * @return set of cached keys, or empty set on error
	 */
	public Set<String> getCachedKeysSet()
	{
		Set<String> keys = new HashSet<String>();
		ByteArrayOutputStream baos = new ByteArrayOutputStream();
		if (getCachedKeys(baos)) {
			try {
				String[] lines = baos.toString("UTF-8").split("\n");
				for (String line : lines) {
					String trimmed = line.trim();
					if (!trimmed.isEmpty()) {
						keys.add(trimmed);
					}
				}
			} catch (UnsupportedEncodingException e) {
				logger.error("Failed to parse keys", e);
			}
		}
		return keys;
	}

	/**
	 *
	 * @param urlParameters
	 * @return
	 * @throws IOException
	 */
	private String requestFrontCache(List<NameValuePair> urlParameters) throws IOException
	{
		return requestFrontCache(urlParameters, null);
	}

	/**
	 * @param responseTimeout how long to wait for the answer, in place of the socket's {@link #CONNECTION_TIMEOUT}
	 *                        (classic HttpClient 5 makes a request's response timeout the socket timeout of its
	 *                        exchange), or null
	 */
	private String requestFrontCache(List<NameValuePair> urlParameters, Timeout responseTimeout) throws IOException
	{
		HttpPost post = new HttpPost(frontCacheURI);
		if (null != responseTimeout)
			post.setConfig(RequestConfig.custom()
					.setCookieSpec(StandardCookieSpec.IGNORE)
					.setResponseTimeout(responseTimeout)
					.build());

//    	post.addHeader("Accept-Encoding", "gzip");

		if (null != apiKey)
			post.addHeader("Authorization", "Bearer " + apiKey);

		post.setEntity(new UrlEncodedFormEntity(urlParameters));

		StringBuilder result = new StringBuilder();
		ClassicHttpResponse response = client.executeOpen(null, post, null);
		try {
			BufferedReader rd = new BufferedReader(new InputStreamReader(response.getEntity().getContent()));

			String line = "";
			while ((line = rd.readLine()) != null) {
				result.append(line);
			}
		} finally {
			// close in finally so the pooled connection is released even if reading the body throws
			response.close();
		}

		return result.toString();
	}

	/**
	 * A fingerprint of the key this client sends - the start of its SHA-256, never the key (2.17.0): what a cache of an
	 * edge's answers about "this key" is keyed by beside the URL, so a changed key is a new entry. "" for no key.
	 */
	public String keyFingerprint() {
		if (null == apiKey || apiKey.isEmpty())
			return "";
		try {
			byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
					.digest(apiKey.getBytes(java.nio.charset.StandardCharsets.UTF_8));
			return java.util.HexFormat.of().formatHex(digest, 0, 8);
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 is required of every JDK", e);
		}
	}

	public String getFrontCacheURL() {
		return frontCacheURL;
	}

	/**
	 *  http://localhost:8080/ -> localhost:8080
	 * @return
	 */
	public String getName() {
		String name = frontCacheURL.trim();

		int idx = name.indexOf("//");
		if (-1 < idx)
			name = name.substring(idx + "//".length());

		idx = name.indexOf(":"); // localhost:8080 -> localhost
		if (-1 < idx)
			name = name.substring(0, idx);

//		idx = name.indexOf("/"); //
//		if (-1 < idx)
//			name = name.substring(0, idx);

		// e.g. localhost
		return name;
	}

	@Override
	public int hashCode() {
		final int prime = 31;
		int result = 1;
		result = prime * result + ((frontCacheURI == null) ? 0 : frontCacheURI.hashCode());
		return result;
	}

	@Override
	public boolean equals(Object obj) {
		if (this == obj)
			return true;
		if (obj == null)
			return false;
		if (getClass() != obj.getClass())
			return false;
		FrontCacheClient other = (FrontCacheClient) obj;
		if (frontCacheURI == null) {
			if (other.frontCacheURI != null)
				return false;
		} else if (!frontCacheURI.equals(other.frontCacheURI))
			return false;
		return true;
	}

	@Override
	public String toString() {
		return "FrontCacheClient [" + frontCacheURL + "]";
	}

}
