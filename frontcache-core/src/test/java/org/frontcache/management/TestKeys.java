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
package org.frontcache.management;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HexFormat;

/** Secrets, their hashes, a keys file in a temp directory and a clock a test moves. */
final class TestKeys {

	static final String CMS = "fck_" + "1".repeat(64);
	static final String PROMETHEUS = "fck_" + "2".repeat(64);
	static final String CONSOLE = "fck_" + "3".repeat(64);
	static final String CONSOLE_OLD = "fck_" + "4".repeat(64);
	static final String CONTRACTOR = "fck_" + "5".repeat(64);

	private TestKeys() {
	}

	/** {@code sha256:<hex>} of the secret's UTF-8 bytes. */
	static String hash(String secret) {
		return "sha256:" + hex(secret);
	}

	/** The bare hex digest - what a message must never contain. */
	static String hex(String secret) {
		return HexFormat.of().formatHex(ManagementKey.sha256(secret.getBytes(StandardCharsets.UTF_8)));
	}

	static File write(File file, String content) throws IOException {
		Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
		// a rewrite within the same millisecond and of the same size would keep the stamp
		file.setLastModified(file.lastModified() + 1_000L + (long) (Math.random() * 1_000));
		return file;
	}

	/** A clock a test sets. */
	static final class MovingClock extends Clock {
		private Instant now;

		MovingClock(Instant now) {
			this.now = now;
		}

		void advance(long millis) {
			now = now.plusMillis(millis);
		}

		void set(Instant instant) {
			now = instant;
		}

		@Override
		public ZoneId getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}

		@Override
		public Instant instant() {
			return now;
		}
	}
}
