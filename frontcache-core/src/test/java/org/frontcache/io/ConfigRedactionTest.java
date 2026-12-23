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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.frontcache.guard.GuardRuleParser;
import org.junit.Test;

/** The five core files, masked by the core's own grammar: a credential goes, the rule around it stays readable. */
public class ConfigRedactionTest {

	private static String guard(String line) {
		String masked = ConfigRedaction.of(ConfigFile.GUARD_RULES, line).text();
		assertFalse(masked, masked.contains("s3cr3t"));
		assertEquals("masked once is masked", masked, ConfigRedaction.of(ConfigFile.GUARD_RULES, masked).text());
		return masked;
	}

	@Test
	public void aCredentialHeadersExpressionIsMaskedAndTheRuleStays() {
		assertEquals("direct | !header:X-Origin-Auth~<fc-redacted> | reject:403",
				guard("direct | !header:X-Origin-Auth~^s3cret-s3cr3t$ | reject:403"));
		assertEquals("a | uri~^/(a|b) ; header:authorization ~ <fc-redacted> ; method:GET | allow",
				guard("a | uri~^/(a|b) ; header:authorization ~ (s3cr3t|s3cr3t2) ; method:GET | allow"));
		assertEquals("a | header:Cookie~<fc-redacted>;header:X-Api-Key~<fc-redacted> | allow",
				guard("a | header:Cookie~sid=s3cr3t[|;]x;header:X-Api-Key~s3cr3t | allow"));
		ConfigRedaction.View view = ConfigRedaction.of(ConfigFile.BOTS, "# x\nours | header:X-Token~s3cr3t | bot\n");
		assertEquals("# x\nours | header:X-Token~<fc-redacted> | bot\n", view.text());
		assertEquals(List.of("line 2: header:X-Token"), view.masked());
	}

	@Test
	public void aRuleWithoutACredentialIsAsItWas() {
		String rules = """
				# scanners
				spam   | uri~^/(wp-admin|xmlrpc)\\.php ; !header:Referer~example\\.com | reject:403 Go away
				keys   | header:X-Api-Key | allow
				search | uri~^/search ; query~token=[a-f0-9]{8,} | redirect:302 /search?page=1&q=${query}
				ua     | ua~(curl|wget) | reject:403 | dry-run
				""";
		ConfigRedaction.View view = ConfigRedaction.of(ConfigFile.GUARD_RULES, rules);
		assertEquals(rules, view.text());
		assertTrue(view.masked().isEmpty());
		assertEquals(0, view.commentsMasked());
	}

	/** Such a line runs nowhere, and is still in the file. */
	@Test
	public void aLineTheParserRefusesIsMaskedFurtherNeverLess() {
		guard("a | header:X-Auth~s3cr3t;s3cr3t2 | allow");
		guard("a | header:X-Auth~s3cr3t|s3cr3t2 | allow");
		guard("a | header:X-Auth~(s3cr3t | allow s3cr3t");
		guard("header:X-Auth~s3cr3t");
	}

	@Test
	public void aRedirectsAndAnInitUrlsCredentials() {
		assertEquals("a | uri~^/x | redirect:302 https://b.example/in?access_token=<fc-redacted>&page=2",
				guard("a | uri~^/x | redirect:302 https://b.example/in?access_token=s3cr3t&page=2"));
		assertEquals("a | uri~^/x | redirect:302 /in?key=${url:enc}", guard("a | uri~^/x | redirect:302 /in?key=${url:enc}"));

		ConfigRedaction.View view = ConfigRedaction.of(ConfigFile.FALLBACKS,
				"https?://[^/]+/a\\?key=1 a.html\nhttps://x/b b.html https://user:s3cr3t@o.example/b?sig=1&password=s3cr3t\n");
		assertEquals("https?://[^/]+/a\\?key=1 a.html\nhttps://x/b b.html https://user:<fc-redacted>@o.example/b?sig=1&password=<fc-redacted>\n",
				view.text());
		assertEquals(List.of("line 2: init URL"), view.masked());
	}

	@Test
	public void aCommentIsBestEffortAndACommentedOutRuleIsARule() {
		assertEquals("#direct | !header:X-Origin-Auth~<fc-redacted> | reject:403",
				guard("#direct | !header:X-Origin-Auth~s3cr3t | reject:403"));
		assertEquals("# https://docs.example.com/<fc-redacted> - see docs/guard-grammar.md",
				guard("# https://docs.example.com/s3cr3t/page - see docs/guard-grammar.md"));
		assertEquals("! hash <fc-redacted>", ConfigRedaction.of(ConfigFile.RESILIENCE, "! hash 0123456789abcdef0123456789").text());
		assertEquals("#resilience.command.default.execution.isolation.thread.timeoutInMilliseconds=10000", ConfigRedaction
				.of(ConfigFile.RESILIENCE, "#resilience.command.default.execution.isolation.thread.timeoutInMilliseconds=10000").text());
		assertEquals(2, ConfigRedaction.of(ConfigFile.DYNAMIC_URLS, "# https://a/b https://c/d\n^/x$").commentsMasked());
	}

	/** A masked file reads as the file does - it is only never written. */
	@Test
	public void theMaskedRulesStillParse() {
		for (String rule : List.of("direct | !header:X-Origin-Auth~^s3cr3t$ | reject:403",
				"a | header:Authorization~^Basic s3cr3t ; uri~^/x | redirect:302 /in?token=s3cr3t"))
			GuardRuleParser.splitFields(guard(rule)).forEach(field -> assertFalse(field.isBlank()));
		org.frontcache.guard.GuardPredicateFactory.parse("header:X-Origin-Auth~" + ConfigRedaction.MARKER,
				org.frontcache.guard.GuardPredicateFactory.Scope.GUARD);
	}

	@Test
	public void theParsedViewsConditionAndUrl() {
		assertEquals("!header:X-Auth~<fc-redacted> ; uri~^/x", ConfigRedaction.condition("!header:X-Auth~s3cr3t ; uri~^/x"));
		assertEquals("https://<fc-redacted>@h/x", ConfigRedaction.url("https://s3cr3t@h/x"));
		assertEquals(null, ConfigRedaction.url(null));
	}

	@Test
	public void aMarkerIsFoundOnEachOfItsLines() {
		assertEquals(List.of(), ConfigRedaction.markerErrors("a\nb"));
		assertEquals(List.of("line 2 holds a redaction marker - this is a masked view of the file, not the file",
				"line 3 holds a redaction marker - this is a masked view of the file, not the file"),
				ConfigRedaction.markerErrors("a\n# was <fc-redacted>\nx = \"<fc-redacted>\""));
	}
}
