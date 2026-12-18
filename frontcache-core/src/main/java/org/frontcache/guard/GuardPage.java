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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;

import org.frontcache.FCConfig;
import org.frontcache.core.FCHeaders;
import org.frontcache.core.RequestContext;

/**
 * A block page of the operator's own (2.17.0, ideas O9): {@code reject:<status> @pages/<file>} answers a person's refused
 * request with {@code conf/pages/<file>} instead of {@code "<status> Rejected"}, carrying the request id every log line
 * of the request starts with - so "show this code to support" becomes a ticket that can be answered.
 *
 * <p>Silent when broken, and decided so:
 * <ul>
 * <li><b>Read at load, never per request</b> ({@link #load}): split once into literal segments and placeholders; a
 * request renders by concatenation. An edited page is served after the next rule reload.</li>
 * <li><b>A page that cannot be read never drops its rule</b> - the rule refuses as written and answers in its text body
 * ({@link #render} returns null), with an ERROR at load. Dropping the line would turn "the page is missing" into "the
 * block is gone".</li>
 * <li><b>A person's request only</b> ({@link #isServedTo}): a top-level request, not {@code HEAD}, and for an HTML page
 * one whose {@code Accept} names {@code text/html}. An include would get a document inside a fragment, and code reading
 * a status gets nothing from a page but bytes - which, during a flood, go to the attacker.</li>
 * <li><b>Every value is escaped for the page's type, and the request id is printed only in a safe shape</b>
 * ({@link #SAFE_REQUEST_ID}): the id arrives from a client too. No rule name and no client address are offered.</li>
 * </ul>
 */
public final class GuardPage {

	/** The directory under {@code conf/}, with its slash: {@code @pages/blocked.html}. */
	public static final String DIRECTORY = "pages/";

	/** The largest page, in bytes. A refusal is often a flood, and the page goes to whoever is refused. */
	public static final int MAX_BYTES = 32 * 1024;

	/** What a request id must look like to be printed - every id a node makes does. */
	static final Pattern SAFE_REQUEST_ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");

