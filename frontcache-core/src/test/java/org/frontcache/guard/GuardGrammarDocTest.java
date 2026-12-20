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
package org.frontcache.guard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.frontcache.FCConfig;
import org.frontcache.bots.BotRuleParser;
import org.frontcache.bots.VisitorTypes;
import org.frontcache.core.EdgeToken;
import org.frontcache.core.EvidenceCookies;
import org.frontcache.core.TlsFingerprint;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * docs/guard-grammar.md - the one-page grammar reference an operator, and an agent, reads whole - held to the node's own
 * parsers, in both directions:
 *
 * <ul>
 * <li>every example parses in each file its row names, and is refused in a file its row does not name; every line of
 *     the "refuses" table is refused;</li>
 * <li>every condition form the parser has (the labels of {@link GuardPredicateFactory}'s two switches, read from its
 *     source because a switch cannot be enumerated, and {@code edge-token}, parsed before them), every
 *     {@link GuardAction.Type}, every flag and every {@code rate:} / {@code pace:} attribute has a row - and no row names
 *     one the parser lacks;</li>
 * <li>every "since" names a release with a note;</li>
 * <li>docs/guard-getting-started.md's condition table lists the same {@code guard-rules.conf} forms, so the beginner's
 *     table and the reference cannot drift apart.</li>
 * </ul>
 *
 * A form added to the parser fails this test until the page has its row. The private portal's RuleGrammarTest reads the
 * same page for the releases it pins.
 */
public class GuardGrammarDocTest {

	private static final File PAGE = new File("../docs/guard-grammar.md");
	private static final File GUIDE = new File("../docs/guard-getting-started.md");
	private static final File NOTES = new File("../docs/release-notes");
	private static final File SHIPPED_BOTS = new File("../frontcache-server/FRONTCACHE_HOME/conf/bots.conf");
	private static final File FACTORY = new File("src/main/java/org/frontcache/guard/GuardPredicateFactory.java");
	private static final File RATE_SPEC = new File("src/main/java/org/frontcache/guard/ratelimit/RateLimitSpec.java");
	private static final File RULE_PARSER = new File("src/main/java/org/frontcache/guard/GuardRuleParser.java");

	private static final String GUARD = "guard-rules.conf";
	private static final String BOTS = "bots.conf";
	private static final String BOTH = "both";

	/** the redirect host the examples send to, as a node serving it would allow */
	private static final Set<String> SERVED_HOSTS = Set.of("www.example.com");

	/** the vocabulary the examples name - the page's own @type example */
	private static final VisitorTypes TYPES = VisitorTypes.of("@type customer like guest no-store");

	/** fed above every example, so a score read or a cost=score: has a rule adding to it */
	private static final String SCORE_FEEDER = "feed | uri~^/ | score suspicion";

	private static final Pattern CODE = Pattern.compile("`([^`]*)`");

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private String previousHome;
	private final Map<String, String> previousProperties = new LinkedHashMap<String, String>();

