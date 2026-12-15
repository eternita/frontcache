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
package org.frontcache.plugin;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;

import org.frontcache.plugin.serve.EvidenceSigner;

/**
 * What a {@link FrontcachePlugin} may read from the node - handed to {@link FrontcachePlugin#start}, one per
 * plugin. Every answer is read when asked, so a plugin holding the context never holds a stale value.
 *
 * <p>Deliberately small: a plugin never receives the API key, the warm-request token, or a raw property of
 * {@code frontcache.properties}. A plugin bundled into the node's own class path may receive a richer context from
 * the core (an extension of this interface); a plugin written against this API cannot rely on it.
 */
public interface PluginContext {

	/** This plugin's manifest, as the node read and checked it. */
	PluginManifest manifest();

	/**
	 * The site's public hostname ({@code front-cache.default-domain}), or null when the node has none configured -
	 * never the placeholder.
	 */
	String publicDomain();

	/** The node's id ({@code front-cache.id}) - what an alert names the node by. */
	String nodeId();

	/** The core's version, e.g. {@code 2.13.0}. */
	String coreVersion();

	/** FRONTCACHE_HOME, or null for a node started without one. */
	File frontcacheHome();

	/**
	 * This plugin's own directory for state it keeps, {@code FRONTCACHE_HOME/plugins/<id>/data}, created on the
	 * first call; null for a node without FRONTCACHE_HOME or when it cannot be created.
	 */
	File dataDirectory();

	/**
	 * A client key (an event's {@code clientKey}, which is an address and therefore personal data) as a keyed
	 * hash: stable for the life of the process, so an alert can group by it and correlate, and not reversible. The
	 * key is in memory only and differs per node and per run. Null in, null out.
	 */
	String hashClientKey(String clientKey);

	/**
	 * {@link PluginKind#SERVE}: the node's signer of evidence cookies - what the core's {@code cookie-hmac:} predicate
	 * verifies. Null unless the node has a cookie secret ({@code front-cache.visitor.cookie-secret}) and this plugin
	 * declares {@code serve} and names at least one cookie in its manifest.
	 */
	default EvidenceSigner evidenceSigner() {
		return null;
	}

	/**
	 * Where this plugin runs background work - refreshing a list it writes, or the data its predicates answer from (a
	 * {@code decide} plugin answers from memory, never from I/O on the request thread). Threads the node shares between
	 * its plugins - daemon threads, so keep a task short and never block one forever; every task is wrapped, so one that
	 * throws is logged and a periodic one keeps its schedule. Tasks the plugin scheduled are cancelled when it stops - a
	 * {@code reload} included - so schedule them in {@link FrontcachePlugin#start}, and ask for the scheduler in every start: a stopped
	 * start's scheduler takes no task. {@code shutdown()} cancels this
	 * plugin's tasks only. Null only from a context that offers none (a test's own).
	 */
	default ScheduledExecutorService scheduler() {
		return null;
	}

	/**
	 * {@link PluginKind#MANAGE}: replaces {@code conf/lists/<name>.txt} atomically - the sanctioned way for a plugin to
	 * change what the core decides. A guard or bot rule reading the list ({@code client-ip:@lists/<name>.txt}, or
	 * {@code ja4:@lists/<name>.txt}) sees the new content at once, without a reload; the plugin decides nothing itself.
	 *
	 * <p>A list is of one kind. An <b>address list</b>: each line an address or a CIDR block ({@code 203.0.113.7},
	 * {@code 66.249.64.0/19}, IPv6 alike). A <b>fingerprint list</b> (2.16.0): each line a JA4 pattern
	 * ({@code t13d1516h2_8daaf6152771_02713d6af862}, {@code *_8daaf6152771_*}; at most 1,000 with a wildcard) - a node
	 * before 2.16.0 refuses one. Blank lines and {@code #} comments are kept as written. <b>Written whole or refused
	 * whole</b>: one entry that is neither, or a list of both kinds, refuses the write, and the list keeps what it had. The file starts with {@code # managed by plugin <id>}:
	 * a list another plugin manages, or one an operator wrote (a file whose first non-blank line is not the marker), is
	 * never overwritten. A file with no non-blank line (empty, or white space only) is claimed, as a missing one is
	 * (2.15.0): it holds nothing to protect.
	 *
	 * <p>A plugin that cannot write a list is reported {@code degraded} (2.15.0) - at once when the file is refused,
	 * after a minute of failed writes otherwise - and {@code started} again once the list is written. So retry a failed
	 * write rather than give up on it: the next write is what ends the state.
	 *
	 * @param name the list's name - lower case letters, digits, {@code .}, {@code _} and {@code -}, starting with a
	 *             letter or digit, at most 64 characters; {@code .txt} is added
	 * @param lines the entries, at most 100,000
	 * @return how many entries - address blocks or JA4 patterns - the list now holds
	 * @throws IllegalArgumentException naming the entries that are neither, a list of both kinds, or a name that is not
	 *                                  one
	 * @throws IOException when the file cannot be written, belongs to someone else, or the node has no FRONTCACHE_HOME
	 */
	default int writeList(String name, List<String> lines) throws IOException {
		throw new UnsupportedOperationException("this node does not offer writeList");
	}

	/**
	 * States that this plugin is running but not doing its job - the source it keeps a list from has not answered for
	 * too long, the data its answers come from could not be loaded - or, with null, that it is doing it again (2.16.0).
	 * It is how a plugin's own trouble reaches an operator: a plugin has no other way to say so that an alert can hear.
	 *
	 * <p>While a reason stands the node reports the plugin {@code degraded}, exactly as it does for a list that cannot
	 * be written: {@code get-node-stats} and the console's Plugins screen show the state with the reason,
	 * {@code frontcache_plugin_state} reads 0, and a {@code plugin.state} event says {@code degraded} - then
	 * {@code started} when the plugin reports null (and every list it writes is being written). <b>Nothing else
	 * changes</b>: the plugin stays started, and keeps its events, its endpoint, its actions and its tasks.
	 *
	 * <p>Call it when the state changes, or as often as is convenient: one event is emitted on entering the state and
	 * one on leaving it, and a later reason replaces the one shown without a new event. The reason is for an
	 * operator, and goes into the node's log, its stats and its alerts - one line, no secret and no visitor's address;
	 * the node keeps its first 500 characters. A blank reason is still a report: only null takes one back.
	 *
	 * <p>A report lasts until it is taken back or the plugin stops - a {@code reload} included - so state it again in
	 * {@link FrontcachePlugin#start} when it still holds; one made from {@link FrontcachePlugin#stop}, or after it, is
	 * ignored.
	 *
	 * <p>Added to {@code plugin-api 1} in 2.16.0: a node before that does not have the method, and a plugin compiled
	 * against it that calls it there gets a {@code NoSuchMethodError}. A plugin that must also run on an older node
	 * looks the method up ({@code PluginContext.class.getMethod("reportHealth", String.class)}) or catches the error,
	 * and goes without. A context that offers no health reporting (a test's own) ignores the call.
	 *
	 * @param reason what is wrong, for an operator; null when nothing is any more
	 */
	default void reportHealth(String reason) {
	}
}
