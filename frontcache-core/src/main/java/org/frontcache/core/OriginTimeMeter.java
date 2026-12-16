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

import java.util.concurrent.atomic.LongAdder;

/**
 * The milliseconds the origin spent on one client request - its own fetch and every include fetched for it, summed
 * (2.16.0, {@code rate: cost=origin-time}). Put on a request's context by the guard only when a rule will read it
 * ({@link RequestContext#meterOriginTime()}), fed by {@code FcCommand.execute} for the origin commands (includes run on
 * worker threads, hence the adder), and read once, at the guard's settle, which closes it: a fetch finishing after the
 * client was answered - an async include - adds nothing.
 */
public final class OriginTimeMeter {

	private final LongAdder millis = new LongAdder();
	private volatile boolean closed;

	public void add(long ms)
	{
		if (!closed && 0 < ms)
			millis.add(ms);
	}

	/** @return the sum so far; every later {@link #add} is ignored */
	public long close()
	{
		closed = true;
		return millis.sum();
	}

}
