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
package org.frontcache.plugin.host;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.frontcache.FCConfig;
import org.frontcache.io.ConfigFile;
import org.frontcache.io.ConfigRedaction;
import org.frontcache.plugin.PluginConfigException;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigException;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigParseOptions;
import com.typesafe.config.ConfigResolveOptions;
import com.typesafe.config.ConfigSyntax;

/**
 * Reading a plugin's {@code conf/<config>}: HOCON, parsed and resolved here - {@code ${?ENV}} included - so a plugin
 * is handed a {@code Config} it can read without throwing {@code NotResolved}, and never opens a file.
 */
final class PluginConfigs {

	/** What {@code conf/} file names a plugin may not take: the core's own, whatever their extension. */
	static final Set<String> CORE_FILES;
	static {
		java.util.Set<String> names = new java.util.TreeSet<>();
		for (ConfigFile configFile : ConfigFile.values())
			names.add(configFile.getFileName());
		names.add("frontcache.properties");
		// who may call the management API: a plugin claiming it as its config could write it through set-config
		names.add(org.frontcache.management.ManagementKeysFile.FILE_NAME);
		names.add("frontcache-console.conf");
		CORE_FILES = java.util.Collections.unmodifiableSet(names);
	}

	/** One read: the config, and whether the file was there. */
	record Read(Config config, boolean absent) {
	}

	/** Reads {@code conf/<file>} as every other conf file is read: FRONTCACHE_HOME, then the class path. */
	static final Function<String, String> FCCONFIG = PluginConfigs::fromFCConfig;

	/** Where a file's content comes from - {@link #FCCONFIG}; tests replace it. Null content: absent. */
	static volatile Function<String, String> source = FCCONFIG;

	private PluginConfigs() {
	}

	/**
	 * Reads, parses and resolves {@code conf/<fileName>}; an absent file is an empty config.
	 *
	 * @param mayHoldSecrets the reason for a refusal must quote nothing of the file: {@code get-node-stats} and
	 *                       {@code ConfigReloaded} carry it to whoever may only read. The parser's own does quote
	 * @throws PluginConfigException when it does not parse or a required substitution is unset
	 */
	static Read read(String fileName, boolean mayHoldSecrets) throws PluginConfigException {
		String content;
		try {
			content = source.apply(fileName);
		} catch (RuntimeException e) {
			throw new PluginConfigException("conf/" + fileName + " cannot be read: " + e.getMessage());
		}
		if (null == content)
			return new Read(ConfigFactory.empty("conf/" + fileName + " (absent)"), true);
		try {
			return new Read(resolved(fileName, content), false);
		} catch (ConfigException e) {
			throw new PluginConfigException(List.of(mayHoldSecrets ? withoutValues(e, content) : e.getMessage()));
		}
	}

	/**
	 * Parses and resolves a config's content as {@link #read} would - what {@code set-config} validates.
	 *
	 * @throws PluginConfigException when it does not parse or a required substitution is unset
	 */
	static Config parse(String fileName, String content) throws PluginConfigException {
		try {
			return resolved(fileName, content);
		} catch (ConfigException e) {
			List<String> reasons = new ArrayList<>();
			reasons.add(e.getMessage());
			throw new PluginConfigException(reasons);
		}
	}

	private static Config resolved(String fileName, String content) {
		return ConfigFactory.parseString(content, ConfigParseOptions.defaults()
						.setSyntax(ConfigSyntax.CONF)
						.setOriginDescription("conf/" + fileName)
						.setAllowMissing(false))
				.resolve(ConfigResolveOptions.defaults());
	}

	/** A word of a parser's message, as long as a credential's piece may be told from punctuation. */
	private static final Pattern WORD = Pattern.compile("[^\\s'\"(){}\\[\\],]{4,}");

	/**
	 * The parser's message without what it quotes of the file: every word of it that is on the line it is about. The
	 * name of an unset {@code ${VARIABLE}} stays - it is what the operator has to set, and no value.
	 */
	static String withoutValues(ConfigException e, String content) {
		String message = String.valueOf(e.getMessage());
		if (e instanceof ConfigException.UnresolvedSubstitution)
			return message;
		String[] lines = content.split("\n", -1);
		int line = (null == e.origin()) ? -1 : e.origin().lineNumber();
		String about = (0 < line && line <= lines.length) ? lines[line - 1] : content;
		return WORD.matcher(message).replaceAll(word -> Matcher.quoteReplacement(
				about.contains(word.group()) ? ConfigRedaction.MARKER : word.group()));
	}

	private static String fromFCConfig(String fileName) {
		// FCConfig.getConfigInputStream signals "nowhere on disk or classpath" by throwing, not by returning null
		InputStream is;
		try {
			is = FCConfig.getConfigInputStream(fileName);
		} catch (RuntimeException e) {
			return null;
		}
		if (null == is)
			return null;
		try (InputStream in = is) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		} catch (java.io.IOException e) {
			throw new IllegalStateException(e.getMessage(), e);
		}
	}
}
