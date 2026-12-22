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
package org.frontedge.mcp.config;

import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.frontcache.FCConfig;
import org.frontcache.bots.VisitorTypes;
import org.frontcache.core.EdgeToken;
import org.frontcache.core.EvidenceCookies;
import org.frontcache.core.TlsFingerprint;
import org.frontcache.guard.GuardAction;
import org.frontcache.guard.GuardConfigException;
import org.frontcache.guard.GuardPage;
import org.frontcache.guard.GuardPredicate;
import org.frontcache.guard.GuardRule;
import org.frontcache.guard.GuardRuleEngine;
import org.frontcache.guard.GuardRuleParser;
import org.frontcache.io.ConfigFile;
import org.frontcache.io.ConfigFileStore;
import org.frontcache.io.ConfigFileValidator;

/**
 * A candidate config file read by the core's own parsers, in a JVM that runs no node. What a node would refuse for the
 * line itself is an error; what depends on the node - its secrets, its files, its plugins - cannot be known here, and is
 * said in {@link #notChecked}: a check that stays silent about it reads as "valid".
 *
 * @param errors     one message per line the parser refuses, {@code line N: ...}
 * @param notChecked what only a node can tell
 * @param rules      the rules that parsed, in file order - for {@code guard-rules} and {@code bots}
 */
public record ConfigCheck(List<String> errors, List<String> notChecked, List<Rule> rules) {

	/**
	 * One rule.
	 *
	 * @param line    as written
	 * @param meaning what it does, however it is spaced
	 * @param guard   the parsed rule; null for one of {@code bots.conf}
	 */
	record Rule(String name, String line, String meaning, GuardRule guard) {
	}

	static {
		// without them the parser refuses cookie-hmac: and edge-token rules, whatever the node has. Never sent anywhere.
		FCConfig.setProperty(EvidenceCookies.SECRET_PROPERTY, "a-placeholder-of-the-rule-check-sent-nowhere");
		FCConfig.setProperty(EdgeToken.EDGE_TOKEN_PROPERTY, "a-placeholder-of-the-rule-check-sent-nowhere");
		// a FRONTCACHE_HOME in the environment is another node's: its header must not decide this file
		FCConfig.setProperty(TlsFingerprint.HEADER_PROPERTY, "");
	}

	private static final Pattern CLIENT_TYPE = Pattern.compile("client-type\\s*:\\s*([^;|\\s]+)");

	/**
	 * @param types the visitor types the edge's {@code bots.conf} declares; null when no edge was asked, and a type a
	 *              guard rule names is then taken as declared, and said to be
	 */
	public static ConfigCheck of(ConfigFile file, String content, VisitorTypes types) {
		String text = ConfigFileStore.normalize(content);
		return switch (file) {
		case GUARD_RULES -> guardRules(text, types);
		case BOTS -> bots(text);
		default -> new ConfigCheck(ConfigFileValidator.validate(file, text), List.of(), List.of());
		};
	}

	/** The types a {@code bots.conf} declares; a line the node would skip is skipped. */
	public static VisitorTypes typesOf(String bots) {
		VisitorTypes.Builder types = VisitorTypes.builder();
		ConfigFileStore.normalize(bots).lines().map(String::trim).filter(VisitorTypes::isDeclaration)
				.forEach(line -> declare(types, line));
		return types.build();
	}

	private static boolean declare(VisitorTypes.Builder types, String line) {
		try {
			types.add(line);
			return true;
		} catch (GuardConfigException e) {
			return false;
		}
	}

	private static ConfigCheck guardRules(String text, VisitorTypes known) {
		List<String> errors = new ArrayList<>();
		List<Rule> rules = new ArrayList<>();
		Set<String> notChecked = new LinkedHashSet<>();
		AnyHost hosts = new AnyHost();
		NodeFiles files = new NodeFiles();
		GuardRuleParser parser = new GuardRuleParser(hosts, null != known ? known : assumed(text, notChecked));

		String[] lines = text.split("\n", -1);
		for (int i = 0; i < lines.length; i++) {
			String line = lines[i].trim();
			if (line.isEmpty() || line.startsWith("#"))
				continue;
			String where = "line " + (i + 1) + ": ";
			try {
				GuardRule rule = parser.parse(files.replaced(line));
				GuardRuleEngine.checkNoSelfRedirect(rule);
				rules.add(new Rule(rule.getName(), line, files.restored(rule.toString()), rule));
				dependsOnTheNode(rule, where, notChecked);
			} catch (GuardConfigException e) {
				errors.add(where + files.restored(e.getMessage()));
			}
		}
		for (String file : files.named())
			notChecked.add("conf/" + file + ": whether the node has it, and what it holds");
		for (String host : hosts.asked)
			notChecked.add("redirects to " + host + ": the node refuses a host that is neither its own nor in"
					+ " front-cache.guard-rules.allowed-redirect-hosts");
		return new ConfigCheck(errors, List.copyOf(notChecked), rules);
	}

