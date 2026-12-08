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
package org.frontcache.resilience;

import static org.junit.Assert.assertEquals;

import java.util.Properties;

import org.frontcache.core.FCHeaders;
import org.frontcache.core.RequestContext;
import org.frontcache.resilience.FcCommandConfig.Isolation;
import org.junit.Test;

/**
 * {@code Cache-Input} must count client traffic, not the node's own includes.
 *
 * An {@code <fc:include>} that misses cache is fetched over HTTP against the {@code Host} header -
 * back through the CDN and in at this node's own front door - so it arrives as an ordinary request
 * and used to be tallied on the dashboard's headline circuit. On a production edge that read
 * ~1200/s against ~11/s of real client traffic. Fixing the cache keys removed the volume but not
 * the miscounting: a cache-missing include still re-enters, and in filter mode or a chained
 * topology it re-enters however includes are routed.
 *
 * The second half of this is the trap that made the change worth being careful about.
 * {@code FcResilienceConfig} resolves {@code resilience.command.<key>.<prop>}, then {@code default}
 * scope, then a built-in - and the shipped file sets {@code default} only for circuit-breaker
 * properties. So a brand-new command key would land on {@code THREAD}, {@code
 * maxConcurrentRequests=10}, {@code timeout=1000} on every node whose properties file predates it.
 * The command would work and then quietly shed into fallback fragments above 10 concurrent calls.
 * Inheritance is what prevents that, and it only helps if it is actually wired up - hence these
 * tests.
 */
public class CommandKeyInheritanceTest {

	/**
	 * A pre-2.9.0 file: no Include stanza, and the OLD command key spellings - i.e. every node that
	 * has not had its resilience.properties edited since the upgrade. Resolving {@code Cache-Include}
	 * against this walks the whole chain,
	 * {@code Cache-Include -> Include-Request -> Cache-Input -> Input-Request -> Input-Requests}, which is
	 * the case a single inheritance hop got wrong.
	 */
	private static Properties propertiesWithoutIncludeStanza()
	{
		Properties props = new Properties();
		props.setProperty("resilience.command.default.circuitBreaker.errorThresholdPercentage", "50");
		props.setProperty("resilience.command.Input-Requests.execution.isolation.strategy", "SEMAPHORE");
		props.setProperty("resilience.command.Input-Requests.execution.isolation.thread.timeoutInMilliseconds", "20000");
		props.setProperty("resilience.command.Input-Requests.execution.isolation.semaphore.maxConcurrentRequests", "500");
		return props;
	}

	/**
	 * The same file as a 2.9.0-2.14.x node has it: {@code Input-Request}, the client key's name before 2.15.0
	 * renamed it {@code Cache-Input} - the shipped file said it, so it is every node that has not edited
	 * resilience.properties since 2.15.0.
	 */
	private static Properties propertiesBefore2150()
	{
		Properties props = new Properties();
		props.setProperty("resilience.command.default.circuitBreaker.errorThresholdPercentage", "50");
		props.setProperty("resilience.command.Input-Request.execution.isolation.strategy", "SEMAPHORE");
		props.setProperty("resilience.command.Input-Request.execution.isolation.thread.timeoutInMilliseconds", "20000");
		props.setProperty("resilience.command.Input-Request.execution.isolation.semaphore.maxConcurrentRequests", "500");
		return props;
	}

	/** The same file with the current spellings - a node whose config HAS been updated. */
	private static Properties currentProperties()
	{
		Properties props = new Properties();
		props.setProperty("resilience.command.default.circuitBreaker.errorThresholdPercentage", "50");
		props.setProperty("resilience.command.Cache-Input.execution.isolation.strategy", "SEMAPHORE");
		props.setProperty("resilience.command.Cache-Input.execution.isolation.thread.timeoutInMilliseconds", "20000");
		props.setProperty("resilience.command.Cache-Input.execution.isolation.semaphore.maxConcurrentRequests", "500");
		return props;
	}

	private static RequestContext contextOfType(String requestType)
	{
		RequestContext context = new RequestContext();
		context.setRequestType(requestType);
		return context;
	}

	@Test
	public void aClientRequestStaysOnCacheInput()
	{
		assertEquals(FC_Total.COMMAND_KEY_CACHE_INPUT,
				FC_Total.commandKeyFor(contextOfType(FCHeaders.COMPONENT_TOPLEVEL)));
	}

