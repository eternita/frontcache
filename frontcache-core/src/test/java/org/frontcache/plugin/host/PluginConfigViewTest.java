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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Properties;

import org.frontcache.plugin.PluginManifest;
import org.junit.Test;

/**
 * A plugin's file, masked: exactly the declared settings, every other line as it is on disk - or a refusal that names
 * a setting and never a value. {@link #SECRET} is in every file here and in no answer.
 */
public class PluginConfigViewTest {

	private static final String SECRET = "https://hooks.example/T0/s3cr3t-Value";

	private static final String PATHS = "a.sinks.*.url, a.sinks.*.password, a.secret";

	private static PluginManifest manifest(String secrets) {
		Properties p = new Properties();
		p.putAll(java.util.Map.of("id", "alerts", "class", "x.Y", "version", "1", "plugin-api", "1", "kinds", "manage",
				"config", "alerts.conf"));
		if (null != secrets)
			p.put("secrets", secrets);
		return PluginManifest.parse(p, "test");
	}

	private static PluginConfigView.View view(String content) {
		return view(content, false);
	}

	private static PluginConfigView.View view(String content, boolean dropComments) {
		PluginConfigView.View view = PluginConfigView.of(content, manifest(PATHS), dropComments);
		assertFalse("the secret is in the answer: " + view, view.toString().contains("s3cr3t"));
		assertTrue("text or a refusal, never both", (null == view.text()) != (null == view.refusal()));
		return view;
	}

	private static void masks(String expected, String content, String... paths) {
		PluginConfigView.View view = view(content);
		assertNull(view.refusal(), view.refusal());
		assertEquals(expected, view.text());
		assertEquals(List.of(paths), view.masked());
	}

	private static void refuses(String reason, String content) {
		PluginConfigView.View view = view(content);
		assertNotNull("shown: " + view.text(), view.refusal());
		assertTrue(view.refusal(), view.refusal().contains(reason));
		assertTrue(view.masked().isEmpty());
	}

	// ---- the three states ------------------------------------------------------------------------------------

	@Test
	public void aManifestThatSaysNothingIsRefusedAndOneThatSaysNoneIsNot() {
		String content = "a.secret = \"x\" # why\n";
		PluginConfigView.View unknown = PluginConfigView.of(content, manifest(null), false);
		assertNull(unknown.text());
		assertTrue(unknown.refusal(), unknown.refusal().contains("does not say which of its settings are secrets"));

		PluginConfigView.View none = PluginConfigView.of(content, manifest(""), false);
		assertEquals(content, none.text());
		assertNull(none.refusal());
		assertEquals("a.secret = \"x\" #\n", PluginConfigView.of(content, manifest(""), true).text());
	}

	// ---- masked exactly here ---------------------------------------------------------------------------------

	@Test
	public void theDeclaredSettingsAreMaskedAndEveryOtherLineIsKept() {
		masks("""
				# what the pager gets
				a {
				  client-key = hash   # personal data

				  sinks {
				    ops-slack { type = slack, url = "<fc-redacted>" }  // the channel
				    ops-mail  { type = smtp, host = smtp.example.com,
				                password = ${?FC_PW}, user = ${?FC_USER} }
				    "ops.two" { url: "<fc-redacted>" }
				  }
				  rules = [ { name = down, on = circuit.changed, notify = [ops-slack] } ]
				}
				""", """
				# what the pager gets
				a {
				  client-key = hash   # personal data

				  sinks {
				    ops-slack { type = slack, url = "https://hooks.example/T0/s3cr3t-Value" }  // the channel
				    ops-mail  { type = smtp, host = smtp.example.com,
				                password = ${?FC_PW}, user = ${?FC_USER} }
				    "ops.two" { url: "https://hooks.example/other/s3cr3t" }
				  }
				  rules = [ { name = down, on = circuit.changed, notify = [ops-slack] } ]
				}
				""", "a.sinks.ops-slack.url", "a.sinks.\"ops.two\".url");
	}

