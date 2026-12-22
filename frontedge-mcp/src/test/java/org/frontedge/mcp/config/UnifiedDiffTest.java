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

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Test;

public class UnifiedDiffTest {

	@Test
	public void asDiffWritesIt() {
		assertEquals("", UnifiedDiff.of("f", "a\n", "a\n"));
		assertEquals("""
				--- f
				+++ f (proposed)
				@@ -2,7 +2,7 @@
				 2
				 3
				 4
				-5
				+five
				 6
				 7
				 8
				""", UnifiedDiff.of("f", "1\n2\n3\n4\n5\n6\n7\n8\n9\n", "1\n2\n3\n4\nfive\n6\n7\n8\n9\n"));
		assertEquals("--- f\n+++ f (proposed)\n@@ -0,0 +1,1 @@\n+a\n", UnifiedDiff.of("f", "", "a\n"));
		assertEquals("--- f\n+++ f (proposed)\n@@ -1,1 +1,1 @@\n-a\n\\ No newline at end of file\n+a\n",
				UnifiedDiff.of("f", "a", "a\n"));
	}

	/** Whatever the two files, applying the diff to the one gives the other. */
	@Test
	public void appliedToTheOldFileItGivesTheNew() {
		Random random = new Random(42);
		for (int round = 0; round < 2000; round++) {
			String before = text(random);
			String after = text(random);
			assertEquals(before + "\n->\n" + after, after, apply(before, UnifiedDiff.of("f", before, after)));
		}
	}

	@Test
	public void twoLargeFilesWithNothingInCommonAreOneBlock() {
		String before = "a\n".repeat(3000);
		String after = "b\n".repeat(3000);
		assertTrue(UnifiedDiff.of("f", before, after).contains("@@ -1,3000 +1,3000 @@"));
	}

	private static String text(Random random) {
		StringBuilder text = new StringBuilder();
		for (int i = random.nextInt(30); i > 0; i--)
			text.append((char) ('a' + random.nextInt(4))).append('\n');
		return random.nextBoolean() || text.isEmpty() ? text.toString() : text.substring(0, text.length() - 1);
	}

	private static String apply(String before, String diff) {
		if (diff.isEmpty())
			return before;
		List<String> old = new ArrayList<>(List.of(before.split("(?<=\n)")));
		old.removeIf(String::isEmpty);
		StringBuilder result = new StringBuilder();
		int next = 0;
		String[] lines = diff.split("(?<=\n)");
		Pattern header = Pattern.compile("@@ -(\\d+),(\\d+) \\+\\d+,\\d+ @@\n");
		for (int i = 2; i < lines.length; i++) {
			Matcher hunk = header.matcher(lines[i]);
			if (hunk.matches()) {
				int start = Integer.parseInt(hunk.group(1)) - ("0".equals(hunk.group(2)) ? 0 : 1);
				while (next < start)
					result.append(old.get(next++));
				continue;
			}
			if (lines[i].startsWith("\\"))
				continue;
			String line = lines[i].substring(1);
			if (i + 1 < lines.length && lines[i + 1].startsWith("\\"))
				line = line.substring(0, line.length() - 1);
			if ('+' != lines[i].charAt(0))
				assertEquals(old.get(next++), line);
			if ('-' != lines[i].charAt(0))
				result.append(line);
		}
		while (next < old.size())
			result.append(old.get(next++));
		return result.toString();
	}
}