	/** The regression: an include re-entering the front door must not be counted as client traffic. */
	@Test
	public void anIncludeComingBackThroughTheFrontDoorIsCountedSeparately()
	{
		assertEquals(FC_Total.COMMAND_KEY_CACHE_INCLUDE,
				FC_Total.commandKeyFor(contextOfType(FCHeaders.COMPONENT_INCLUDE)));

		assertEquals("an async include is still an include",
				FC_Total.COMMAND_KEY_CACHE_INCLUDE,
				FC_Total.commandKeyFor(contextOfType(FCHeaders.COMPONENT_ASYNC_INCLUDE)));
	}

	/**
	 * The cache warmer's requests go on their own circuit, checked before the include branch. Without
	 * it a warm run reads as a traffic spike on the headline number and takes Cache-Input's bulkhead
	 * permits away from real visitors.
	 */
	@Test
	public void aWarmRequestIsCountedAsWarmRequest()
	{
		RequestContext warm = contextOfType(FCHeaders.COMPONENT_TOPLEVEL);
		warm.setWarmRequest(org.frontcache.warmer.WarmRequest.MODE_FILL);
		assertEquals(FC_Total.COMMAND_KEY_WARM_REQUEST, FC_Total.commandKeyFor(warm));
		assertEquals("Warm-Request", FC_Total.COMMAND_KEY_WARM_REQUEST);
	}

	/**
	 * Warm-Request is new, not a rename - so on an un-edited file it must inherit what a warm request
	 * ran under before the key existed, all the way down the chain to the pre-2.9.0 spelling. Landing
	 * on the built-in timeout=1000 would make every page slower than a second fail to warm.
	 */
	@Test
	public void warmRequestInheritsCacheInputThroughTheWholeChain()
	{
		FcCommandConfig warm = new FcResilienceConfig(propertiesWithoutIncludeStanza())
				.forCommand(FcCommandKeys.WARM_REQUEST, null);

		assertEquals(Isolation.SEMAPHORE, warm.getIsolation());
		assertEquals("must not fall back to the built-in 1000ms", 20000, warm.getTimeoutMs());
		assertEquals("must not fall back to the built-in 10 permits", 500, warm.getSemaphoreMaxConcurrentRequests());

		FcCommandConfig current = new FcResilienceConfig(currentProperties()).forCommand(FcCommandKeys.WARM_REQUEST, null);
		assertEquals(20000, current.getTimeoutMs());
	}

	@Test
	public void anExplicitWarmRequestStanzaWins()
	{
		Properties props = currentProperties();
		props.setProperty("resilience.command.Warm-Request.execution.isolation.semaphore.maxConcurrentRequests", "8");

		FcCommandConfig warm = new FcResilienceConfig(props).forCommand(FcCommandKeys.WARM_REQUEST, null);
		assertEquals(8, warm.getSemaphoreMaxConcurrentRequests());
		assertEquals("what it did not set is still inherited", 20000, warm.getTimeoutMs());
	}

	/**
	 * A context that never went through {@code init()} cannot happen for a real request, but the
	 * conservative answer matters: an unknown request stays visible in the headline number instead of
	 * being filed away as an include.
	 */
	@Test
	public void anUnclassifiedRequestCountsAsClientTraffic()
	{
		assertEquals(FC_Total.COMMAND_KEY_CACHE_INPUT, FC_Total.commandKeyFor(contextOfType(null)));
		assertEquals(FC_Total.COMMAND_KEY_CACHE_INPUT, FC_Total.commandKeyFor(contextOfType("something-else")));
	}

	/**
	 * The load-bearing one. On an un-updated properties file the new key must pick up the client key's
	 * tuning, NOT the built-in defaults - otherwise the split silently caps includes at 10 concurrent
	 * with a 1-second timeout.
	 */
	@Test
	public void cacheIncludeInheritsTheClientKeyWhenTheFileSaysNothing()
	{
		FcResilienceConfig config = new FcResilienceConfig(propertiesWithoutIncludeStanza());

		FcCommandConfig includes = config.forCommand(FC_Total.COMMAND_KEY_CACHE_INCLUDE, null);

		assertEquals("must not fall back to the built-in THREAD", Isolation.SEMAPHORE, includes.getIsolation());
		assertEquals("must not fall back to the built-in 1000ms", 20000, includes.getTimeoutMs());
		assertEquals("must not fall back to the built-in 10 permits", 500, includes.getSemaphoreMaxConcurrentRequests());
	}