	/** A {@code ${name}} in a page - known or not. */
	private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([a-z][a-z0-9_-]{0,31})\\}");

	/**
	 * An asset a browser fetches on its own - {@code src=}, a {@code <link href=}, a CSS {@code url(...)} - that is
	 * site-relative: the refused client's next request, which the same rule refuses.
	 */
	private static final Pattern SITE_RELATIVE_ASSET = Pattern.compile(
			"(?i)(?:\\bsrc\\s*=\\s*|<link\\b[^>]*?\\bhref\\s*=\\s*|url\\(\\s*)[\"']?(?!data:|https?:|//|#|\"|'|\\))([^\"'\\s>)]+)");

	/** The page's type, from its extension. */
	public enum Kind {
		HTML("text/html; charset=UTF-8"),
		TEXT("text/plain; charset=UTF-8"),
		JSON("application/json; charset=UTF-8");

		private final String contentType;

		Kind(String contentType) {
			this.contentType = contentType;
		}

		public String contentType() {
			return contentType;
		}
	}

	/** The values a page may carry. */
	enum Placeholder {
		REQUEST_ID("request-id"),
		TIME("time"),
		STATUS("status"),
		RETRY_AFTER("retry-after"),
		NODE("node");

		private final String name;

		Placeholder(String name) {
			this.name = name;
		}

		static Placeholder of(String name) {
			for (Placeholder placeholder : values())
				if (placeholder.name.equals(name))
					return placeholder;
			return null;
		}

		@Override
		public String toString() {
			return name;
		}
	}

	private final String name;   // pages/<file>, as written after the '@'
	private final Kind kind;

	// set by load(); a page is read once per rule load, and the reference is swapped whole
	private volatile Loaded loaded;

	private static final class Loaded {
		final List<Object> segments;    // String or Placeholder; null when the page could not be read
		final String problem;           // why it could not be read; null when it was
		final int bytes;
		final Set<Placeholder> used;
		final List<String> warnings;

		Loaded(List<Object> segments, String problem, int bytes, Set<Placeholder> used, List<String> warnings) {
			this.segments = segments;
			this.problem = problem;
			this.bytes = bytes;
			this.used = used;
			this.warnings = warnings;
		}
	}

	private GuardPage(String name, Kind kind) {
		this.name = name;
		this.kind = kind;
	}

	/**
	 * A page named by a rule, not yet read - what the parser builds, so a file parsed to be validated (the console, the
	 * portal) reads nothing it is not asked to.
	 *
	 * @param name what follows the {@code @}: {@code pages/<file>.html|.htm|.txt|.json}, a plain path under {@code conf/}
	 * @throws GuardConfigException for anything else
	 */
	public static GuardPage reference(String name)
	{
		if (null == name || !name.startsWith(DIRECTORY) || DIRECTORY.length() == name.length())
			throw new GuardConfigException("'@" + name + "' - a page is @" + DIRECTORY + "<file>, a file under conf/"
					+ DIRECTORY + "; a text body cannot start with '@'");
		if (name.startsWith("/") || -1 < name.indexOf("..") || -1 < name.indexOf(':') || -1 < name.indexOf('\\')
				|| -1 < name.indexOf("//") || Character.isWhitespace(name.charAt(name.length() - 1)) || -1 < name.indexOf(' '))
			throw new GuardConfigException("'@" + name + "' must be a plain path under FRONTCACHE_HOME/conf/" + DIRECTORY);

		Kind kind = kindOf(name);
		if (null == kind)
			throw new GuardConfigException("'@" + name + "' - a page is .html, .htm, .txt or .json; the extension decides"
					+ " the content type");
		return new GuardPage(name, kind);
	}

	private static Kind kindOf(String name)
	{
		String lower = name.toLowerCase(Locale.ROOT);
		if (lower.endsWith(".html") || lower.endsWith(".htm"))
			return Kind.HTML;
		if (lower.endsWith(".txt"))
			return Kind.TEXT;
		if (lower.endsWith(".json"))
			return Kind.JSON;
		return null;
	}

	/** @return {@code pages/<file>}, as the rule names it after the {@code @} */
	public String getName() {
		return name;
	}

	public Kind getKind() {
		return kind;
	}

	/**
	 * Reads the page from {@code conf/}: at most {@link #MAX_BYTES}, UTF-8, not empty. A page that cannot be read keeps
	 * the reason ({@link #getProblem}) and renders nothing - its rule answers in text.
	 *
	 * @return this page
	 */
	public GuardPage load()
	{
		byte[] bytes;
		InputStream is;
		try {
			is = FCConfig.getConfigInputStream(name);
		} catch (Throwable e) {
			is = null; // FCConfig signals "absent" by throwing
		}
		if (null == is)
			return failed("conf/" + name + " is missing");

		try (InputStream in = is) {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			byte[] buffer = new byte[8192];
			int read;
			while (-1 != (read = in.read(buffer)))
			{
				out.write(buffer, 0, read);
				if (MAX_BYTES < out.size())
					return failed("conf/" + name + " is over " + (MAX_BYTES / 1024) + " KiB");
			}
			bytes = out.toByteArray();
		} catch (IOException e) {
			return failed("conf/" + name + " cannot be read: " + e.getClass().getSimpleName());
		}

		return read(bytes);
	}

	/**
	 * A page given as its content - what a validator with no node holds (the portal's form): the checks {@link #load}
	 * makes of the file, on the content's UTF-8 bytes, and the same split and warnings.
	 *
	 * @param name    {@code pages/<file>}, as {@link #reference} takes it
	 * @param content the page as it will be written to {@code conf/<name>}
	 * @throws GuardConfigException for a name {@link #reference} refuses
	 */
	public static GuardPage of(String name, String content)
	{
		GuardPage page = reference(name);
		if (null == content)
			return page.failed("conf/" + name + " is empty");
		byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
		if (MAX_BYTES < bytes.length)
			return page.failed("conf/" + name + " is over " + (MAX_BYTES / 1024) + " KiB");
		return page.read(bytes);
	}

	private GuardPage read(byte[] bytes)
	{
		String text;
		try {
			text = StandardCharsets.UTF_8.newDecoder()
					.onMalformedInput(CodingErrorAction.REPORT)
					.onUnmappableCharacter(CodingErrorAction.REPORT)
					.decode(ByteBuffer.wrap(bytes)).toString();
		} catch (CharacterCodingException e) {
			return failed("conf/" + name + " is not UTF-8");
		}
		if (text.startsWith("\uFEFF"))
			text = text.substring(1);
		if (0 == text.trim().length())
			return failed("conf/" + name + " is empty");

		parse(text, bytes.length);
		return this;
	}

	private GuardPage failed(String problem)
	{
		this.loaded = new Loaded(null, problem, 0, Collections.<Placeholder>emptySet(), Collections.<String>emptyList());
		return this;
	}

	/** Splits the page into literals and placeholders - once, at load. */
	void parse(String text, int byteCount)
	{
		List<Object> segments = new ArrayList<Object>();
		Set<Placeholder> used = new LinkedHashSet<Placeholder>();
		Set<String> unknown = new LinkedHashSet<String>();

		Matcher m = PLACEHOLDER.matcher(text);
		int from = 0;
		StringBuilder literal = new StringBuilder();
		while (m.find())
		{
			Placeholder placeholder = Placeholder.of(m.group(1));
			if (null == placeholder)
			{
				// left as written - an inline script's template literal looks the same - and named at load
				unknown.add(m.group());
				continue;
			}
			literal.append(text, from, m.start());
			if (0 < literal.length())
				segments.add(literal.toString());
			literal.setLength(0);
			segments.add(placeholder);
			used.add(placeholder);
			from = m.end();
		}
		literal.append(text, from, text.length());
		if (0 < literal.length())
			segments.add(literal.toString());

		List<String> warnings = new ArrayList<String>();
		if (!unknown.isEmpty())
			warnings.add("conf/" + name + " has " + String.join(", ", unknown) + " - not a placeholder, left as written;"
					+ " the placeholders are ${request-id}, ${time}, ${status}, ${retry-after} and ${node}");
		if (Kind.HTML == kind)
		{
			Matcher asset = SITE_RELATIVE_ASSET.matcher(text);
			if (asset.find())
				warnings.add("conf/" + name + " loads '" + asset.group(1) + "' from the site - the refused client's request"
						+ " for it is refused too; inline the CSS and images (data: URLs)");
		}

		this.loaded = new Loaded(Collections.unmodifiableList(segments), null, byteCount,
				Collections.unmodifiableSet(used), Collections.unmodifiableList(warnings));
	}

	/** @return true once the page was read, whatever the outcome */
	public boolean isLoaded() {
		return null != loaded;
	}

	/** @return why the page cannot be served - null when it was read, or was never asked to be */
	public String getProblem() {
		Loaded now = loaded;
		return (null != now) ? now.problem : null;
	}

	/** @return what the load found worth saying: placeholders it does not know, an asset the page fetches from the site */
	public List<String> getWarnings() {
		Loaded now = loaded;
		return (null != now) ? now.warnings : Collections.<String>emptyList();
	}

	/** @return the load's one INFO line: size and placeholders - which version of the page is live */
	public String describeLoaded() {
		Loaded now = loaded;
		if (null == now || null != now.problem)
			return "conf/" + name + " not served";
		StringBuilder sb = new StringBuilder("conf/").append(name).append(": ").append(now.bytes).append(" bytes, ");
		if (now.used.isEmpty())
			return sb.append("no placeholders").toString();
		sb.append("placeholders ");
		boolean first = true;
		for (Placeholder placeholder : now.used)
		{
			sb.append(first ? "" : ", ").append(placeholder);
			first = false;
		}
		return sb.toString();
	}

	/**
	 * @return true when this request is answered with the page: a top-level request - an include is a fragment of a page
	 *         another rule decided - that is not {@code HEAD}, and, for an HTML page, one whose {@code Accept} names
	 *         {@code text/html} (a browser's navigation)
	 */
	public boolean isServedTo(RequestContext context)
	{
		if (null == context || !FCHeaders.COMPONENT_TOPLEVEL.equals(context.getRequestType()))
			return false;
		HttpServletRequest request = context.getRequest();
		if (null == request)
			return false;
		try {
			if ("HEAD".equalsIgnoreCase(request.getMethod()))
				return false;
			if (Kind.HTML != kind)
				return true;
			String accept = request.getHeader("Accept");
			return null != accept && -1 < accept.toLowerCase(Locale.ROOT).indexOf("text/html");
		} catch (Exception e) {
			return false; // a recycled request - answered in text
		}
	}

	/**
	 * @param status the status the answer carries
	 * @return the page for this request, its values escaped - or null when the page is not read, or is not this
	 *         request's ({@link #isServedTo}): the rule then answers in its text body
	 */
	public String render(RequestContext context, int status)
	{
		Loaded now = loaded;
		if (null == now || null == now.segments || !isServedTo(context))
			return null;
		return renderSegments(now.segments, context, status, Instant.now());
	}

	String renderSegments(List<Object> segments, RequestContext context, int status, Instant now)
	{
		StringBuilder sb = new StringBuilder(4096);
		for (Object segment : segments)
		{
			if (segment instanceof String)
				sb.append((String) segment);
			else
				sb.append(escape(value((Placeholder) segment, context, status, now)));
		}
		return sb.toString();
	}

	/** For tests: renders the loaded page for any request, as {@link #render} does for one it serves. */
	String renderLoaded(RequestContext context, int status, Instant now)
	{
		Loaded current = loaded;
		return (null == current || null == current.segments) ? null : renderSegments(current.segments, context, status, now);
	}

	private static String value(Placeholder placeholder, RequestContext context, int status, Instant now)
	{
		switch (placeholder)
		{
		case REQUEST_ID:
			String id = context.getRequestId();
			return (null != id && SAFE_REQUEST_ID.matcher(id).matches()) ? id : "";
		case TIME:
			return now.truncatedTo(ChronoUnit.SECONDS).toString();
		case STATUS:
			return Integer.toString(status);
		case RETRY_AFTER:
			int seconds = context.getGuardRetryAfterSeconds();
			return (0 < seconds) ? Integer.toString(seconds) : "";
		case NODE:
			String node = context.getFrontCacheId();
			return (null != node) ? node : "";
		default:
			return "";
		}
	}

	String escape(String value)
	{
		switch (kind)
		{
		case HTML:
			return escapeHtml(value);
		case JSON:
			return escapeJson(value);
		default:
			return value;
		}
	}

	static String escapeHtml(String value)
	{
		StringBuilder sb = new StringBuilder(value.length() + 16);
		for (int i = 0; i < value.length(); i++)
		{
			char c = value.charAt(i);
			switch (c)
			{
			case '&': sb.append("&amp;"); break;
			case '<': sb.append("&lt;"); break;
			case '>': sb.append("&gt;"); break;
			case '"': sb.append("&quot;"); break;
			case '\'': sb.append("&#39;"); break;
			default: sb.append(c);
			}
		}
		return sb.toString();
	}

	/** The inside of a JSON string - the page writes the quotes. */
	static String escapeJson(String value)
	{
		StringBuilder sb = new StringBuilder(value.length() + 16);
		for (int i = 0; i < value.length(); i++)
		{
			char c = value.charAt(i);
			switch (c)
			{
			case '"': sb.append("\\\""); break;
			case '\\': sb.append("\\\\"); break;
			case '<': sb.append("\\u003c"); break; // never "</script>" when a page inlines its JSON
			default:
				if (0x20 > c || 0x2028 == c || 0x2029 == c)
					sb.append(String.format("\\u%04x", (int) c));
				else
					sb.append(c);
			}
		}
		return sb.toString();
	}

	/** {@code @pages/<file>} - as the rule writes it. */
	@Override
	public String toString() {
		return "@" + name;
	}
}
