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

import org.frontcache.core.TlsFingerprint;

/**
 * {@code get-node-stats}' {@code tlsFingerprint} (2.16.0): the header this node reads the visitor's TLS fingerprint
 * from and how many top-level requests ended in each state since it started - the same four counts as
 * {@code frontcache_tls_fingerprint_requests_total{state}}. Null on a node with no header configured (and absent from a
 * node before 2.16.0). One value across all traffic, or {@code untrusted} growing, is a wiring problem, not a finding:
 * a TLS-terminating hop in front of the fingerprinting one, or a node reachable around its proxy.
 */
public class TlsFingerprintStats {

	private String header;
	private long present;
	private long absent;
	private long untrusted;
	private long malformed;

	public TlsFingerprintStats() { // for JSON mapper
	}

	/** @return this node's counts, or null when it reads no fingerprint */
	public static TlsFingerprintStats current() {
		TlsFingerprint fingerprint = TlsFingerprint.getInstance();
		if (!fingerprint.isConfigured())
			return null;
		TlsFingerprintStats stats = new TlsFingerprintStats();
		stats.header = fingerprint.headerName();
		stats.present = TlsFingerprint.count(TlsFingerprint.State.PRESENT);
		stats.absent = TlsFingerprint.count(TlsFingerprint.State.ABSENT);
		stats.untrusted = TlsFingerprint.count(TlsFingerprint.State.UNTRUSTED);
		stats.malformed = TlsFingerprint.count(TlsFingerprint.State.MALFORMED);
		return stats;
	}

	/** The configured header ({@code front-cache.tls-fingerprint.header}). */
	public String getHeader() {
		return header;
	}

	public void setHeader(String header) {
		this.header = header;
	}

	/** Requests with a JA4 from a trusted proxy. */
	public long getPresent() {
		return present;
	}

	public void setPresent(long present) {
		this.present = present;
	}

	/** Requests without the header. */
	public long getAbsent() {
		return absent;
	}

	public void setAbsent(long absent) {
		this.absent = absent;
	}

	/** Requests whose header came from a peer that is not a trusted proxy - dropped. */
	public long getUntrusted() {
		return untrusted;
	}

	public void setUntrusted(long untrusted) {
		this.untrusted = untrusted;
	}

	/** Requests whose header came from a trusted proxy and was not a JA4 - dropped. */
	public long getMalformed() {
		return malformed;
	}

	public void setMalformed(long malformed) {
		this.malformed = malformed;
	}
}