	/** Inheritance is per property: a partial stanza overrides only what it sets. */
	@Test
	public void anExplicitIncludeStanzaOverridesInheritancePerProperty()
	{
		Properties props = propertiesWithoutIncludeStanza();
		props.setProperty("resilience.command.Cache-Include.execution.isolation.semaphore.maxConcurrentRequests", "25");

		FcCommandConfig includes = new FcResilienceConfig(props)
				.forCommand(FC_Total.COMMAND_KEY_CACHE_INCLUDE, null);

		assertEquals("the explicit value must win", 25, includes.getSemaphoreMaxConcurrentRequests());
		assertEquals("what it did not set must still be inherited", 20000, includes.getTimeoutMs());
		assertEquals(Isolation.SEMAPHORE, includes.getIsolation());
	}

	/** The legacy hystrix.* prefix is inherited too - it is the same stanza under an older name. */
	@Test
	public void inheritanceAlsoSeesTheLegacyHystrixPrefix()
	{
		Properties props = new Properties();
		props.setProperty("hystrix.command.Input-Requests.execution.isolation.strategy", "SEMAPHORE");
		props.setProperty("hystrix.command.Input-Requests.execution.isolation.thread.timeoutInMilliseconds", "17000");

		FcCommandConfig includes = new FcResilienceConfig(props)
				.forCommand(FC_Total.COMMAND_KEY_CACHE_INCLUDE, null);

		assertEquals(Isolation.SEMAPHORE, includes.getIsolation());
		assertEquals(17000, includes.getTimeoutMs());
	}

	/**
	 * Inheritance must not shadow an explicit {@code default} stanza for OTHER keys, and must not
	 * make the client key inherit from anything but its own old names.
	 */
	@Test
	public void otherKeysAreUnaffected()
	{
		Properties props = propertiesWithoutIncludeStanza();
		props.setProperty("resilience.command.default.execution.isolation.thread.timeoutInMilliseconds", "3000");

		FcResilienceConfig config = new FcResilienceConfig(props);

		assertEquals("an unrelated key still takes default scope", 3000,
				config.forCommand(FcCommandKeys.CACHE_HIT, null).getTimeoutMs());
		assertEquals("Cache-Input keeps its own value", 20000,
				config.forCommand(FC_Total.COMMAND_KEY_CACHE_INPUT, null).getTimeoutMs());
	}

	// ---- the 2.9.0 command-key renames ------------------------------------------------------------

	/**
	 * The whole point of {@link FcCommandKeys#LEGACY_COMMAND_KEYS}. Renaming a command key resets that
	 * command to the built-in defaults on every node whose resilience.properties still says the old
	 * name - and for an origin call tuned to ten seconds, landing on {@code timeout=1000} is not a
	 * metrics change, it is an outage under load. Each new key falls back on its old name instead.
	 */
	@Test
	public void everyRenamedKeyInheritsFromItsOldName()
	{
		Properties props = new Properties();
		props.setProperty("resilience.command.Input-Requests.execution.isolation.thread.timeoutInMilliseconds", "20000");
		props.setProperty("resilience.command.Origin-Hits.execution.isolation.thread.timeoutInMilliseconds", "21000");
		props.setProperty("resilience.command.Cache-Origin-http.execution.isolation.thread.timeoutInMilliseconds", "22000");
		props.setProperty("resilience.command.Cache-Hits.execution.isolation.thread.timeoutInMilliseconds", "1500");

		FcResilienceConfig config = new FcResilienceConfig(props);

		assertEquals(20000, config.forCommand(FcCommandKeys.CACHE_INPUT, null).getTimeoutMs());
		assertEquals(21000, config.forCommand(FcCommandKeys.CACHE_BYPASS, null).getTimeoutMs());
		assertEquals(22000, config.forCommand(FcCommandKeys.CACHE_MISS, null).getTimeoutMs());
		assertEquals(1500, config.forCommand(FcCommandKeys.CACHE_HIT, null).getTimeoutMs());
	}

