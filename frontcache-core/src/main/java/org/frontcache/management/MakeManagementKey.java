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
package org.frontcache.management;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Makes a management key, for a host without {@code openssl} (2.17.0): prints a generated secret once, and the
 * {@code conf/management-keys.conf} line that carries its hash. The documented way is the two-command recipe -
 * {@code KEY="fck_$(openssl rand -hex 32)"; printf %s "$KEY" | sha256sum} - and this does exactly that.
 *
 * <pre>
 * java -cp frontcache-core-&lt;version&gt;.jar org.frontcache.management.MakeManagementKey cms invalidate
 * </pre>
 *
 * A named key's secret is generated, never chosen: the hash of a guessable value is guessable. So this takes no
 * secret, and the file accepts only a hash.
 */
public final class MakeManagementKey {

	/** The prefix: a secret scanner can match it, a person can tell what they hold. The node does not parse it. */
	static final String PREFIX = "fck_";

	private MakeManagementKey() {
	}

	public static void main(String[] args) {
		System.exit(run(args, System.out, System.err, new SecureRandom()));
	}

	static int run(String[] args, PrintStream out, PrintStream err, SecureRandom random) {
		if (args.length < 2)
		{
			err.println("usage: MakeManagementKey <name> <scope>[,<scope>...]");
			err.println("  scopes: metrics, read, invalidate, cache, config, plugins, all");
			return 2;
		}

		String name = args[0];
		List<String> scopes = new ArrayList<>();
		for (int i = 1; i < args.length; i++)
			for (String token : args[i].split(","))
				if (!token.isBlank())
					scopes.add(token.trim());

		byte[] bytes = new byte[32];
		random.nextBytes(bytes);
		String secret = PREFIX + HexFormat.of().formatHex(bytes);
		String hash = "sha256:" + HexFormat.of().formatHex(ManagementKey.sha256(secret.getBytes(StandardCharsets.UTF_8)));
		String line = name + " | " + String.join(", ", scopes) + " | " + hash;

		// the line must be one the node accepts - checked here, so a typo is said now and not at the next reload
		ManagementKeysFile.Parsed parsed = ManagementKeysFile.parse(line, List.of());
		if (parsed.refused())
		{
			for (String error : parsed.errors())
				err.println(error.replaceFirst("^line 1: ", ""));
			return 2;
		}

		out.println("secret (shown once - give it to the caller, keep it nowhere else):");
		out.println("  " + secret);
		out.println("line for conf/" + ManagementKeysFile.FILE_NAME + ":");
		out.println("  " + line);
		return 0;
	}
}
