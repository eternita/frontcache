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
import static org.junit.Assert.assertTrue;

import java.util.Properties;

import org.frontcache.core.RequestContext;
import org.junit.After;
import org.junit.Test;

/**
 * {@code FcCommand.execute} charges an origin command's latency to its request's origin time (2.16.0,
 * {@code rate: cost=origin-time}) - only for a command that calls the origin for the client, only on a metered request,
 * success or failure alike, and at least 1 ms a call.
 */
public class FcCommandOriginTimeTest {

	private static final String GROUP = "test.example.com";

	@After
	public void tearDown() {
		FcResilienceRegistry.reset();
		FcCommandMetrics.reset();
		FcThreadPools.shutdownAll();
		FcResilienceConfig.reset();
	}

	@Test
	public void anOriginCallIsChargedToAMeteredRequest() {
		semaphore("OriginTime-Slow");
		RequestContext context = new RequestContext();
		context.meterOriginTime();

		new Call("OriginTime-Slow", context, true, 30, false).execute();
		new Call("OriginTime-Slow", context, true, 0, false).execute();

		long millis = context.closeOriginTime();
		assertTrue("30 ms and at least 1 for the fast one, summed: " + millis, millis >= 31 && millis < 5000);
	}

	@Test
	public void aFailedCallStillCostTheOrigin() {
		semaphore("OriginTime-Failing");
		RequestContext context = new RequestContext();
		context.meterOriginTime();

		assertEquals("fallback", new Call("OriginTime-Failing", context, true, 10, true).execute());
		assertTrue(context.closeOriginTime() >= 10);
	}

	@Test
	public void aCommandThatIsNotTheClientsOriginCallIsNotCharged() {
		semaphore("OriginTime-Other");
		RequestContext context = new RequestContext();
		context.meterOriginTime();

		new Call("OriginTime-Other", context, false, 10, false).execute();
		assertEquals(0, context.closeOriginTime());
	}

	@Test
	public void aRequestNoRuleMetersPaysNothingAndAClosedMeterTakesNothing() {
		semaphore("OriginTime-Unmetered");
		RequestContext unmetered = new RequestContext();
		new Call("OriginTime-Unmetered", unmetered, true, 5, false).execute();
		assertEquals(0, unmetered.closeOriginTime());

		RequestContext metered = new RequestContext();
		metered.meterOriginTime();
		new Call("OriginTime-Unmetered", metered, true, 5, false).execute();
		long atSettle = metered.closeOriginTime();
		new Call("OriginTime-Unmetered", metered, true, 5, false).execute(); // an async include finishing late
		assertEquals("closed at the settle", atSettle, metered.closeOriginTime());
	}

	@Test
	public void anIncludesContextSharesTheMeterAndACopyDoesNot() {
		RequestContext page = new RequestContext();
		page.meterOriginTime();
		page.forInclude("include").addOriginTime(7);
		page.copy().addOriginTime(1000); // a soft refresh's context
		assertEquals(7, page.closeOriginTime());
	}

	private static void semaphore(String commandKey) {
		Properties props = new Properties();
		props.setProperty("hystrix.command." + commandKey + ".execution.isolation.strategy", "SEMAPHORE");
		FcResilienceConfig.install(props);
	}

	private static class Call extends FcCommand<String> {
		private final RequestContext context;
		private final boolean originCall;
		private final long sleepMillis;
		private final boolean fail;

		Call(String commandKey, RequestContext context, boolean originCall, long sleepMillis, boolean fail) {
			super(Setter.withGroupKey(GROUP).andCommandKey(commandKey));
			this.context = context;
			this.originCall = originCall;
			this.sleepMillis = sleepMillis;
			this.fail = fail;
		}

		@Override
		protected String run() throws Exception {
			if (0 < sleepMillis)
				Thread.sleep(sleepMillis);
			if (fail)
				throw new IllegalStateException("origin down");
			return "ok";
		}

		@Override
		protected String getFallback() {
			return "fallback";
		}

		@Override
		protected boolean isClientOriginCall() {
			return originCall;
		}

		@Override
		protected RequestContext eventContext() {
			return context;
		}
	}

}
