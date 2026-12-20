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
package org.frontcache.agent;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public class FrontCacheAgentCluster {

	private Set<FrontCacheAgent> fcCluster = new HashSet<FrontCacheAgent>();

	private final static String DEFAULT_CLUSTER_CONFIG_NAME = "frontcache-cluster.conf";

	private final static String API_KEY_CONFIG_FILE = "frontcache-api-key.conf";

	private final static String DEFAULT_API_KEY = "";

	private static final int THREAD_AMOUNT = 4;

	private ExecutorService executor = Executors.newFixedThreadPool(THREAD_AMOUNT);

	private static final long FRONTCACHE_CLIENT_TIMEOUT = 5*1000; // 5 second

	public FrontCacheAgentCluster(Collection<String> fcURLSet, String apiKey)
	{
		for (String url : fcURLSet)
			fcCluster.add(new FrontCacheAgent(url, apiKey));
	}

	public FrontCacheAgentCluster(FrontCacheAgent ... fcClients)
	{
		for (FrontCacheAgent fcClient : fcClients)
			fcCluster.add(fcClient);
	}

	public FrontCacheAgentCluster(Collection<FrontCacheAgent> fcClients)
	{
		for (FrontCacheAgent fcClient : fcClients)
			fcCluster.add(fcClient);
	}

	public FrontCacheAgentCluster()
	{
		this(DEFAULT_CLUSTER_CONFIG_NAME);
	}

	public FrontCacheAgentCluster(String configResourceName)
	{
		Set<String> fcURLSet = loadFrontcacheClusterNodes(configResourceName);
		String apiKey = loadApiKey();

		for (String url : fcURLSet)
			fcCluster.add(new FrontCacheAgent(url, apiKey));
	}

	public void close()
	{
		executor.shutdown();
	}

	private String loadApiKey()
	{
		String apiKey = DEFAULT_API_KEY;
		BufferedReader confReader = null;
		InputStream is = null;
		try
		{
			is = FrontCacheAgentCluster.class.getClassLoader().getResourceAsStream(API_KEY_CONFIG_FILE);
			if (null == is)
			{
				return apiKey;
			}

			confReader = new BufferedReader(new InputStreamReader(is, "UTF-8"));
			apiKey = confReader.readLine();
			if (null == apiKey)
				apiKey = "";

		} catch (Exception e) {
			// TODO: log ...
//			throw new RuntimeException("Frontcache cluster nodes can't be loaded from " + configName, e);
		} finally {
			if (null != confReader)
			{
				try {
					confReader.close();
				} catch (IOException e) { }
			}
			if (null != is)
			{
				try {
					is.close();
				} catch (IOException e) { }
			}
		}

		return apiKey;
	}

	private Set<String> loadFrontcacheClusterNodes(String configName) {
		Set<String> fcURLSet = new HashSet<String>();
		BufferedReader confReader = null;
		InputStream is = null;
		try
		{
			is = FrontCacheAgentCluster.class.getClassLoader().getResourceAsStream(configName);
			if (null == is)
				throw new RuntimeException("Frontcache cluster nodes can't be loaded from " + configName);

			confReader = new BufferedReader(new InputStreamReader(is, "UTF-8"));
			String clusterNodeURLStr;
			while ((clusterNodeURLStr = confReader.readLine()) != null) {

				if (clusterNodeURLStr.trim().startsWith("#")) // handle comments
					continue;

				if (0 == clusterNodeURLStr.trim().length()) // skip empty
					continue;

				fcURLSet.add(clusterNodeURLStr);
			}

		} catch (Exception e) {
			throw new RuntimeException("Frontcache cluster nodes can't be loaded from " + configName, e);
		} finally {
			if (null != confReader)
			{
				try {
					confReader.close();
				} catch (IOException e) { }
			}
			if (null != is)
			{
				try {
					is.close();
				} catch (IOException e) { }
			}
		}
		return fcURLSet;
	}

	/**
	 * Invalidates cached entries - the {@code invalidate} action. The filter is text, never a pattern: on disk (L2, the
	 * default tier) it removes the entry of exactly that path (scheme and host ignored) and every entry the origin tagged
	 * with it ({@code x-frontcache-component-tags}); in memory (entries stored with cache-level L1) every key containing
	 * it. {@code "*"} empties the node. A product's pages and fragments are cleared by the tag they share.
	 *
	 * @param filter a path, a tag, or {@code "*"}
	 * @return each node's answer, by node
	 */
	public Map<String, String> removeFromCache(String filter)
	{
		Map<String, String> response = new ConcurrentHashMap<String, String>();
        List<Future<InvalidationResponse>> futureList = new ArrayList<Future<InvalidationResponse>>();

		fcCluster.forEach(client -> futureList.add(executor.submit(new InvalidationCaller(client, filter))));

		futureList.forEach(f ->
					{
			            try {
			            	InvalidationResponse result = f.get(FRONTCACHE_CLIENT_TIMEOUT, TimeUnit.MILLISECONDS);

			            	if (null != result)
			            		response.put(result.getName(), result.getResponse());

			            } catch (TimeoutException | InterruptedException | ExecutionException e) {
			                f.cancel(true);
			                System.out.println("timeout (" + FRONTCACHE_CLIENT_TIMEOUT + ") reached for invalidation. Some cache instances may not invalidated ");
			            }
					}
				);

		return response;
	}

	/**
	 * Empties every node of the cluster - {@code invalidate} with {@code filter=*}, replicated entries included. It sent
	 * no filter value before 2.17.0, which a node read as an empty filter: the in-memory tier emptied, the disk tier
	 * untouched.
	 *
	 * @return each node's answer, by node
	 */
	public Map<String, String> removeFromCacheAll()
	{
		return removeFromCache("*");
	}

}


/**
 *
 */
class InvalidationResponse {

	private String name;
	private String response;

	public InvalidationResponse(String name, String response) {
		super();
		this.name = name;
		this.response = response;
	}

	public String getName() {
		return name;
	}

	public String getResponse() {
		return response;
	}

}

/**
 *
 */
class InvalidationCaller implements Callable<InvalidationResponse> {

	private FrontCacheAgent fcClient;
	private String filter;

	public InvalidationCaller(FrontCacheAgent fcClient, String filter) {
		super();
		this.fcClient = fcClient;
		this.filter = filter;
	}

    @Override
    public InvalidationResponse call() throws Exception {
		String resp = fcClient.removeFromCache(filter);
		return new InvalidationResponse(fcClient.getFrontCacheURL(), resp);
    }
}

