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
package org.frontcache;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.frontcache.bots.BotRuleParser;
import org.frontcache.bots.VisitorTypes;
import org.frontcache.core.EdgeToken;
import org.frontcache.core.EvidenceCookies;
import org.frontcache.guard.GuardAction;
import org.frontcache.guard.GuardConfigException;
import org.frontcache.guard.GuardRule;
import org.frontcache.guard.GuardRuleParser;
import org.frontcache.io.FrontcacheAction;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The repository's {@code llms.txt} - the index an AI agent reads first - held to the checkout: a dead link reads to an
 * agent as "this topic has no doc", and a new doc nobody listed is invisible to it.
 *
 * <ul>
 * <li>the llmstxt.org shape: a title, a one-paragraph summary, then sections of {@code - [title](url): description};</li>
 * <li>every link into this repository is an absolute raw {@code main} URL naming a file of the checkout;</li>
 * <li>every {@code docs/*.md}, every file of the operator skill and every file of CLAUDE.md's doc map is listed (a
 *     directory there by its README).</li>
 * </ul>
 *
 * And the operator skill ({@code skills/frontcache-operator/}), the instructions an agent follows against a live node -
 * where a wrong action name answers a ping that reads as success, and a rule that does not parse is skipped at load:
 *
 * <ul>
 * <li>its {@code actions.md} documents exactly the actions a node answers - every public constant of
 *     {@link FrontcacheAction} and every name the management servlet's switch spells as a literal;</li>
 * <li>every action the skill or a doc calls ({@code action=<name>}, {@code fc <edge> <name>}) is documented there;</li>
 * <li>every link of the skill resolves: a raw {@code main} URL to a file of the checkout, a relative one to a file
 *     beside it;</li>
 * <li>every line of a {@code guard-rules.conf} or {@code bots.conf} fenced block parses with the node's own parser, and
 *     every guard rule that refuses or holds a request carries {@code | dry-run}; no such rule hides in another block.</li>
 * </ul>
 *
 * Links into the other public repositories are not checked here - this build has no checkout of them.
 */
public class DocsForAgentsTest {

	private static final File ROOT = new File("..");
	private static final File LLMS_TXT = new File(ROOT, "llms.txt");

	private static final String RAW_MAIN = "https://raw.githubusercontent.com/eternita/frontcache/main/";

	private static final File SKILL = new File(ROOT, "skills/frontcache-operator");
	private static final File ACTIONS_MD = new File(SKILL, "actions.md");
	private static final File SERVLET = new File("src/main/java/org/frontcache/io/FrontCacheIOServlet.java");

	private static final Pattern ENTRY = Pattern.compile("^- \\[([^\\]]+)\\]\\((\\S+)\\): \\S.*$");
	private static final Pattern DOC_MAP_ROW = Pattern.compile("^\\| \\[([^\\]]+)\\]\\(([^)]+)\\)");

	@Test
	public void itHasTheShapeAnAgentExpects() throws Exception {
		List<String> lines = Files.readAllLines(LLMS_TXT.toPath(), StandardCharsets.UTF_8);
		assertTrue("an H1 title first", lines.get(0).startsWith("# "));
		assertTrue("a one-paragraph summary as a blockquote", lines.stream().anyMatch(l -> l.startsWith("> ")));
		assertTrue("sections", lines.stream().anyMatch(l -> l.startsWith("## ")));

		boolean inSection = false;
		for (String line : lines) {
			if (line.startsWith("## "))
				inSection = true;
			else if (inSection && line.startsWith("-"))
				assertTrue("an entry is '- [title](url): description', not '" + line + "'", ENTRY.matcher(line).matches());
		}
	}

	@Test
	public void everyLinkIntoThisRepositoryNamesAFileOfTheCheckout() throws Exception {
		List<String> paths = linkedPaths();
		assertTrue(10 < paths.size());
		for (String path : paths)
			assertTrue("llms.txt links " + RAW_MAIN + path + ", which is not a file of the checkout",
					new File(ROOT, path).isFile());
	}

	@Test
	public void everyDocIsListed() throws Exception {
		Set<String> listed = new TreeSet<String>(linkedPaths());

		Set<String> expected = new TreeSet<String>();
		for (File doc : new File(ROOT, "docs").listFiles((dir, name) -> name.endsWith(".md")))
			expected.add("docs/" + doc.getName());
		for (String path : docMap())
			expected.add(path.endsWith("/") ? path + "README.md" : path);
		for (File file : skillFiles())
			expected.add(ROOT.toPath().relativize(file.toPath()).toString().replace(File.separatorChar, '/'));
		expected.remove("llms.txt"); // the doc map's row for the index itself

		Set<String> missing = new TreeSet<String>(expected);
		missing.removeAll(listed);
		assertEquals("docs llms.txt does not list - add a line, in the section it belongs to", Set.of(), missing);
	}

	// ---- the operator skill -----------------------------------------------------------------------------------

	/** the guard actions that refuse or hold a request - each one in the skill starts as a dry run */
	private static final Set<GuardAction.Type> REFUSING = EnumSet.of(GuardAction.Type.REJECT, GuardAction.Type.REDIRECT,
			GuardAction.Type.CHALLENGE, GuardAction.Type.DELAY, GuardAction.Type.PACE);

	private static final Pattern ACTION_HEADING = Pattern.compile("^### `([a-z][a-z0-9-]*)`$");
	private static final Pattern ACTION_CALL = Pattern.compile("action=([a-z][a-z0-9-]*)|\\bfc +(?:\"[^\"]*\"|\\S+) +([a-z][a-z0-9-]*)");
	private static final Pattern LINK = Pattern.compile("\\]\\(([^)\\s]+)\\)");
	private static final Pattern FENCE = Pattern.compile("^( *)```(\\S*)\\s*$");
	/** a guard rule's refusing or holding action, as a line of another kind of block would carry one */
	private static final Pattern RULE_LIKE = Pattern.compile("^[A-Za-z0-9][\\w.-]*\\s*\\|.*\\|\\s*(reject:|redirect:|challenge |delay:|pace:)");
	private static final Pattern LIST_FILE = Pattern.compile("(?:client-ip|ja4):@([\\w./-]+)|@(pages/[\\w./-]+)");

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private File conf;
	private String previousHome;
	private final Map<String, String> previousProperties = new LinkedHashMap<String, String>();

	@Before
	public void setUp() throws Exception {
		// FCConfig reads frontcache.properties from the home once, in its static initializer - before the home moves
		FCConfig.getProperty(EdgeToken.EDGE_TOKEN_PROPERTY, "");
		conf = new File(folder.newFolder("home"), "conf");
		new File(conf, "lists").mkdirs();
		new File(conf, "pages").mkdirs();
		Files.writeString(new File(conf, "frontcache.properties").toPath(),
				"front-cache.cache-processor.impl=org.frontcache.cache.impl.NoopCacheProcessor\n");
		previousHome = System.getProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY);
		System.setProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY, conf.getParentFile().getAbsolutePath());
		// what a rule of the skill may need of a node: a cookie secret (cookie-hmac:) and an edge token (edge-token)
		set(EvidenceCookies.SECRET_PROPERTY, "docs-for-agents-test-secret-of-32-characters-or-more");
		set(EdgeToken.EDGE_TOKEN_PROPERTY, "docs-for-agents-test-edge-token");
	}

	@After
	public void tearDown() {
		for (Map.Entry<String, String> previous : previousProperties.entrySet())
			FCConfig.setProperty(previous.getKey(), previous.getValue());
		if (null == previousHome)
			System.clearProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY);
		else
			System.setProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY, previousHome);
	}

	@Test
	public void theSkillsActionsMdDocumentsExactlyTheActionsANodeAnswers() throws Exception {
		Set<String> answered = new TreeSet<String>();
		for (Field field : FrontcacheAction.class.getDeclaredFields())
			if (Modifier.isPublic(field.getModifiers()) && Modifier.isStatic(field.getModifiers()) && String.class == field.getType())
				answered.add((String) field.get(null));
		// a name the servlet answers without a constant (reload) - read from its source: a switch cannot be enumerated
		String servlet = Files.readString(SERVLET.toPath(), StandardCharsets.UTF_8);
		Matcher literal = Pattern.compile("case \"([a-z][a-z0-9-]*)\":").matcher(servlet);
		while (literal.find())
			answered.add(literal.group(1));
		assertTrue(answered.contains(FrontcacheAction.GUARD_LOOKUP) && answered.contains("reload"));

		assertEquals("the core actions of skills/frontcache-operator/actions.md vs the actions a node answers", answered,
				documentedActions(true));
	}

	@Test
	public void everyActionTheSkillOrADocCallsIsDocumented() throws Exception {
		Set<String> documented = documentedActions(false);
		List<File> files = new ArrayList<File>(skillFiles());
		for (File doc : new File(ROOT, "docs").listFiles((dir, name) -> name.endsWith(".md")))
			files.add(doc);
		for (File file : files) {
			Matcher call = ACTION_CALL.matcher(read(file));
			while (call.find()) {
				String name = (null != call.group(1)) ? call.group(1) : call.group(2);
				assertTrue(ROOT.toPath().relativize(file.toPath()) + " calls action '" + name
						+ "', which skills/frontcache-operator/actions.md does not document - a node answers an unknown name"
						+ " with a ping", documented.contains(name));
			}
		}
	}

	@Test
	public void everyLinkOfTheSkillResolves() throws Exception {
		for (File file : skillFiles()) {
			Matcher link = LINK.matcher(read(file));
			while (link.find()) {
				String url = link.group(1);
				String where = ROOT.toPath().relativize(file.toPath()) + " links " + url;
				if (url.startsWith(RAW_MAIN)) {
					String path = url.substring(RAW_MAIN.length()).replaceFirst("#.*$", "");
					assertTrue(where + ", which is not a file of the checkout", new File(ROOT, path).isFile());
				} else if (url.startsWith("https://")) {
					assertTrue(where + " - a link to this repository's docs is a raw main URL, so a copied skill keeps it",
							!url.contains("eternita/frontcache/"));
				} else {
					String path = url.replaceFirst("#.*$", "");
					assertTrue(where + ", which does not resolve beside it",
							!path.isEmpty() && new File(file.getParentFile(), path).exists());
				}
			}
		}
	}

	@Test
	public void everyRuleOfTheSkillParsesAndEveryRefusingOneIsADryRun() throws Exception {
		int guardRules = 0;
		int botsLines = 0;
		for (File file : skillFiles()) {
			List<Block> blocks = blocks(file);
			// the types a file's bots.conf blocks declare are the vocabulary of its guard-rules.conf blocks
			List<String> declarations = new ArrayList<String>();
			for (Block block : blocks)
				if ("bots.conf".equals(block.info()))
					for (String line : block.lines())
						if (VisitorTypes.isDeclaration(line.trim()))
							declarations.add(line.trim());
			VisitorTypes types = VisitorTypes.of(declarations.toArray(new String[0]));

			for (Block block : blocks) {
				String where = ROOT.toPath().relativize(file.toPath()) + ":" + block.line() + " (" + block.info() + ")";
				if ("guard-rules.conf".equals(block.info())) {
					GuardRuleParser parser = new GuardRuleParser(Set.of("www.example.com"), types);
					for (String line : rules(block)) {
						GuardRule rule = parse(where, line, () -> parser.parse(line));
						guardRules++;
						if (REFUSING.contains(rule.getAction().getType()))
							assertTrue(where + ": '" + line + "' refuses or holds a request, so the skill writes it with"
									+ " '| dry-run' - enforcing it is the person's second yes", rule.isDryRun());
					}
				} else if ("bots.conf".equals(block.info())) {
					for (String line : rules(block)) {
						if (VisitorTypes.isDeclaration(line))
							continue;
						parse(where, line, () -> BotRuleParser.parse(line, types));
						botsLines++;
					}
				} else {
					for (String line : block.lines())
						assertTrue(where + ": '" + line.trim() + "' reads as a guard rule outside a guard-rules.conf block,"
								+ " where nothing checks it", !RULE_LIKE.matcher(line.trim()).find());
				}
			}
		}
		assertTrue("the skill's rules were found", 3 < guardRules && 1 < botsLines);
	}

	/**
	 * An invalidation filter is text - a path matched exactly on disk, a tag, or {@code *} - never a pattern: the
	 * {@code /store/product/42.*} the docs showed for years removed nothing. A doc or the skill showing one teaches it.
	 */
	@Test
	public void noInvalidationFilterIsWrittenAsAPattern() throws Exception {
		Pattern filter = Pattern.compile("(?:removeFromCache\\(\\s*\"|[?&]filter=)([^\"\\s&)]*)");
		List<File> files = new ArrayList<File>(skillFiles());
		for (File doc : new File(ROOT, "docs").listFiles((dir, name) -> name.endsWith(".md")))
			files.add(doc);
		int seen = 0;
		for (File file : files) {
			Matcher m = filter.matcher(read(file));
			while (m.find()) {
				String value = m.group(1);
				seen++;
				assertTrue(ROOT.toPath().relativize(file.toPath()) + " invalidates with '" + value
						+ "', a pattern - the filter is a path, a tag or *, matched as text",
						"*".equals(value) || !value.matches(".*(\\.\\*|\\.\\+|[\\[\\]^$\\\\|]).*"));
			}
		}
		assertTrue("the docs' invalidation examples were found", 3 < seen);
	}

	/** an action heading of actions.md - core ones only (above "## Plugin actions"), or every one */
	private static Set<String> documentedActions(boolean coreOnly) throws Exception {
		Set<String> documented = new TreeSet<String>();
		for (String line : Files.readAllLines(ACTIONS_MD.toPath(), StandardCharsets.UTF_8)) {
			if (coreOnly && line.startsWith("## Plugin actions"))
				break;
			Matcher heading = ACTION_HEADING.matcher(line);
			if (heading.matches())
				documented.add(heading.group(1));
		}
		return documented;
	}

	/** every markdown file of the skill */
	private static List<File> skillFiles() throws IOException {
		assertTrue("the operator skill is at " + SKILL, new File(SKILL, "SKILL.md").isFile());
		try (Stream<Path> walk = Files.walk(SKILL.toPath())) {
			return walk.filter(path -> path.toString().endsWith(".md")).sorted().map(Path::toFile).toList();
		}
	}

	private record Block(String info, int line, List<String> lines) {
	}

	/** the fenced blocks of a markdown file, indented ones included, with their info string */
	private static List<Block> blocks(File file) throws IOException {
		List<Block> blocks = new ArrayList<Block>();
		List<String> lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
		for (int i = 0; i < lines.size(); i++) {
			Matcher open = FENCE.matcher(lines.get(i));
			if (!open.matches())
				continue;
			List<String> body = new ArrayList<String>();
			int start = i + 1;
			for (i = start; i < lines.size() && !(open.group(1) + "```").equals(lines.get(i).stripTrailing()); i++)
				body.add(lines.get(i));
			blocks.add(new Block(open.group(2), start, body));
		}
		return blocks;
	}

	/** a block's rule lines - not blank, not a comment - with the list files and pages they name created */
	private List<String> rules(Block block) throws IOException {
		List<String> rules = new ArrayList<String>();
		for (String line : block.lines()) {
			String trimmed = line.trim();
			if (trimmed.isEmpty() || trimmed.startsWith("#"))
				continue;
			Matcher file = LIST_FILE.matcher(trimmed);
			while (file.find()) {
				boolean page = null != file.group(2);
				File target = new File(conf, page ? file.group(2) : file.group(1));
				target.getParentFile().mkdirs();
				if (!target.exists())
					Files.writeString(target.toPath(), page ? "<p>refused ${request-id}</p>\n" : "192.0.2.1\n");
			}
			rules.add(trimmed);
		}
		return rules;
	}

	private interface Parse<T> {
		T run();
	}

	private static <T> T parse(String where, String line, Parse<T> parse) {
		try {
			return parse.run();
		} catch (GuardConfigException e) {
			fail(where + ": the node's parser refuses '" + line + "': " + e.getMessage());
			return null;
		}
	}

	private void set(String key, String value) {
		previousProperties.putIfAbsent(key, FCConfig.getProperty(key, ""));
		FCConfig.setProperty(key, value);
	}

	private static String read(File file) throws IOException {
		return Files.readString(file.toPath(), StandardCharsets.UTF_8);
	}

	/** the repository paths of llms.txt's links into this repository, which must all be raw main URLs */
	private static List<String> linkedPaths() throws Exception {
		List<String> paths = new ArrayList<String>();
		Matcher link = Pattern.compile("\\]\\((\\S+?)\\)").matcher(Files.readString(LLMS_TXT.toPath(), StandardCharsets.UTF_8));
		while (link.find()) {
			String url = link.group(1);
			if (url.startsWith(RAW_MAIN))
				paths.add(url.substring(RAW_MAIN.length()));
			else
				assertTrue("a link into this repository must be " + RAW_MAIN + "<path>, not " + url,
						!url.contains("eternita/frontcache/") && url.startsWith("https://"));
		}
		return paths;
	}

	/** the files of CLAUDE.md's doc map, as repository paths */
	private static List<String> docMap() throws Exception {
		String claude = Files.readString(new File(ROOT, "CLAUDE.md").toPath(), StandardCharsets.UTF_8);
		int from = claude.indexOf("### Doc map");
		assertTrue("CLAUDE.md has its doc map", -1 < from);
		List<String> paths = new ArrayList<String>();
		for (String line : claude.substring(from).split("\n")) {
			Matcher row = DOC_MAP_ROW.matcher(line);
			if (row.find())
				paths.add(row.group(2));
			else if (!paths.isEmpty() && !line.startsWith("|"))
				break;
		}
		assertTrue("the doc map has rows", 5 < paths.size());
		return paths;
	}
}
