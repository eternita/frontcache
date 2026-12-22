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

import java.util.ArrayList;
import java.util.List;

/** Two versions of a small text file as {@code diff -u} shows them. */
public final class UnifiedDiff {

	private static final int CONTEXT = 3;

	/** Past this many comparisons the differing middle is shown as one block replaced: right, and not minimal. */
	private static final long MAX_CELLS = 4_000_000;

	private static final String NO_NEWLINE = "\\ No newline at end of file";

	private record Edit(char kind, String line) {
	}

	private UnifiedDiff() {
	}

	/** @return "" when they are the same */
	public static String of(String fileName, String before, String after) {
		if (before.equals(after))
			return "";
		List<Edit> edits = edits(lines(before), lines(after));

		StringBuilder diff = new StringBuilder("--- " + fileName + "\n+++ " + fileName + " (proposed)\n");
		int oldLine = 1;
		int newLine = 1;
		int from = 0;
		while (from < edits.size()) {
			int first = from;
			while (first < edits.size() && ' ' == edits.get(first).kind())
				first++;
			if (first == edits.size())
				break;
			int start = Math.max(from, first - CONTEXT);
			oldLine += start - from;
			newLine += start - from;

			// the hunk goes on while the next change is within both contexts of this one
			int end = first;
			for (int i = first; i < edits.size() && i <= end + 2 * CONTEXT; i++)
				if (' ' != edits.get(i).kind())
					end = i;
			end = Math.min(edits.size(), end + 1 + CONTEXT);

			int oldCount = 0;
			int newCount = 0;
			StringBuilder hunk = new StringBuilder();
			for (Edit edit : edits.subList(start, end)) {
				oldCount += '+' == edit.kind() ? 0 : 1;
				newCount += '-' == edit.kind() ? 0 : 1;
				hunk.append(edit.kind()).append(edit.line());
				if (!edit.line().endsWith("\n"))
					hunk.append('\n').append(NO_NEWLINE).append('\n');
			}
			diff.append("@@ -").append(range(oldLine, oldCount)).append(" +").append(range(newLine, newCount))
					.append(" @@\n").append(hunk);
			oldLine += oldCount;
			newLine += newCount;
			from = end;
		}
		return diff.toString();
	}

	/** An empty side is placed after the line before it. */
	private static String range(int line, int count) {
		return (0 == count ? line - 1 : line) + "," + count;
	}

	/** Each with its line break, so that a last line without one is a line of its own kind. */
	private static List<String> lines(String text) {
		List<String> lines = new ArrayList<>();
		int start = 0;
		while (start < text.length()) {
			int newline = text.indexOf('\n', start);
			int end = -1 == newline ? text.length() : newline + 1;
			lines.add(text.substring(start, end));
			start = end;
		}
		return lines;
	}

	private static List<Edit> edits(List<String> before, List<String> after) {
		int head = 0;
		while (head < before.size() && head < after.size() && before.get(head).equals(after.get(head)))
			head++;
		int tail = 0;
		while (tail < before.size() - head && tail < after.size() - head
				&& before.get(before.size() - 1 - tail).equals(after.get(after.size() - 1 - tail)))
			tail++;

		List<Edit> edits = new ArrayList<>();
		before.subList(0, head).forEach(line -> edits.add(new Edit(' ', line)));
		middle(before.subList(head, before.size() - tail), after.subList(head, after.size() - tail), edits);
		before.subList(before.size() - tail, before.size()).forEach(line -> edits.add(new Edit(' ', line)));
		return edits;
	}

	/** By the longest common subsequence. */
	private static void middle(List<String> before, List<String> after, List<Edit> edits) {
		int n = before.size();
		int m = after.size();
		int i = 0;
		int j = 0;
		if ((long) n * m <= MAX_CELLS) {
			int[][] common = new int[n + 1][m + 1];
			for (int a = n - 1; a >= 0; a--)
				for (int b = m - 1; b >= 0; b--)
					common[a][b] = before.get(a).equals(after.get(b)) ? common[a + 1][b + 1] + 1
							: Math.max(common[a + 1][b], common[a][b + 1]);
			while (i < n && j < m) {
				if (before.get(i).equals(after.get(j))) {
					edits.add(new Edit(' ', before.get(i++)));
					j++;
				} else if (common[i + 1][j] >= common[i][j + 1]) {
					edits.add(new Edit('-', before.get(i++)));
				} else {
					edits.add(new Edit('+', after.get(j++)));
				}
			}
		}
		while (i < n)
			edits.add(new Edit('-', before.get(i++)));
		while (j < m)
			edits.add(new Edit('+', after.get(j++)));
	}
}
