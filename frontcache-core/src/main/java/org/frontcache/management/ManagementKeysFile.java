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

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The grammar of {@code conf/management-keys.conf} - read whole or refused whole.
 *
 * <pre>
 * # name     | scopes                     | the secret's hash  | options
 * cms        | invalidate                 | sha256:9f2c…e1
 * console    | read, invalidate, config   | sha256:c3d0…5b     | previous=sha256:77e1…90 until=2027-01-05
 * contractor | read                       | sha256:0b6f…d2     | expires=2027-02-01
 * </pre>
 *
 * A skipped line would be a key someone believes revoked or granted, so any error refuses the file: an unknown
 * scope, a malformed hash, a duplicate name or hash, an unknown option, a {@code previous} without {@code until}, a
 * key past {@value #MAX_KEYS}. <b>No message quotes a hash, a secret or a value that might be one</b> - a message
 * names the line and the field; a name or a scope is quoted only when it has the shape of one.
 */
public final class ManagementKeysFile {

	/** The file, under {@code conf/}. */
	public static final String FILE_NAME = "management-keys.conf";

	/** At most this many keys - which bounds the meter's {@code key} label at this + 2. */
	public static final int MAX_KEYS = 32;

	private static final Pattern NAME = Pattern.compile("[a-z0-9-]{1,32}");

	private static final Pattern HASH = Pattern.compile("sha256:[0-9a-fA-F]{64}");

	/** What a token must look like to be quoted in a message. */
	private static final Pattern QUOTABLE = Pattern.compile("[a-z][a-z-]{0,23}");

	/** The read: the keys, or the reasons the file was refused (then no key). */
	public record Parsed(List<ManagementKey> keys, List<String> errors) {

		public Parsed {
			keys = List.copyOf(keys);
			errors = List.copyOf(errors);
		}

		public boolean refused() {
			return !errors.isEmpty();
		}
	}

	private ManagementKeysFile() {
	}

	/**
	 * @param content   the file's text
	 * @param forbidden hashes no key may have - {@code front-cache.api-key}'s and its previous's: one secret is one
	 *                  key, or a scoped key could be the master in disguise
	 */
	public static Parsed parse(String content, List<byte[]> forbidden) {
		List<ManagementKey> keys = new ArrayList<>();
		List<String> errors = new ArrayList<>();
		Set<String> names = new HashSet<>();
		List<byte[]> hashes = new ArrayList<>();

		String[] lines = (null == content) ? new String[0] : content.split("\r?\n", -1);
		for (int i = 0; i < lines.length; i++)
		{
			int number = i + 1;
			String line = lines[i].trim();
			if (number == 1 && line.startsWith("\uFEFF"))
				line = line.substring(1).trim();
			if (line.isEmpty() || line.startsWith("#"))
				continue;

			ManagementKey key = parseLine(line, number, errors);
			if (null == key)
				continue;

			if (KeyGrant.MASTER.equals(key.name()))
			{
				errors.add("line " + number + ": the name 'master' is reserved - it is front-cache.api-key");
				continue;
			}
			if (!names.add(key.name()))
				errors.add("line " + number + ": the name '" + key.name() + "' is used twice");

			checkUnique(key.hash(), "hash", number, hashes, forbidden, errors);
			if (null != key.previous())
				checkUnique(key.previous(), "previous", number, hashes, forbidden, errors);

			keys.add(key);
		}

		if (keys.size() > MAX_KEYS)
			errors.add("the file names " + keys.size() + " keys - at most " + MAX_KEYS);

		return errors.isEmpty() ? new Parsed(keys, errors) : new Parsed(List.of(), errors);
	}

	private static void checkUnique(byte[] hash, String field, int number, List<byte[]> seen, List<byte[]> forbidden,
			List<String> errors) {
		for (byte[] other : seen)
			if (Arrays.equals(other, hash))
			{
				errors.add("line " + number + ": the " + field + " is another key's secret - one secret is one key");
				return;
			}
		if (null != forbidden)
			for (byte[] other : forbidden)
				if (null != other && Arrays.equals(other, hash))
				{
					errors.add("line " + number + ": the " + field + " is front-cache.api-key's secret - one secret"
							+ " is one key");
					return;
				}
		seen.add(hash);
	}

	private static ManagementKey parseLine(String line, int number, List<String> errors) {
		String[] fields = line.split("\\|", -1);
		if (fields.length < 3 || fields.length > 4)
		{
			errors.add("line " + number + ": expected 'name | scopes | sha256:<hash>' and optional options, "
					+ fields.length + " field(s) found");
			return null;
		}

		int before = errors.size();

		String name = fields[0].trim();
		if (!NAME.matcher(name).matches())
		{
			errors.add("line " + number + ": the name must be 1-32 of a-z, 0-9 and '-'");
			name = null;
		}

		Set<ManagementScope> scopes = scopes(fields[1], number, errors);

		byte[] hash = hash(fields[2].trim(), "the hash", number, errors);

		byte[] previous = null;
		LocalDate until = null;
		LocalDate expires = null;
		boolean previousSeen = false;
		boolean untilSeen = false;
		boolean expiresSeen = false;
		if (4 == fields.length)
		{
			for (String option : fields[3].trim().split("\\s+"))
			{
				if (option.isEmpty())
					continue;
				int eq = option.indexOf('=');
				String optionName = (eq < 0) ? option : option.substring(0, eq);
				String value = (eq < 0) ? null : option.substring(eq + 1);
				switch (optionName)
				{
				case "previous":
					if (previousSeen)
						errors.add("line " + number + ": previous is given twice");
					previousSeen = true;
					previous = hash(value, "previous", number, errors);
					break;
				case "until":
					if (untilSeen)
						errors.add("line " + number + ": until is given twice");
					untilSeen = true;
					until = date(value, "until", number, errors);
					break;
				case "expires":
					if (expiresSeen)
						errors.add("line " + number + ": expires is given twice");
					expiresSeen = true;
					expires = date(value, "expires", number, errors);
					break;
				default:
					errors.add("line " + number + ": unknown option"
							+ (QUOTABLE.matcher(optionName).matches() ? " '" + optionName + "'" : "")
							+ " - previous=, until= and expires= are the options");
				}
			}
			if (previousSeen && !untilSeen)
				errors.add("line " + number + ": previous needs until=<yyyy-mm-dd> - an overlap that never ends is two"
						+ " valid secrets for ever");
			if (untilSeen && !previousSeen)
				errors.add("line " + number + ": until= without previous= - it ends nothing");
		}

		if (errors.size() > before || null == name || null == scopes || null == hash)
			return null;
		return new ManagementKey(name, scopes, hash, previous, until, expires, number);
	}

	private static Set<ManagementScope> scopes(String field, int number, List<String> errors) {
		Set<ManagementScope> scopes = EnumSet.noneOf(ManagementScope.class);
		boolean ok = true;
		for (String token : field.split(","))
		{
			String id = token.trim();
			if (id.isEmpty())
				continue;
			ManagementScope scope = ManagementScope.of(id);
			if (null == scope)
			{
				errors.add("line " + number + ": unknown scope"
						+ (QUOTABLE.matcher(id).matches() ? " '" + id + "'" : "")
						+ " - the scopes are metrics, read, invalidate, cache, config, plugins and all");
				ok = false;
				continue;
			}
			scopes.add(scope);
		}
		if (ok && scopes.isEmpty())
		{
			errors.add("line " + number + ": a key needs one scope at least");
			ok = false;
		}
		return ok ? scopes : null;
	}

	private static byte[] hash(String value, String field, int number, List<String> errors) {
		if (null == value || !HASH.matcher(value).matches())
		{
			errors.add("line " + number + ": " + field + " must be sha256: and 64 hex digits - the SHA-256 of the"
					+ " secret, never the secret");
			return null;
		}
		return HexFormat.of().parseHex(value.substring("sha256:".length()).toLowerCase(java.util.Locale.ROOT));
	}

	private static LocalDate date(String value, String field, int number, List<String> errors) {
		try {
			if (null != value)
				return LocalDate.parse(value);
		} catch (DateTimeParseException e) {
			// below
		}
		errors.add("line " + number + ": " + field + " must be a date, yyyy-mm-dd");
		return null;
	}
}