	@Test
	public void howeverAValueIsWritten() {
		masks("a.sinks.s.url = \"<fc-redacted>\"\na.sinks.s.type = slack\n", "a.sinks.s.url = \"" + SECRET + "\"\na.sinks.s.type = slack\n",
				"a.sinks.s.url");
		masks("a { secret = \"<fc-redacted>\"\n x = 1 }", "a { secret = \"\"\"line1\ns3cr3t \"quoted\" \"\"\"\"\n x = 1 }", "a.secret");
		masks("a { secret = \"<fc-redacted>\", x = 1 }", "a { secret = s3cr3t with spaces, x = 1 }", "a.secret");
		masks("a { secret = \"<fc-redacted>\" }", "a { secret = 12345678 }", "a.secret");
		masks("a { secret = \"<fc-redacted>\" }", "a { secret = \"https://h/s3cr3t/\"${?TOKEN} }", "a.secret");
		masks("a { secret = \"<fc-redacted>\" }", "a { secret = [ \"s3cr3t-1\", \"s3cr3t-2\" ] }", "a.secret");
		masks("a { secret = \"<fc-redacted>\" }", "a { secret = { one = \"s3cr3t-1\", two { x = \"s3cr3t-2\" } } }", "a.secret");
		masks("{\"a\":{\"secret\":\"<fc-redacted>\",\"x\":1}}", "{\"a\":{\"secret\":\"s3cr3t\",\"x\":1}}", "a.secret");
		masks("a {\r\n secret = \"<fc-redacted>\"\r\n x = 1\r\n}\r\n", "a {\r\n secret = \"s3cr3t\"\r\n x = 1\r\n}\r\n", "a.secret");
	}

	@Test
	public void aLoneSubstitutionIsTheFilesTextAndStays() {
		masks("a { secret = ${?FC_SECRET} }", "a { secret = ${?FC_SECRET} }");
		masks("a { secret = ${FC_SECRET} }", "a { secret = ${FC_SECRET} }");
		masks("a { secret = null }", "a { secret = null }");
	}

	@Test
	public void aFileWithoutTheSettingsIsAsItIs() {
		for (String content : List.of("", "# nothing yet\n", "a { }\n", "b.secret-ish = 1\n"))
			masks(content, content);
	}

	/** The last one counts for the parser; the document drops the others and leaves their line. */
	@Test
	public void aSettingGivenTwice() {
		masks("a { \n secret = \"<fc-redacted>\" }", "a { secret = \"s3cr3t-1\"\n secret = \"s3cr3t-2\" }", "a.secret");
		masks("a { \n secret = \"<fc-redacted>\" }", "a { secret = \"s3cr3t-default\"\n secret = ${?FC_SECRET} }", "a.secret");
		masks("a { secret = \"<fc-redacted>\" }\na { secret = \"<fc-redacted>\" }\n",
				"a { secret = \"s3cr3t-1\" }\na { secret = \"s3cr3t-2\" }\n", "a.secret");
	}

	/** The files a plugin refuses are the ones somebody asks about: a value where a block belongs may be the secret. */
	@Test
	public void aValueWhereABlockBelongsIsMaskedWhole() {
		masks("a { sinks = \"<fc-redacted>\" }", "a { sinks = \"" + SECRET + "\" }", "a.sinks");
		masks("a { sinks = \"<fc-redacted>\" }", "a { sinks = [ { type = slack, url = \"" + SECRET + "\" } ] }", "a.sinks");
		masks("a { sinks { s = \"<fc-redacted>\" } }", "a { sinks { s = \"" + SECRET + "\" } }", "a.sinks.s");
	}

	// ---- refused ---------------------------------------------------------------------------------------------

