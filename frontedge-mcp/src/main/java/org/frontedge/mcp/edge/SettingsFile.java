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
package org.frontedge.mcp.edge;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.frontcache.client.FrontCacheClient;
import org.frontedge.mcp.catalog.ToolCatalog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigException;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigList;
import com.typesafe.config.ConfigObject;
import com.typesafe.config.ConfigResolveOptions;
import com.typesafe.config.ConfigValue;
import com.typesafe.config.ConfigValueType;

/**
 * {@code frontedge-mcp.conf}: edges with a label and a key each. Read whole or refused whole, as {@link EdgeList}; a
 * refusal names the line and never quotes a value - one of them is a key.
 *
 * <pre>
 * edges = [
 *   { label = "us-1", url = "http://10.0.1.5:9080", apiKey = ${?FC_MCP_KEY_US1} }
 *   { label = "us-2", url = "http://10.0.2.5:9080" }          # the key below
 * ]
 * apiKey           = ${?FRONTCACHE_API_KEY}
 * allow            = [ ]                                          # invalidate, config, cache, plugins, content
 * require-read-key = false
 * </pre>
 */
public final class SettingsFile {

	private static final Logger logger = LoggerFactory.getLogger(SettingsFile.class);

	private static final Set<String> KEYS = Set.of("edges", "apiKey", "allow", "require-read-key");
	private static final Set<String> EDGE_KEYS = Set.of("label", "url", "apiKey");

