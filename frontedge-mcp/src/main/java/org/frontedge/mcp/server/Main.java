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
package org.frontedge.mcp.server;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.frontedge.mcp.edge.EdgeList;
import org.frontedge.mcp.edge.Fleet;
import org.frontedge.mcp.edge.Settings;
import org.frontedge.mcp.edge.SettingsFile;
import org.frontedge.mcp.edge.Switches;
import org.frontedge.mcp.edge.Tools;

/**
 * The launcher. stdout is the protocol: one line on it that is not an MCP message and the client drops the session. So
 * the real stdout is taken here and {@code System.out} becomes stderr <b>before anything that could log is loaded</b> -
 * this class has no logger and no static state, and must not get any.
 */
public final class Main {

	private static final int EXIT_CONFIG = 2;

	private Main() {
	}

	public static void main(String[] args) {
		PrintStream protocol = System.out;
		System.setOut(System.err);
		// ours, not whichever logback.xml comes first on the class path; an operator's own -D wins
		if (null == System.getProperty("logback.configurationFile"))
			System.setProperty("logback.configurationFile", "frontedge-mcp-logback.xml");

		Settings settings = null;
		try {
			settings = settings(args);
		} catch (IllegalArgumentException e) {
			refuse(e.getMessage());
		}
		Fleet fleet = new Fleet(settings);
		EndOfInput in = new EndOfInput(System.in);
		StdioServer.start(new Tools(fleet, settings), in, protocol);
		// after the start, and beside it: a dead edge takes seconds to say nothing, and the client is waiting
		Thread.ofVirtual().start(fleet::reportKeys);

		// The client ends a session by closing stdin. The SDK's threads outlive that while any request is unanswered -
		// one sent without the handshake never is - and every such session would leave a JVM behind.
		in.await();
		System.exit(0);
	}

	private static Settings settings(String[] args) {
		String file = null;
		List<String> allow = new ArrayList<>();
		for (int i = 0; i < args.length; i++) {
			if ("--allow-content".equals(args[i]))
				allow.add(Switches.CONTENT);
			else if ("--allow-write".equals(args[i]))
				allow.addAll(Switches.WRITE);
			else if ("--allow".equals(args[i]) && i + 1 < args.length)
				allow.addAll(List.of(args[++i].split(",")));
			else if ("--config".equals(args[i]) && i + 1 < args.length && null == file)
				file = args[++i];
			else   // an argument ignored is a switch its operator believes is on
				throw new IllegalArgumentException("the arguments are --config <file>, --allow <switch>,<switch>..., --allow-write"
						+ " (" + String.join(", ", Switches.WRITE) + ") and --allow-content; without a file the edges are read from "
						+ EdgeList.EDGES + " and " + EdgeList.API_KEY + ". With no switch no node is changed");
		}
		if (null == file)
			return new Settings(EdgeList.fromEnvironment(System.getenv()), Switches.of(allow), false);
		return SettingsFile.read(Path.of(file), System.getenv(), Switches.of(allow));
	}

	private static void refuse(String reason) {
		System.err.println("frontedge-mcp: " + reason);
		System.exit(EXIT_CONFIG);
	}
}