	@Test
	public void whatCannotBeMaskedWithCertaintyIsNotShown() {
		refuses("does not parse as HOCON, line 2", "a {\n secret = s3cr3t]x }");
		refuses("does not parse as HOCON", "a { secret = \"s3cr3t\n");
		refuses("includes another file", "include \"other.conf\"\na.secret = \"s3cr3t\"\n");
		refuses("includes another file", "a { include required(file(\"/etc/s3cr3t\")) }\n");
		refuses("a.sinks.s is put together", "base { url = \"s3cr3t\" }\na.sinks.s = ${base} { type = slack }\n");
		refuses("a is put together", "base { secret = \"s3cr3t\" }\na = ${base}\n");
		refuses("a.secret is put together from several blocks", "a = { secret = \"s3cr3t\" } { x = 1 }\n");
		refuses("a.secret is written in a way", "a { secret { x = \"s3cr3t\" }\n y = 1 }\n");
		refuses("a.secret takes its value from another", "a { secret = [\"s3cr3t-1\"]\n secret += \"s3cr3t-2\" }\n");
	}

	/** The substitution would be shown, and beside it the value it stands for. */
	@Test
	public void aSubstitutionIntoTheSameFileIsNotTheEnvironments() {
		refuses("a.secret takes its value from another setting of the file, base.key", "base.key = \"s3cr3t\"\na.secret = ${base.key}\n");
		refuses("another setting of the file, base.key", "base { key = \"s3cr3t\" }\na.sinks.s.url = \"https://h/\"${?base.key}\n");
		refuses("another setting of the file, base.key", "base.key = \"s3cr3t\"\na.secret { x = ${base.key} }\n");
	}

	@Test
	public void aSecondCopyIsMaskedInACommentAndARefusalAnywhereElse() {
		masks("a.secret = \"<fc-redacted>\"  # was <fc-redacted>, and still is\n", "a.secret = \"s3cr3t-1\"  # was s3cr3t-1, and still is\n",
				"a.secret");
		refuses("a second time", "a { secret = \"s3cr3t-1\", note = \"it is s3cr3t-1\" }");
		refuses("a second time", "a { secret = \"s3cr3t-1\", notes = [ x, \"s3cr3t-1\" ] }");
		refuses("a second time", "a { secret = \"s3cr3t-1\"\n secret = \"s3cr3t-2\"\n note = \"s3cr3t-1\" }");
		refuses("a second time", "a { secret = \"s3cr3t \\\"1\\\"\", note = \"it is s3cr3t \\\"1\\\"\" }");
	}

	// ---- comments --------------------------------------------------------------------------------------------

	@Test
	public void aCommentKeepsItsWordsAndLosesWhatLooksLikeASecret() {
		PluginConfigView.View view = view("""
				# see https://docs.example.com/ and ask ops
				# url = "https://hooks.example/old/s3cr3t"
				#   password: s3cr3t two   \n// the old hook: https://user:s3cr3t@hooks.example:8443/T0/s3cr3t
				# token abcdef0123456789abcdef-s3cr3t was revoked
				# secret = ${?FC_SECRET}
				a.x = "# url = kept, it is no comment"
				""");
		assertEquals("""
				# see https://docs.example.com/ and ask ops
				# url = <fc-redacted>
				#   password: <fc-redacted>   \n// the old hook: https://<fc-redacted>@hooks.example:8443/<fc-redacted>
				# token <fc-redacted> was revoked
				# secret = ${?FC_SECRET}
				a.x = "# url = kept, it is no comment"
				""", view.text());
		assertEquals(5, view.commentsMasked());
		assertTrue(view.masked().isEmpty());
	}

	@Test
	public void commentsCanBeDropped() {
		PluginConfigView.View view = view("# old: s3cr3t\na.secret = \"s3cr3t-1\" // s3cr3t too\n", true);
		assertEquals("#\na.secret = \"<fc-redacted>\" #\n", view.text());
		assertEquals(2, view.commentsMasked());
	}

	/** The view is HOCON: what reads the file reads it. */
	@Test
	public void theViewParsesAndIsItsOwnView() {
		String text = view("a { sinks { s { url = \"" + SECRET + "\" } } } # https://h.example/s3cr3t\n").text();
		assertEquals("<fc-redacted>", com.typesafe.config.ConfigFactory.parseString(text).getString("a.sinks.s.url"));
		assertEquals(text, view(text).text());
	}
}