	/** A label is an argument and is written into results and logs. */
	private static final Pattern LABEL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}");

	private static final Pattern VARIABLE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

	private final String name;

	private SettingsFile(Path file) {
		name = file.getFileName().toString();
	}

	/**
	 * @param environment what a {@code ${NAME}} the file does not define itself is read from
	 * @param asked       the switches of the command line. They count only when the file does not set {@code allow}; when
	 *                    it does, the start is refused - a launch line must not widen what the file decided, nor believe
	 *                    it did
	 * @throws IllegalArgumentException when the file cannot be used, saying where and why
	 */
	public static Settings read(Path file, Map<String, String> environment, Set<String> asked) {
		if (!Files.isRegularFile(file))
			throw new IllegalArgumentException(file + " is not a file");
		SettingsFile reader = new SettingsFile(file);
		reader.refuseWhenOthersCanRead(file);
		return reader.settings(reader.parse(file, environment), asked);
	}

	private void refuseWhenOthersCanRead(Path file) {
		try {
			if (Files.getPosixFilePermissions(file).contains(PosixFilePermission.OTHERS_READ))
				throw new IllegalArgumentException(name + " is readable by every user of this machine, and it is where"
						+ " management keys go - chmod 600 it");
		} catch (UnsupportedOperationException e) {
			logger.warn("{}: this file system cannot say who may read the file, and it is where management keys go", name);
		} catch (IOException e) {
			throw new IllegalArgumentException(name + " cannot be read: " + e.getClass().getSimpleName());
		}
	}

	private Config parse(Path file, Map<String, String> environment) {
		Map<String, String> variables = new HashMap<>();
		environment.forEach((variable, value) -> {
			if (VARIABLE.matcher(variable).matches())
				variables.put(variable, value);
		});
		try {
			Config config = ConfigFactory.parseString(Files.readString(file, StandardCharsets.UTF_8));
			return config.resolveWith(config.withFallback(ConfigFactory.parseMap(variables)),
					ConfigResolveOptions.noSystem());
		} catch (ConfigException.UnresolvedSubstitution e) {
			throw refused(e, "names an environment variable that is not set");
		} catch (ConfigException e) {
			throw refused(e, "is not HOCON");   // its own message quotes what it could not read
		} catch (IOException e) {
			throw new IllegalArgumentException(name + " cannot be read: " + e.getClass().getSimpleName());
		}
	}

	private Settings settings(Config config, Set<String> asked) {
		ConfigObject root = config.root();
		knownKeysOnly(root, KEYS);
		Set<String> allow = allow(root.get("allow"), asked);
		String sharedKey = text(root, "apiKey");

		ConfigValue edges = root.get("edges");
		if (null == edges)
			throw new IllegalArgumentException(name + " has no edges");
		if (ConfigValueType.LIST != edges.valueType() || ((ConfigList) edges).isEmpty())
			throw refused(edges, "edges must be a list with at least one { label, url, apiKey }");

		List<Edge> list = new ArrayList<>();
		Set<String> labels = new HashSet<>();
		Set<String> identities = new HashSet<>();
		for (ConfigValue value : (ConfigList) edges) {
			if (ConfigValueType.OBJECT != value.valueType())
				throw refused(value, "an edge is written { label = ..., url = ..., apiKey = ... }");
			ConfigObject entry = (ConfigObject) value;
			knownKeysOnly(entry, EDGE_KEYS);

			String url = text(entry, "url");
			if (null == url)
				throw refused(entry, "the edge has no url");
			EdgeUrl checked = EdgeUrl.of(url, at(entry.get("url")) + "url");
			if (!identities.add(checked.identity()))
				throw refused(entry.get("url"), "the edge is listed a second time");

			String label = text(entry, "label");
			if (null == label)
				label = checked.hostAndPort();
			else if (!LABEL.matcher(label).matches())
				throw refused(entry.get("label"), "a label is up to 64 letters, digits, '.', '_', ':' and '-'");
			if (ToolCatalog.ALL_EDGES.equalsIgnoreCase(label))
				throw refused(entry.get("label"), "no edge may be labelled '" + ToolCatalog.ALL_EDGES + "': it names every edge");
			if (!labels.add(label))
				throw refused(entry, "the label " + label + " is used a second time");

			String key = text(entry, "apiKey");
			list.add(new Edge(label, new FrontCacheClient(url, null != key ? key : sharedKey)));
		}
		boolean requireReadKey = flag(root, "require-read-key");
		try {
			return new Settings(list, allow, requireReadKey);
		} catch (IllegalArgumentException e) {
			throw refused(root.get("require-read-key"), e.getMessage());
		}
	}

	private Set<String> allow(ConfigValue allow, Set<String> asked) {
		if (null == allow)
			return asked;
		if (ConfigValueType.LIST != allow.valueType())
			throw refused(allow, "allow must be a list");
		if (!asked.isEmpty())
			throw refused(allow, "the file sets allow, so the command line cannot allow " + String.join(", ", asked)
					+ " - allow it here, or not at all");
		try {
			return Switches.of(((ConfigList) allow).stream().map(value -> String.valueOf(value.unwrapped())).toList());
		} catch (IllegalArgumentException e) {
			throw refused(allow, e.getMessage());
		}
	}

	private void knownKeysOnly(ConfigObject object, Set<String> known) {
		for (Map.Entry<String, ConfigValue> entry : object.entrySet())
			if (!known.contains(entry.getKey()))
				throw refused(entry.getValue(), "unknown key '" + entry.getKey() + "'");
	}

	/** The value, or null when the key is absent - an optional variable that is not set included. */
	private String text(ConfigObject object, String key) {
		ConfigValue value = object.get(key);
		if (null == value)
			return null;
		if (ConfigValueType.STRING != value.valueType() || ((String) value.unwrapped()).isBlank())
			throw refused(value, key + " must be a non-empty string");
		return ((String) value.unwrapped()).trim();
	}

	private boolean flag(ConfigObject object, String key) {
		ConfigValue value = object.get(key);
		if (null == value)
			return false;
		if (ConfigValueType.BOOLEAN != value.valueType())
			throw refused(value, key + " must be true or false");
		return (Boolean) value.unwrapped();
	}

	private IllegalArgumentException refused(ConfigValue value, String reason) {
		return new IllegalArgumentException(at(value) + reason);
	}

	private IllegalArgumentException refused(ConfigException e, String reason) {
		int line = null == e.origin() ? -1 : e.origin().lineNumber();
		return new IllegalArgumentException(name + (0 < line ? " line " + line : "") + " " + reason);
	}

	private String at(ConfigValue value) {
		int line = value.origin().lineNumber();
		return name + (0 < line ? " line " + line : "") + ": ";
	}
}