	/**
	 * The chain, which is what a single inheritance hop got wrong. An un-edited file has neither an
	 * Include stanza nor the new spelling of anything, so {@code Cache-Include} only reaches a real
	 * value by going through {@code Include-Request}, {@code Cache-Input} and {@code Input-Request} to
	 * {@code Input-Requests}.
	 */
	@Test
	public void cacheIncludeResolvesThroughTheWholeChainOnAPre290File()
	{
		FcCommandConfig includes = new FcResilienceConfig(propertiesWithoutIncludeStanza())
				.forCommand(FcCommandKeys.CACHE_INCLUDE, null);

		assertEquals("must not fall back to the built-in 1000ms", 20000, includes.getTimeoutMs());
		assertEquals("must not fall back to the built-in 10 permits", 500,
				includes.getSemaphoreMaxConcurrentRequests());
		assertEquals(Isolation.SEMAPHORE, includes.getIsolation());
	}

	/** And on an updated file the chain stops at {@code Cache-Input}, with the same answer. */
	@Test
	public void cacheIncludeResolvesOnACurrentFile()
	{
		FcCommandConfig includes = new FcResilienceConfig(currentProperties())
				.forCommand(FcCommandKeys.CACHE_INCLUDE, null);

		assertEquals(20000, includes.getTimeoutMs());
		assertEquals(500, includes.getSemaphoreMaxConcurrentRequests());
		assertEquals(Isolation.SEMAPHORE, includes.getIsolation());
	}

	// ---- the 2.15.0 renames: Input-Request -> Cache-Input, Include-Request -> Cache-Include ---------

	/**
	 * The file every 2.9.0-2.14.x node has - the shipped one said {@code Input-Request}. Without the
	 * rename's entries all three front-door keys would land on the built-in 1000 ms and 10 permits.
	 */
	@Test
	public void everyFrontDoorKeyResolvesOnAFileFromBefore2150()
	{
		FcResilienceConfig config = new FcResilienceConfig(propertiesBefore2150());

		for (String key : new String[] { FcCommandKeys.CACHE_INPUT, FcCommandKeys.CACHE_INCLUDE, FcCommandKeys.WARM_REQUEST })
		{
			FcCommandConfig command = config.forCommand(key, null);
			assertEquals(key + " must not fall back to the built-in 1000ms", 20000, command.getTimeoutMs());
			assertEquals(key + " must not fall back to the built-in 10 permits", 500,
					command.getSemaphoreMaxConcurrentRequests());
			assertEquals(key, Isolation.SEMAPHORE, command.getIsolation());
		}
	}

	/**
	 * The split hangs off {@code Include-Request}, not off {@code Cache-Include}: an operator who tuned
	 * includes under their 2.9.0 name keeps that tuning, rather than having it shadowed by the client
	 * key's - under either of the client key's names.
	 */
	@Test
	public void anIncludeRequestStanzaStillBeatsTheClientKey()
	{
		Properties before = propertiesBefore2150();
		before.setProperty("resilience.command.Include-Request.execution.isolation.semaphore.maxConcurrentRequests", "25");
		FcCommandConfig includes = new FcResilienceConfig(before).forCommand(FcCommandKeys.CACHE_INCLUDE, null);
		assertEquals(25, includes.getSemaphoreMaxConcurrentRequests());
		assertEquals("what it did not set is still the client key's", 20000, includes.getTimeoutMs());

		Properties current = currentProperties();
		current.setProperty("resilience.command.Include-Request.execution.isolation.semaphore.maxConcurrentRequests", "25");
		assertEquals(25, new FcResilienceConfig(current)
				.forCommand(FcCommandKeys.CACHE_INCLUDE, null).getSemaphoreMaxConcurrentRequests());
	}

	/** A half-migrated file carries both spellings of a front-door key: the new one wins. */
	@Test
	public void theNewFrontDoorNamesBeatTheOldOnes()
	{
		Properties props = new Properties();
		props.setProperty("resilience.command.Input-Request.execution.isolation.thread.timeoutInMilliseconds", "20000");
		props.setProperty("resilience.command.Cache-Input.execution.isolation.thread.timeoutInMilliseconds", "9000");
		props.setProperty("resilience.command.Include-Request.execution.isolation.thread.timeoutInMilliseconds", "21000");
		props.setProperty("resilience.command.Cache-Include.execution.isolation.thread.timeoutInMilliseconds", "8000");

		FcResilienceConfig config = new FcResilienceConfig(props);
		assertEquals(9000, config.forCommand(FcCommandKeys.CACHE_INPUT, null).getTimeoutMs());
		assertEquals(8000, config.forCommand(FcCommandKeys.CACHE_INCLUDE, null).getTimeoutMs());
		assertEquals("a warm request inherits the client key's new name first", 9000,
				config.forCommand(FcCommandKeys.WARM_REQUEST, null).getTimeoutMs());
	}