	private static ConfigCheck bots(String text) {
		NodeFiles files = new NodeFiles();
		String[] lines = text.split("\n", -1);
		String[] replaced = lines.clone();
		List<Rule> rules = new ArrayList<>();
		Set<String> notChecked = new LinkedHashSet<>();
		for (int i = 0; i < lines.length; i++) {
			String line = lines[i].trim();
			if (line.isEmpty() || line.startsWith("#"))
				continue;
			replaced[i] = files.replaced(line);
			rules.add(new Rule(GuardRuleParser.splitFields(line).get(0).trim(), line, line.replaceAll("\\s+", " "), null));
			if (line.contains("ext:"))
				notChecked.add("line " + (i + 1) + ": whether a plugin on the node answers its ext: predicate");
		}
		List<String> errors = ConfigFileValidator.validate(ConfigFile.BOTS, String.join("\n", replaced)).stream()
				.map(files::restored).toList();
		for (String file : files.named())
			notChecked.add("conf/" + file + ": whether the node has it, and what it holds");
		return new ConfigCheck(errors, List.copyOf(notChecked), rules);
	}

	/** With no edge asked, every type a rule names is taken as declared: refusing it would be a guess. */
	private static VisitorTypes assumed(String text, Set<String> notChecked) {
		VisitorTypes.Builder types = VisitorTypes.builder();
		Set<String> seen = new LinkedHashSet<>();
		for (String line : text.split("\n")) {
			Matcher named = CLIENT_TYPE.matcher(line);
			while (!line.trim().startsWith("#") && named.find()) {
				String name = named.group(1).toLowerCase(Locale.ROOT);
				if (!VisitorTypes.isRoot(name) && seen.add(name) && declare(types, VisitorTypes.DIRECTIVE + " " + name + " like guest"))
					notChecked.add("client-type:" + name + ": the edge's bots.conf must declare it");
			}
		}
		return types.build();
	}

	private static void dependsOnTheNode(GuardRule rule, String where, Set<String> notChecked) {
		for (GuardPredicate predicate : rule.getPredicates()) {
			String written = predicate.describe().replaceFirst("^!\\s*", "");
			if (null != predicate.pluginPredicate())
				notChecked.add(where + "whether a plugin on the node answers " + written);
			else if (written.startsWith("cookie-hmac:"))
				notChecked.add(where + "the node refuses it without " + EvidenceCookies.SECRET_PROPERTY);
			else if (written.startsWith("edge-token"))
				notChecked.add(where + "the node refuses it without " + EdgeToken.EDGE_TOKEN_PROPERTY);
			else if (written.startsWith("header:"))
				notChecked.add(where + "the node refuses it if it is the header of " + TlsFingerprint.HEADER_PROPERTY);
		}
		if (GuardAction.Type.CHALLENGE == rule.getAction().getType())
			notChecked.add(where + "whether a plugin on the node runs the challenge " + rule.getAction().getProvider());
		for (GuardPage page : rule.getPages())
			notChecked.add("conf/" + page.getName() + ": whether the node has it");
	}

	/** Every host is one the node may redirect to, as far as is known here; the ones asked about are reported. */
	private static final class AnyHost extends AbstractSet<String> {

		private final Set<String> asked = new LinkedHashSet<>();

		@Override
		public boolean contains(Object host) {
			asked.add((String) host);
			return true;
		}

		@Override
		public Iterator<String> iterator() {
			return Collections.emptyIterator();
		}

		@Override
		public int size() {
			return 0;
		}
	}
}
