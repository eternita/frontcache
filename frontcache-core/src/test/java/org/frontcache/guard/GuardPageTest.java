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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Collections;
import java.util.List;

import jakarta.servlet.http.HttpServletRequest;

import org.frontcache.FCConfig;
import org.frontcache.core.FCHeaders;
import org.frontcache.core.RequestContext;
import org.frontcache.guard.ratelimit.GuardPaceRegistry;
import org.frontcache.guard.ratelimit.GuardRateLimiterRegistry;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * A block page of the operator's own (2.17.0, ideas O9): {@code reject:<status> @pages/<file>}. Each test pins one of the
 * things that is silent when broken - a page that drops its rule, a value written into the page unescaped, a page
 * served to an include or to code, a page read per request.
 */
public class GuardPageTest {

	private static final Instant NOW = Instant.parse("2026-12-18T14:03:07.654Z");
	private static final String UUID = "0e7f1c2a-5b3d-4c1e-9a8f-2d6b7c4e1f00";

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private String previousHome;
	private File conf;

	@Before
	public void setUp() throws IOException {
		FCConfig.getProperty("front-cache.id");
		File home = folder.newFolder("home");
		conf = new File(home, "conf");
		new File(conf, "pages").mkdirs();
		previousHome = System.getProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY);
		System.setProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY, home.getAbsolutePath());
		GuardRateLimiterRegistry.reset();
		GuardPaceRegistry.reset();
	}

	@After
	public void tearDown() {
		if (null == previousHome)
			System.clearProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY);
		else
			System.setProperty(FCConfig.FRONT_CACHE_HOME_SYSTEM_KEY, previousHome);
	}

	private void page(String name, String content) throws IOException {
		Files.writeString(new File(conf, "pages/" + name).toPath(), content, StandardCharsets.UTF_8);
	}

	private void rules(String... lines) throws IOException {
		Files.writeString(new File(conf, "guard-rules.conf").toPath(), String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
	}

	private static RequestContext context(String requestType, String method, String accept) {
		HttpServletRequest request = mock(HttpServletRequest.class);
		when(request.getMethod()).thenReturn(method);
		when(request.getHeader("Accept")).thenReturn(accept);
		RequestContext context = new RequestContext();
		context.setRequest(request);
		context.setRequestType(requestType);
		context.setRequestId(UUID);
		context.setFrontCacheId("fc-1");
		return context;
	}

	private static RequestContext browser() {
		return context(FCHeaders.COMPONENT_TOPLEVEL, "GET", "text/html,application/xhtml+xml,*/*;q=0.8");
	}

	private static GuardPage loaded(String name) {
		return GuardPage.reference("pages/" + name).load();
	}

	// ---- the grammar --------------------------------------------------------------------------------------------

	@Test
	public void aRejectNamingAPageKeepsTheDefaultBodyForEveryoneElse() {
		GuardRule rule = new GuardRuleParser(Collections.<String>emptySet())
				.parse("listed | uri~^/x | reject:403 @pages/blocked.html");

		GuardAction action = rule.getAction();
		assertEquals(403, action.getStatus());
		assertEquals("403 Rejected", action.getBody());
		assertEquals("pages/blocked.html", action.getPage().getName());
		assertEquals("reject:403 @pages/blocked.html", action.toString());
		assertFalse("the parser reads no file - a file parsed to be checked reads what it is asked to", action.getPage().isLoaded());
	}

	@Test
	public void aPageIsReadWhereverARejectIs() {
		GuardRuleParser parser = new GuardRuleParser(Collections.<String>emptySet());

		GuardRule held = parser.parse("held | uri~^/x | delay:2s => reject:403 @pages/blocked.html");
		assertEquals("delay:2s => reject:403 @pages/blocked.html", held.getAction().toString());
		assertEquals(1, held.getPages().size());

		GuardRule challenge = parser.parse("c | uri~^/c | challenge pow else reject:429 @pages/slow.json");
		assertEquals("pages/slow.json", challenge.getAction().getOtherwise().getPage().getName());
		assertEquals(1, challenge.getPages().size());

		GuardRule pace = parser.parse("p | uri~^/p | pace:1/10s max-wait=1s else reject:429 @pages/slow.txt");
		assertEquals("pages/slow.txt", pace.getAction().getPaceElse().getPage().getName());
		assertEquals(1, pace.getPages().size());
	}

	@Test
	public void aBodyStartingWithAtIsAPageOrRefused() {
		GuardRuleParser parser = new GuardRuleParser(Collections.<String>emptySet());
		for (String body : new String[] { "@blocked.html", "@lists/banned.txt", "@pages/", "@pages/../x.html",
				"@pages/x.php", "@pages/a:b.html", "@pages/a\\b.html", "@pages//x.html", "@pages/a b.html" })
		{
			try {
				parser.parse("r | uri~^/x | reject:403 " + body);
				fail("accepted " + body);
			} catch (GuardConfigException expected) {
				assertTrue(expected.getMessage(), -1 < expected.getMessage().indexOf("@"));
			}
		}
		assertEquals("a text body is what it was", "Go away", parser.parse("r | uri~^/x | reject:403 Go away")
				.getAction().getBody());
		assertNull(parser.parse("r | uri~^/x | reject:403 Go away").getAction().getPage());
	}

	@Test
	public void theExtensionDecidesTheType() {
		assertEquals(GuardPage.Kind.HTML, GuardPage.reference("pages/a.HTML").getKind());
		assertEquals(GuardPage.Kind.HTML, GuardPage.reference("pages/a.htm").getKind());
		assertEquals(GuardPage.Kind.TEXT, GuardPage.reference("pages/a.txt").getKind());
		assertEquals(GuardPage.Kind.JSON, GuardPage.reference("pages/sub/a.json").getKind());
		assertEquals("text/html; charset=UTF-8", GuardPage.Kind.HTML.contentType());
	}

	// ---- reading ------------------------------------------------------------------------------------------------

	@Test
	public void aPageIsSplitOnceAndRenderedWithEveryValue() throws IOException {
		page("blocked.html", "<p>${request-id} ${time} ${status} [${retry-after}] ${node}</p>");
		GuardPage page = loaded("blocked.html");

		assertNull(page.getProblem());
		assertTrue(page.getWarnings().isEmpty());
		assertEquals("conf/pages/blocked.html: 63 bytes, placeholders request-id, time, status, retry-after, node",
				page.describeLoaded());

		RequestContext context = browser();
		assertEquals("<p>" + UUID + " 2026-12-18T14:03:07Z 403 [] fc-1</p>", page.renderLoaded(context, 403, NOW));
		context.setGuardRetryAfterSeconds(7);
		assertEquals("<p>" + UUID + " 2026-12-18T14:03:07Z 429 [7] fc-1</p>", page.renderLoaded(context, 429, NOW));
	}

	@Test
	public void theRequestIdIsPrintedOnlyInASafeShape() throws IOException {
		page("blocked.html", "[${request-id}]");
		GuardPage page = loaded("blocked.html");
		RequestContext context = browser();

		for (String forged : new String[] { "<script>alert(1)</script>", "a b", "x\"y", "", new String(new char[65]).replace('\0', 'a') })
		{
			context.setRequestId(forged);
			assertEquals(forged, "[]", page.renderLoaded(context, 403, NOW));
		}
		context.setRequestId("forged-1.a_B");
		assertEquals("[forged-1.a_B]", page.renderLoaded(context, 403, NOW));
	}

	@Test
	public void everyValueIsEscapedForThePagesType() throws IOException {
		page("blocked.html", "${node}");
		page("blocked.json", "{\"node\":\"${node}\"}");
		page("blocked.txt", "${node}");
		RequestContext context = browser();
		context.setFrontCacheId("<b>\"x\"&'y'\\</b>");

		assertEquals("&lt;b&gt;&quot;x&quot;&amp;&#39;y&#39;\\&lt;/b&gt;", loaded("blocked.html").renderLoaded(context, 403, NOW));
		assertEquals("{\"node\":\"\\u003cb>\\\"x\\\"&'y'\\\\\\u003c/b>\"}", loaded("blocked.json").renderLoaded(context, 403, NOW));
		assertEquals("<b>\"x\"&'y'\\</b>", loaded("blocked.txt").renderLoaded(context, 403, NOW));

		context.setFrontCacheId("a\nb\u2028");
		assertEquals("{\"node\":\"a\\u000ab\\u2028\"}", loaded("blocked.json").renderLoaded(context, 403, NOW));
	}

	@Test
	public void anUnknownPlaceholderIsLeftAsWrittenAndNamed() throws IOException {
		page("blocked.html", "<script>var s = `${request_id}`;</script>${request-id}${unknown}");
		GuardPage page = loaded("blocked.html");

		assertEquals("<script>var s = `${request_id}`;</script>" + UUID + "${unknown}", page.renderLoaded(browser(), 403, NOW));
		assertEquals(1, page.getWarnings().size());
		String warning = page.getWarnings().get(0);
		assertTrue(warning, -1 < warning.indexOf("${request_id}, ${unknown}"));
	}

	@Test
	public void anAssetFetchedFromTheSiteIsWarnedAbout() throws IOException {
		page("site.html", "<html><link rel=\"stylesheet\" href=\"/css/site.css\"><a href=\"/\">home</a></html>");
		page("img.html", "<img src='logo.png'>");
		page("css.html", "<style>body{background:url( /bg.png )}</style>");
		page("inline.html", "<style>b{background:url(data:image/png;base64,AA==)}</style><img src=\"data:image/svg+xml,x\">"
				+ "<img src=\"https://cdn.example.com/x.png\"><a href=\"/help\">help</a>");

		assertTrue(loaded("site.html").getWarnings().get(0), -1 < loaded("site.html").getWarnings().get(0).indexOf("'/css/site.css'"));
		assertTrue(-1 < loaded("img.html").getWarnings().get(0).indexOf("'logo.png'"));
		assertTrue(-1 < loaded("css.html").getWarnings().get(0).indexOf("'/bg.png'"));
		assertEquals("inline data, another host and a plain link fetch nothing from the site", Collections.emptyList(),
				loaded("inline.html").getWarnings());
	}

	@Test
	public void aPageThatCannotBeReadRendersNothingAndSaysWhy() throws IOException {
		assertProblem(loaded("missing.html"), "conf/pages/missing.html is missing");

		page("empty.html", " \n ");
		assertProblem(loaded("empty.html"), "is empty");

		page("big.html", new String(new char[GuardPage.MAX_BYTES + 1]).replace('\0', 'x'));
		assertProblem(loaded("big.html"), "is over 32 KiB");

		page("exact.html", new String(new char[GuardPage.MAX_BYTES]).replace('\0', 'x'));
		assertNull("the bound is inclusive", loaded("exact.html").getProblem());

		Files.write(new File(conf, "pages/latin1.html").toPath(), new byte[] { 'c', 'a', 'f', (byte) 0xE9 });
		assertProblem(loaded("latin1.html"), "is not UTF-8");
	}

	private static void assertProblem(GuardPage page, String expected) {
		assertNotNull(page.getProblem());
		assertTrue(page.getProblem(), -1 < page.getProblem().indexOf(expected));
		assertNull(page.render(browser(), 403));
		assertTrue(page.isLoaded());
	}

	/** The portal's form has a page's content and no node: the checks are load's, on the same bytes. */
	@Test
	public void aPageGivenAsItsContentIsCheckedAsTheFileWouldBe() {
		GuardPage page = GuardPage.of("pages/blocked.html", "<p>${request-id}</p><img src=\"/logo.png\">");
		assertNull(page.getProblem());
		assertEquals("<p>" + UUID + "</p><img src=\"/logo.png\">", page.renderLoaded(browser(), 403, NOW));
		assertEquals(1, page.getWarnings().size());

		assertProblem(GuardPage.of("pages/empty.html", "  \n"), "is empty");
		assertProblem(GuardPage.of("pages/none.html", null), "is empty");
		assertProblem(GuardPage.of("pages/big.html", "\u00e9".repeat(GuardPage.MAX_BYTES / 2 + 1)), "is over 32 KiB");
		assertNull("the bound is on the UTF-8 bytes", GuardPage.of("pages/ok.html", "\u00e9".repeat(GuardPage.MAX_BYTES / 2)).getProblem());
		try {
			GuardPage.of("pages/x.php", "x");
			fail("a name reference refuses is refused");
		} catch (GuardConfigException expected) {
		}
	}

	@Test
	public void aByteOrderMarkIsNotServed() throws IOException {
		page("bom.txt", "\uFEFFcode ${request-id}");
		assertEquals("code " + UUID, loaded("bom.txt").renderLoaded(browser(), 403, NOW));
	}

	// ---- who gets it --------------------------------------------------------------------------------------------

	@Test
	public void anHtmlPageIsForABrowsersNavigationOnly() throws IOException {
		page("blocked.html", "<p>${request-id}</p>");
		GuardPage page = loaded("blocked.html");

		assertEquals("<p>" + UUID + "</p>", page.render(browser(), 403));
		assertEquals("<p>" + UUID + "</p>", page.render(context(FCHeaders.COMPONENT_TOPLEVEL, "POST", "TEXT/HTML"), 403));
		assertNull("code reads the status", page.render(context(FCHeaders.COMPONENT_TOPLEVEL, "GET", "*/*"), 403));
		assertNull("curl", page.render(context(FCHeaders.COMPONENT_TOPLEVEL, "GET", null), 403));
		assertNull("a document inside a fragment", page.render(context(FCHeaders.COMPONENT_INCLUDE, "GET", "text/html"), 403));
		assertNull(page.render(context(FCHeaders.COMPONENT_ASYNC_INCLUDE, "GET", "text/html"), 403));
		assertNull("no body is sent anyway", page.render(context(FCHeaders.COMPONENT_TOPLEVEL, "HEAD", "text/html"), 403));
		RequestContext recycled = new RequestContext();
		recycled.setRequestType(FCHeaders.COMPONENT_TOPLEVEL);
		assertNull(page.render(recycled, 403));
	}

	@Test
	public void aTextOrJsonPageIsForEveryTopLevelRequest() throws IOException {
		page("slow.json", "{\"id\":\"${request-id}\"}");
		GuardPage page = loaded("slow.json");

		assertEquals("{\"id\":\"" + UUID + "\"}", page.render(context(FCHeaders.COMPONENT_TOPLEVEL, "GET", null), 429));
		assertNull(page.render(context(FCHeaders.COMPONENT_INCLUDE, "GET", null), 429));
	}

	// ---- the engine ---------------------------------------------------------------------------------------------

	@Test
	public void theEngineReadsPagesAtLoadAndKeepsARuleWhosePageIsMissing() throws IOException {
		page("blocked.html", "<p>${request-id}</p>");
		rules("ok      | uri~^/ok      | reject:403 @pages/blocked.html",
				"missing | uri~^/missing | reject:403 @pages/gone.html");
		GuardRuleEngine engine = new GuardRuleEngine(4096);

		GuardRule ok = rule(engine, "ok");
		assertNull(ok.getAction().getPage().getProblem());
		assertEquals("<p>" + UUID + "</p>", ok.getAction().getPage().render(browser(), 403));

		GuardRule missing = rule(engine, "missing");
		assertNotNull("the rule is not dropped: dropping it would lift the block", missing);
		assertEquals("403 Rejected", missing.getAction().getBody());
		assertEquals("reject:403 @pages/gone.html (page unreadable: conf/pages/gone.html is missing - answering in text)",
				missing.toEntry().getAction());
		assertEquals("reject:403 @pages/blocked.html", ok.toEntry().getAction());
	}

	@Test
	public void anEditedPageIsServedAfterAReload() throws IOException {
		page("blocked.txt", "one");
		rules("r | uri~^/r | reject:403 @pages/blocked.txt");
		GuardRuleEngine engine = new GuardRuleEngine(4096);
		page("blocked.txt", "two");

		assertEquals("read at load, not per request", "one",
				rule(engine, "r").getAction().getPage().render(browser(), 403));
		engine.reload();
		assertEquals("two", rule(engine, "r").getAction().getPage().render(browser(), 403));
	}

	@Test
	public void validationRefusesAPageTheNodeCannotRead() throws IOException {
		page("blocked.html", "x");
		rules("placeholder | uri~^/never | reject:404");
		GuardRuleEngine engine = new GuardRuleEngine(4096);

		List<String> errors = engine.validate("a | uri~^/a | reject:403 @pages/blocked.html\n"
				+ "b | uri~^/b | challenge pow else reject:403 @pages/gone.html\n"
				+ "c | uri~^/c | reject:403 @nope.html\n");
		assertEquals(errors.toString(), 2, errors.size());
		assertTrue(errors.get(0), errors.get(0).startsWith("line 2: page conf/pages/gone.html is missing"));
		assertTrue(errors.get(1), errors.get(1).startsWith("line 3: '@nope.html'"));
	}

	private static GuardRule rule(GuardRuleEngine engine, String name) {
		for (GuardRule rule : engine.getRules())
			if (name.equals(rule.getName()))
				return rule;
		return null;
	}
}
