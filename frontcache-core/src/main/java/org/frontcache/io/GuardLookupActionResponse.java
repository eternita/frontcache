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

import java.util.ArrayList;
import java.util.List;

import org.frontcache.guard.GuardJournal;
import org.frontcache.guard.GuardJournalEntry;
import org.frontcache.guard.GuardLogSearch;
import org.frontcache.guard.GuardLookup;

/**
 * Response for {@code guard-lookup} (2.17.0): what this node did to a request id or an address, and what it
 * holds against the address now.
 *
 * <p><b>Read {@link #getCoverage()} and {@link #getSince()} before reading an empty {@link #getEntries()}</b>: the
 * journal is bounded and in memory, so "nothing found" for a request older than a ring's oldest entry, or from before
 * the node started, says nothing - the failed-requests log is the record for those.
 *
 * <p>{@code day=<yyyy-MM-dd>} with a request id also searches that day's failed-requests log on the node
 * ({@link #getLog()}) - for a ticket older than the journal reaches. Its own answer says whether it could search and
 * how far it read.
 *
 * <p>A node older than 2.17.0 answers the action with a ping ({@code FrontCacheClient.isPing}), which parses into this
 * class with {@code responseStatus=OK} and nothing in it - never read one as "nothing found".
 */
public class GuardLookupActionResponse extends ActionResponse {

	/** {@link #getQuery()} of a lookup by request id. */
	public static final String BY_REQUEST_ID = "request-id";
	/** {@link #getQuery()} of a lookup by address. */
	public static final String BY_ADDRESS = "address";

	private String node;
	private String query;
	private String value;
	private long since;
	private long failed;
	private List<GuardJournal.Coverage> coverage = new ArrayList<>();
	private List<GuardJournalEntry> entries = new ArrayList<>();
	private List<GuardLookup.AddressFacts> addresses = new ArrayList<>();
	private GuardLogSearch.Result log;

	public GuardLookupActionResponse() { // for JSON mapper
		setAction(FrontcacheAction.GUARD_LOOKUP);
		setResponseStatus(RESPONSE_STATUS_OK);
	}

	/** @return the node's {@code front-cache.id} */
	public String getNode() {
		return node;
	}

	public void setNode(String node) {
		this.node = node;
	}

	/** @return {@link #BY_REQUEST_ID} or {@link #BY_ADDRESS} */
	public String getQuery() {
		return query;
	}

	public void setQuery(String query) {
		this.query = query;
	}

	/** @return the request id, or the canonical address, looked up */
	public String getValue() {
		return value;
	}

	public void setValue(String value) {
		this.value = value;
	}

	/** @return when the journal started (the node's start), millis - nothing before it is in {@link #getEntries()} */
	public long getSince() {
		return since;
	}

	public void setSince(long since) {
		this.since = since;
	}

	/** @return the answers that could not be journaled since {@link #getSince()} */
	public long getFailed() {
		return failed;
	}

	public void setFailed(long failed) {
		this.failed = failed;
	}

	/** @return how far back each ring of the journal reaches */
	public List<GuardJournal.Coverage> getCoverage() {
		return coverage;
	}

	public void setCoverage(List<GuardJournal.Coverage> coverage) {
		this.coverage = (null == coverage) ? new ArrayList<>() : coverage;
	}

	/** @return the journal's entries for the query, newest first */
	public List<GuardJournalEntry> getEntries() {
		return entries;
	}

	public void setEntries(List<GuardJournalEntry> entries) {
		this.entries = (null == entries) ? new ArrayList<>() : entries;
	}

	/**
	 * @return what the node holds now against the address asked - or each address the request id's entries name, the
	 *         journal's and the log's
	 */
	public List<GuardLookup.AddressFacts> getAddresses() {
		return addresses;
	}

	public void setAddresses(List<GuardLookup.AddressFacts> addresses) {
		this.addresses = (null == addresses) ? new ArrayList<>() : addresses;
	}

	/**
	 * @return the failed-requests log search {@code day=} asked for - whether it searched, the files and how far it read,
	 *         the lines of the request id; null when no day was asked
	 */
	public GuardLogSearch.Result getLog() {
		return log;
	}

	public void setLog(GuardLogSearch.Result log) {
		this.log = log;
	}
}