	/** The new name wins when a half-migrated file carries both. */
	@Test
	public void theCurrentNameBeatsTheOldOne()
	{
		Properties props = new Properties();
		props.setProperty("resilience.command.Cache-Origin-http.execution.isolation.thread.timeoutInMilliseconds", "22000");
		props.setProperty("resilience.command.Cache-Miss.execution.isolation.thread.timeoutInMilliseconds", "9000");

		assertEquals(9000, new FcResilienceConfig(props)
				.forCommand(FcCommandKeys.CACHE_MISS, null).getTimeoutMs());
	}

	/**
	 * The thread pool key was renamed too, and it fails harder than a command key when the fallback is
	 * missing: coreSize drops to threadpool.default, or to the built-in 10 on a file that never set a
	 * default, capping every origin call on the node at ten threads.
	 */
	@Test
	public void theRenamedThreadPoolKeyInheritsFromItsOldName()
	{
		Properties props = new Properties();
		props.setProperty("resilience.threadpool.OriginHitsPool.coreSize", "200");
		props.setProperty("resilience.threadpool.OriginHitsPool.maxQueueSize", "7");

		FcResilienceConfig config = new FcResilienceConfig(props);

		assertEquals("must not fall back to the built-in 10", 200,
				config.poolCoreSize(FcCommandKeys.ORIGIN_POOL));
		assertEquals(7, config.poolMaxQueueSize(FcCommandKeys.ORIGIN_POOL));
	}

	/** The legacy hystrix.threadpool.* prefix is inherited too - same stanza, older prefix. */
	@Test
	public void theRenamedThreadPoolKeyAlsoSeesTheLegacyPrefix()
	{
		Properties props = new Properties();
		props.setProperty("hystrix.threadpool.OriginHitsPool.coreSize", "150");

		assertEquals(150, new FcResilienceConfig(props).poolCoreSize(FcCommandKeys.ORIGIN_POOL));
	}

	/** The new pool name wins when a half-migrated file carries both. */
	@Test
	public void theCurrentThreadPoolNameBeatsTheOldOne()
	{
		Properties props = new Properties();
		props.setProperty("resilience.threadpool.OriginHitsPool.coreSize", "200");
		props.setProperty("resilience.threadpool.OriginPool.coreSize", "80");

		assertEquals(80, new FcResilienceConfig(props).poolCoreSize(FcCommandKeys.ORIGIN_POOL));
	}

	/**
	 * An un-renamed pool key must NOT pick the fallback up - only OriginPool inherits, and a
	 * differently-named pool still takes default scope like it always did.
	 */
	@Test
	public void otherPoolsAreUnaffected()
	{
		Properties props = new Properties();
		props.setProperty("resilience.threadpool.OriginHitsPool.coreSize", "200");
		props.setProperty("resilience.threadpool.default.coreSize", "30");

		assertEquals(30, new FcResilienceConfig(props).poolCoreSize("SomeOtherPool"));
	}

	/**
	 * {@code Cache-Miss} is two old keys combined, and it can only inherit from one of them. It takes
	 * {@code Cache-Origin-http}, the key every deployment mode used - a filter-mode node fetches its
	 * includes over HTTP. A node that tuned the two differently has to state {@code Cache-Miss}
	 * explicitly; this pins which one wins so that is a documented answer rather than map order.
	 */
	@Test
	public void cacheMissInheritsFromTheHttpKeyNotTheFilterOne()
	{
		Properties props = new Properties();
		props.setProperty("resilience.command.Cache-Origin-http.execution.isolation.thread.timeoutInMilliseconds", "22000");
		props.setProperty("resilience.command.Cache-Origin-filter.execution.isolation.thread.timeoutInMilliseconds", "33000");

		assertEquals(22000, new FcResilienceConfig(props)
				.forCommand(FcCommandKeys.CACHE_MISS, null).getTimeoutMs());
	}
}
