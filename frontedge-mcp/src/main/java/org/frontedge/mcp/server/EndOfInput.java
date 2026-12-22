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
package org.frontedge.mcp.server;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.CountDownLatch;

/** An input stream one can wait for the end of, while somebody else reads it. */
final class EndOfInput extends FilterInputStream {

	private final CountDownLatch ended = new CountDownLatch(1);

	EndOfInput(InputStream in) {
		super(in);
	}

	void await() {
		try {
			ended.await();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	@Override
	public int read() throws IOException {
		try {
			return seen(super.read());
		} catch (IOException e) {
			ended.countDown();
			throw e;
		}
	}

	@Override
	public int read(byte[] b, int off, int len) throws IOException {
		try {
			return seen(super.read(b, off, len));
		} catch (IOException e) {
			ended.countDown();
			throw e;
		}
	}

	private int seen(int read) {
		if (-1 == read)
			ended.countDown();
		return read;
	}
}
