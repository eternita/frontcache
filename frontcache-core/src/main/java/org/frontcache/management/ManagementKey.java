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

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Set;

/**
 * One line of {@code conf/management-keys.conf}: a name, its scopes and the SHA-256 of its secret.
 *
 * <p>{@link #toString()} names the key and its scopes only - never a hash, so a log line or an exception message
 * built from a key quotes nothing secret-derived.
 *
 * @param line     the line it was read from, for messages
 * @param hash     the SHA-256 of the secret's UTF-8 bytes, 32 bytes
 * @param previous a second secret's hash, accepted through {@code until}; null when none
 * @param until    the last day (UTC) {@code previous} is accepted; null exactly when {@code previous} is
 * @param expires  the last day (UTC) the key is accepted at all; null when it does not expire
 */
public record ManagementKey(String name, Set<ManagementScope> scopes, byte[] hash, byte[] previous, LocalDate until,
		LocalDate expires, int line) {

	public ManagementKey {
		scopes = Set.copyOf(scopes);
		hash = hash.clone();
		previous = (null == previous) ? null : previous.clone();
	}

	/** Whether the key is accepted on this day (UTC): through the end of its {@code expires} day. */
	public boolean isValidOn(LocalDate today) {
		return null == expires || !today.isAfter(expires);
	}

	/** Whether {@code previous} is accepted on this day: it exists and its {@code until} day has not ended. */
	public boolean isPreviousValidOn(LocalDate today) {
		return null != previous && !today.isAfter(until);
	}

	/**
	 * Eight hex digits that tell two keys apart without either hash: the start of the SHA-256 of the hash. Two nodes'
	 * files compare by it; a hash cannot be read back from it.
	 */
	public String fingerprint() {
		return fingerprintOf(hash);
	}

	/** The previous secret's {@link #fingerprint()}, or null. */
	public String previousFingerprint() {
		return (null == previous) ? null : fingerprintOf(previous);
	}

	static String fingerprintOf(byte[] hash) {
		return HexFormat.of().formatHex(sha256(hash), 0, 4);
	}

	static byte[] sha256(byte[] bytes) {
		try {
			return MessageDigest.getInstance("SHA-256").digest(bytes);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 is required of every JDK", e);
		}
	}

	@Override
	public boolean equals(Object other) {
		if (!(other instanceof ManagementKey key))
			return false;
		return name.equals(key.name) && scopes.equals(key.scopes) && Arrays.equals(hash, key.hash)
				&& Arrays.equals(previous, key.previous) && java.util.Objects.equals(until, key.until)
				&& java.util.Objects.equals(expires, key.expires) && line == key.line;
	}

	@Override
	public int hashCode() {
		return java.util.Objects.hash(name, scopes, Arrays.hashCode(hash), Arrays.hashCode(previous), until, expires, line);
	}

	@Override
	public String toString() {
		return "ManagementKey[" + name + " " + scopes + (null == expires ? "" : " expires " + expires)
				+ (null == previous ? "" : " previous until " + until) + "]";
	}
}