	@Before
	public void setUp() throws Exception {
		// FCConfig reads frontcache.properties from the home once, in its static initializer - before the home moves
		FCConfig.getProperty(EdgeToken.EDGE_TOKEN_PROPERTY, "");

		File conf = new File(folder.newFolder("home"), "conf");
		new File(conf, "lists").mkdirs();
		new File(conf, "pages").mkdirs();
		write(conf, "frontcache.properties", "front-cache.cache-processor.impl=org.frontcache.cache.impl.NoopCacheProcessor\n");
		write(conf, "office.txt", "192.0.2.0/24\n");
		write(conf, "googlebot.txt", "66.249.64.0/19\n");
		write(conf, "ja4-tools.txt", "t12*\n");
		write(conf, "lists/banned.txt", "203.0.113.7\n");
		write(conf, "lists/slow.txt", "203.0.113.0/24\n");
		write(conf, "pages/blocked.html", "<p>blocked ${request-id}</p>\n");

		previousHome = System.getProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY);
		System.setProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY, conf.getParentFile().getAbsolutePath());

		// what the examples need of a node: a cookie secret (cookie-hmac:), an edge token (edge-token), the header the
		// TLS fingerprint is read from (ja4, and the refused header: on it)
		set(EvidenceCookies.SECRET_PROPERTY, "grammar-doc-test-secret-of-32-characters-or-more");
		set(EdgeToken.EDGE_TOKEN_PROPERTY, "grammar-doc-test-edge-token");
		set(TlsFingerprint.HEADER_PROPERTY, "X-JA4");
		TlsFingerprint.reload(); // the header is read once, not per call
	}

	@After
	public void tearDown() {
		for (Map.Entry<String, String> previous : previousProperties.entrySet())
			FCConfig.setProperty(previous.getKey(), previous.getValue());
		TlsFingerprint.install(null); // the next reader reads the restored setting
		if (null == previousHome)
			System.clearProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY);
		else
			System.setProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY, previousHome);
	}

	// ---- the examples parse where the page says -------------------------------------------------------------

	@Test
	public void everyConditionParsesInTheFilesItsRowNamesAndOnlyThere() throws Exception {
		List<Map<String, String>> rows = table(section(read(PAGE), "## 2. "), "example condition");
		assertTrue("the conditions table is there", 20 < rows.size());
		for (Map<String, String> row : rows) {
			String condition = code(row.get("example condition"));
			String files = row.get("files").trim();
			assertParses(GUARD, "t | " + condition + " | reject:403", !BOTS.equals(files));
			assertParses(BOTS, "t | " + condition + " | bot", !GUARD.equals(files));
		}
	}

	@Test
	public void everyActionFlagAndAttributeExampleParses() throws Exception {
		String page = read(PAGE);
		for (String heading : List.of("## 3. ", "## 4. ", "## 5. "))
			for (Map<String, String> row : table(section(page, heading), "example rule"))
				assertParses(GUARD, code(row.get("example rule")), true);
	}

	@Test
	public void everyBotsLineParses() throws Exception {
		for (Map<String, String> row : table(section(read(PAGE), "## 7. "), "example line")) {
			String line = code(row.get("example line"));
			if (VisitorTypes.isDeclaration(line))
				VisitorTypes.of(line);
			else
				assertParses(BOTS, line, true);
		}
	}

	@Test
	public void everyRefusedLineIsRefused() throws Exception {
		List<Map<String, String>> rows = table(section(read(PAGE), "## 8. "), "refused line");
		assertTrue(10 < rows.size());
		for (Map<String, String> row : rows)
			assertParses(row.get("file").trim(), code(row.get("refused line")), false);
	}

	// ---- the page is complete, and invents nothing ----------------------------------------------------------

	@Test
	public void everyConditionFormOfTheParserHasARowAndNoRowIsInvented() throws Exception {
		assertEquals("the condition forms of GuardPredicateFactory vs the rows of guard-grammar.md section 2",
				parserConditionForms(), forms(column(section(read(PAGE), "## 2. "), "written", "example condition")));
	}

	@Test
	public void everyActionTypeHasARow() throws Exception {
		Set<GuardAction.Type> types = EnumSet.noneOf(GuardAction.Type.class);
		for (Map<String, String> row : table(section(read(PAGE), "## 3. "), "example rule"))
			types.add(guardParser().parse(code(row.get("example rule"))).getAction().getType());
		assertEquals(EnumSet.allOf(GuardAction.Type.class), types);
	}

	@Test
	public void everyFlagHasARowAndItsExampleCarriesIt() throws Exception {
		Set<String> flags = new TreeSet<String>();
		for (Map<String, String> row : table(section(read(PAGE), "## 4. "), "example rule")) {
			String flag = code(row.get("written"));
			flags.add(flag);
			GuardRule rule = guardParser().parse(code(row.get("example rule")));
			switch (flag) {
			case "dry-run" -> assertTrue(rule.isDryRun());
			case GuardRuleParser.ON_ERROR_ALLOW -> assertTrue(rule.isOnErrorAllow());
			case GuardRuleParser.TRAP -> assertTrue(rule.isTrap());
			default -> fail("a flag the parser does not have: " + flag);
			}
		}
		assertEquals(new TreeSet<String>(List.of("dry-run", GuardRuleParser.ON_ERROR_ALLOW, GuardRuleParser.TRAP)), flags);
	}

	@Test
	public void everyRateAndPaceAttributeHasARow() throws Exception {
		Set<String> rate = new TreeSet<String>();
		Set<String> pace = new TreeSet<String>();
		for (Map<String, String> row : table(section(read(PAGE), "## 5. "), "example rule")) {
			String written = row.get("written");
			String attribute = code(written);
			attribute = attribute.substring(0, attribute.indexOf('='));
			(written.contains("(pace)") ? pace : rate).add(attribute);
		}
		assertEquals("rate: attributes", caseLabels(read(RATE_SPEC), "switch (name)"), rate);
		assertEquals("pace: attributes", caseLabels(read(RULE_PARSER), "switch (attribute)"), pace);
	}

	@Test
	public void everySinceNamesAReleaseWithANote() throws Exception {
		String page = read(PAGE);
		for (String heading : List.of("## 2. ", "## 3. ", "## 4. ", "## 5. ", "## 7. "))
			for (List<String> row : rows(section(page, heading))) {
				String since = row.get(row.size() - 1).trim();
				assertTrue("'" + since + "' (" + row.get(0) + ") has no release note",
						new File(NOTES, since + ".md").isFile() || new File(NOTES, since + "-RC.md").isFile());
			}
	}

	/** The guide's condition table is the beginner's; it may say less, never list a different vocabulary. */
	@Test
	public void theGettingStartedGuideListsTheSameGuardConditions() throws Exception {
		Set<String> reference = new TreeSet<String>();
		for (Map<String, String> row : table(section(read(PAGE), "## 2. "), "example condition"))
			if (!BOTS.equals(row.get("files").trim()))
				reference.addAll(forms(List.of(row.get("written"))));

		String guide = read(GUIDE);
		int from = guide.indexOf("### Conditions you can use");
		assertTrue("the guide has its conditions table", -1 < from);
		String table = guide.substring(from, guide.indexOf("\n### ", from + 1));
		assertEquals(reference, forms(column(table, "Condition", "True when")));
	}

	/**
	 * The bots.conf every install starts with explains its own grammar in its header comment - the help an operator, or
	 * an agent, reads in the file itself. It names every form the page says bots.conf takes, and lists every other as
	 * refused.
	 */
	@Test
	public void theShippedBotsConfNamesEveryFormItTakesAndRefuses() throws Exception {
		String shipped = read(SHIPPED_BOTS);
		int taken = shipped.indexOf("#      predicate  AND-ed");
		int refused = shipped.indexOf("NOT available here", taken);
		int end = shipped.indexOf("#      dry-run", refused);
		assertTrue("the shipped bots.conf explains its predicates", -1 < taken && -1 < refused && -1 < end);

		for (Map<String, String> row : table(section(read(PAGE), "## 2. "), "example condition")) {
			String files = row.get("files").trim();
			for (String form : forms(List.of(row.get("written")))) {
				String block = GUARD.equals(files) ? shipped.substring(refused, end) : shipped.substring(taken, refused);
				assertTrue("the shipped bots.conf's comment does not " + (GUARD.equals(files) ? "list as refused " : "name ")
						+ form, block.contains(form));
			}
		}
	}

	// ---- the parser's vocabulary, from its source ------------------------------------------------------------

	/**
	 * The two switches of {@code parsePositive}: the {@code <type>~<regex>} forms, then the {@code <type>:<value>} forms -
	 * and {@code edge-token}, which is recognised before either.
	 */
	private static Set<String> parserConditionForms() throws Exception {
		String source = read(FACTORY);
		int method = source.indexOf("private static GuardPredicate parsePositive(");
		assertTrue("GuardPredicateFactory.parsePositive moved - read its forms where they are now", -1 < method);

		int first = source.indexOf("switch (type)", method);
		int second = source.indexOf("switch (type)", first + 1);
		assertTrue(-1 < first && -1 < second);

		Set<String> forms = new TreeSet<String>();
		for (String label : labels(source.substring(first, source.indexOf("default:", first))))
			forms.add(label + "~");
		for (String label : labels(source.substring(second, source.indexOf("default:", second))))
			forms.add(label + ":");

		assertTrue(source.contains("EDGE_TOKEN = \"edge-token\""));
		forms.add("edge-token");
		return forms;
	}

	private static Set<String> caseLabels(String source, String switchStatement) {
		int from = source.indexOf(switchStatement);
		assertTrue("no '" + switchStatement + "' in the source - read the attributes where they are now", -1 < from);
		return labels(source.substring(from, source.indexOf("default:", from)));
	}

	private static Set<String> labels(String switchBody) {
		Set<String> labels = new TreeSet<String>();
		Matcher literal = Pattern.compile("case\\s+\"([a-z-]+)\"\\s*:").matcher(switchBody);
		while (literal.find())
			labels.add(literal.group(1));
		if (Pattern.compile("case\\s+JA4\\s*:").matcher(switchBody).find())
			labels.add("ja4");
		return labels;
	}

	/** {@code client-ip:@lists/<file>} -> {@code client-ip:}; {@code !edge-token} -> {@code edge-token} */
	private static Set<String> forms(List<String> cells) {
		Set<String> forms = new TreeSet<String>();
		for (String cell : cells) {
			Matcher code = CODE.matcher(cell);
			while (code.find()) {
				String text = unescape(code.group(1)).trim();
				if (text.startsWith("!"))
					text = text.substring(1);
				int colon = text.indexOf(':');
				int tilde = text.indexOf('~');
				int end = (-1 == colon) ? tilde : (-1 == tilde) ? colon : Math.min(colon, tilde);
				forms.add((-1 == end) ? text : text.substring(0, end + 1));
			}
		}
		return forms;
	}

	// ---- parsing as a node does ------------------------------------------------------------------------------

	private static GuardRuleParser guardParser() {
		GuardRuleParser parser = new GuardRuleParser(SERVED_HOSTS, TYPES);
		parser.parse(SCORE_FEEDER);
		return parser;
	}

	private static void assertParses(String file, String line, boolean accepted) {
		try {
			if (GUARD.equals(file))
				guardParser().parse(line);
			else if (BOTS.equals(file))
				BotRuleParser.parse(line, TYPES);
			else
				fail("a file the page does not name: " + file);
			assertTrue(file + " accepted '" + line + "', which the page says it refuses", accepted);
		} catch (GuardConfigException e) {
			assertFalse(file + " refused '" + line + "', which the page says it takes: " + e.getMessage(), accepted);
		}
	}

	// ---- reading the page ------------------------------------------------------------------------------------

	private static String section(String page, String heading) {
		int from = page.indexOf("\n" + heading);
		assertTrue("the page has a section '" + heading + "'", -1 < from);
		int to = page.indexOf("\n## ", from + 1);
		return page.substring(from, (-1 == to) ? page.length() : to);
	}

	/** the first table of the text whose header has the column, as one map per row */
	private static List<Map<String, String>> table(String text, String column) {
		List<List<String>> lines = tableLines(text, column);
		List<String> header = lines.get(0);
		List<Map<String, String>> rows = new ArrayList<Map<String, String>>();
		for (List<String> line : lines.subList(1, lines.size())) {
			assertEquals("a row with as many cells as the header: " + line, header.size(), line.size());
			Map<String, String> row = new LinkedHashMap<String, String>();
			for (int i = 0; i < header.size(); i++)
				row.put(header.get(i).trim(), line.get(i));
			rows.add(row);
		}
		return rows;
	}

	private static List<String> column(String text, String column, String tableColumn) {
		List<String> cells = new ArrayList<String>();
		for (Map<String, String> row : table(text, tableColumn))
			cells.add(row.get(column));
		return cells;
	}

	/** every row of the first table of the text, without its header */
	private static List<List<String>> rows(String text) {
		List<List<String>> lines = tableLines(text, null);
		return lines.subList(1, lines.size());
	}

	private static List<List<String>> tableLines(String text, String column) {
		List<List<String>> lines = new ArrayList<List<String>>();
		for (String line : text.split("\n")) {
			if (!line.startsWith("|")) {
				if (!lines.isEmpty())
					break;
				continue;
			}
			List<String> cells = cells(line);
			if (lines.isEmpty() && null != column && !cells.stream().anyMatch(c -> c.trim().equals(column)))
				continue;
			if (cells.stream().allMatch(c -> c.trim().matches("-+")))
				continue;
			lines.add(cells);
		}
		assertTrue("a table" + ((null == column) ? "" : " with a column '" + column + "'"), !lines.isEmpty());
		return lines;
	}

	/** the cells of a markdown table row, split on '|' but not on an escaped '\|' */
	private static List<String> cells(String line) {
		List<String> cells = new ArrayList<String>();
		StringBuilder cell = new StringBuilder();
		for (int i = 1; i < line.length(); i++) {
			char c = line.charAt(i);
			if ('\\' == c && i + 1 < line.length() && '|' == line.charAt(i + 1)) {
				cell.append("\\|");
				i++;
			} else if ('|' == c) {
				cells.add(cell.toString());
				cell.setLength(0);
			} else {
				cell.append(c);
			}
		}
		return cells;
	}

	/** the cell's one code span, as a node reads it */
	private static String code(String cell) {
		Matcher code = CODE.matcher(cell);
		assertTrue("a code span in '" + cell + "'", code.find());
		return unescape(code.group(1));
	}

	private static String unescape(String text) {
		return text.replace("\\|", "|");
	}

	private static String read(File file) throws Exception {
		assertTrue(file + " is missing", file.isFile());
		return Files.readString(file.toPath(), StandardCharsets.UTF_8);
	}

	private void set(String key, String value) {
		previousProperties.put(key, FCConfig.getProperty(key, ""));
		FCConfig.setProperty(key, value);
	}

	private static void write(File conf, String name, String content) throws Exception {
		Files.writeString(new File(conf, name).toPath(), content, StandardCharsets.UTF_8);
	}
}
