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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.frontcache.bots.VisitorTypes;
import org.frontcache.io.ConfigFile;
import org.junit.Test;

/** No node runs in this JVM: what a line is wrong for is an error, what only a node knows is said not to be checked. */
public class ConfigCheckTest {

	@Test
	public void everyFilesParserRefusesWhatItCannotRead() {
		refuses(ConfigFile.GUARD_RULES, "ok | uri~^/a | allow\n\nthis is | not a rule ((", "line 3: ");
		refuses(ConfigFile.BOTS, "Googlebot\nx | ua~( | bot", "line 2: ");
		refuses(ConfigFile.DYNAMIC_URLS, "# ours\n^/a(.*", "line 2: ");
		refuses(ConfigFile.FALLBACKS, "^/a.*", "line 1: ");
		refuses(ConfigFile.RESILIENCE, "a=\\u00zz", "not a readable properties file");
	}

	@Test
	public void whatANodeWouldAcceptPasses() {
		String rules = """
				# comment
				ours   | client-ip:@bots/google.txt ; ua~Googlebot | allow
				listed | client-ip:@lists/banned.txt | reject:403 @pages/blocked.html
				tls    | ja4:@lists/tls.txt | score bad +3
				bad    | score:bad>=3 | reject:403 | dry-run
				loud   | uri~^/search ; rate:100/10s key=prefix | reject:429
				slow   | uri~^/api | pace:5/1s | dry-run
				moved  | host:ip | redirect:301 https://www.example.com${uri}
				human  | uri~^/buy ; !cookie-hmac:fc_pass | challenge pow else reject:403 | dry-run
				direct | !edge-token | reject:403 | dry-run
				vip    | client-type:customer | allow
				geo    | ext:country:US | reject:403 | dry-run
				""";
		ConfigCheck check = guard(rules);
		assertEquals(List.of(), check.errors());
		assertEquals(11, check.rules().size());
		String notChecked = String.join("\n", check.notChecked());
		for (String said : List.of("conf/bots/google.txt", "conf/lists/banned.txt", "conf/lists/tls.txt",
				"conf/pages/blocked.html", "redirects to www.example.com", "line 9: the node refuses it without front-cache.visitor",
				"line 9: whether a plugin on the node runs the challenge pow", "line 10: the node refuses it without front-cache.edge-token",
				"client-type:customer", "line 12: whether a plugin on the node answers ext:country:US"))
			assertTrue(said + " in " + notChecked, notChecked.contains(said));
	}

	@Test
	public void withAnEdgesTypesAnUndeclaredOneIsAnError() {
		VisitorTypes types = ConfigCheck.typesOf("@type customer like guest\n@type broken\nGooglebot\n");
		assertEquals(List.of(), ConfigCheck.of(ConfigFile.GUARD_RULES, "a | client-type:customer | allow", types).errors());
		assertEquals(1, ConfigCheck.of(ConfigFile.GUARD_RULES, "a | client-type:custommer | allow", types).errors().size());
	}

	/** The parser saw another value in its place; its message must quote what the person wrote. */
	@Test
	public void aRefusalQuotesTheLineAsWritten() {
		String line = "a | client-ip:@bots/google.txt ; nonsense | allow";
		String error = guard(line).errors().get(0);
		assertTrue(error, error.contains("nonsense") && !error.contains("198.18."));
		error = guard("a | client-ip:@bots/google.txt | client-ip | what").errors().get(0);
		assertTrue(error, error.contains("client-ip:@bots/google.txt"));
	}

	/** A list's name is not a way to read this machine, nor to pass where the node refuses it. */
	@Test
	public void aPathTheNodeRefusesIsRefusedHere() {
		for (String path : List.of("/etc/passwd", "../../etc/passwd", "", "C:\\x"))
			assertEquals(path, 1, guard("a | client-ip:@" + path + " | allow").errors().size());
	}

	@Test
	public void aRedirectToItselfIsRefusedAsTheNodeDoes() {
		assertEquals(1, guard("a | uri~^/a | redirect:302 https://www.example.com/a").errors().size());
	}

	private static ConfigCheck guard(String content) {
		return ConfigCheck.of(ConfigFile.GUARD_RULES, content, null);
	}

	private static void refuses(ConfigFile file, String content, String start) {
		List<String> errors = ConfigCheck.of(file, content, null).errors();
		assertEquals(file + ": " + errors, 1, errors.size());
		assertTrue(file + ": " + errors, errors.get(0).startsWith(start));
	}
}
