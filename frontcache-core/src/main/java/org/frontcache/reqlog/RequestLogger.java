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
package org.frontcache.reqlog;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

import jakarta.servlet.http.HttpServletRequest;

import org.frontcache.core.FCHeaders;
import org.frontcache.core.RequestContext;
import org.frontcache.plugin.host.CoreEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 *  Log requests to file (slf4j) for statistics and further analysis
 *
 * 	REQUEST LOGGING FORMAT
 *  1 - true
 *  0 - false
 *
 *  cacheable_flag - true/1 if request is run through FrontCache engine (e.g. GET method, text data). false/0 - otherwise (request forwarded to origin)
 *  dynamic_flag{1|0} - true if origin has been requested. false/0 - otherwise (it's cacheable & cached).
 *
 *	log-timestamp request-id    domain   http-method   is-fallback-error{success|error}   request-type {toplevel|include|include-async}   is-cacheable{cacheable|direct}   is-cached{dynamic|from-cache|dynamic-soft|plugin:<id>|rejected|redirected|challenged}     runtime-millis    datalength-bytes   url   client-IP    frontcache-ID    client-type{bot|guest}    client-type-rule    user-agent    visitor-type    guard    tls-fingerprint
 *
 *  EXAMPLE
 *  2016-06-03T15:06:35,092-0600 1649b11f-8acf-4718-8e0b-abdcf7356212 example.com GET success toplevel cacheable from-cache 0 50874 "http://myfc.example.com:8080/en/coin_definition-1_Thaler-Silver-Kingdom_of_Prussia_(1701_1918)-c_sK.GJAIx4AAAEvnTTi7NnT.htm" 0:0:0:0:0:0:0:1 front-cache-local-1 guest
 *  2016-06-03T15:06:35,100-0600 1649b11f-8acf-4718-8e0b-abdcf7356212 example.com GET success include cacheable from-cache 0 1581 "http://myfc.example.com:8080/fc/include-footer.htm?locale=en" 127.0.0.1 front-cache-local-1 guest
 *  2016-06-03T15:06:35,105-0600 1649b11f-8acf-4718-8e0b-abdcf7356212 example.com GET success include-async cacheable from-cache 0 1411 "http://myfc.example.com:8080/fc/external-ads.htm?locale=" 127.0.0.1 front-cache-local-1 guest
 *  2016-06-03T15:06:35,558-0600 e67a3f57-07f1-4fdb-91e1-e33313ba4185 example.com GET success toplevel direct dynamic 5 -1 "http://myfc.example.com:8080/follower?eid=c_sK.GJAIx4AAAEvnTTi7NnT&activity=COIN_GROUP_UPDATE&cmd=check" 0:0:0:0:0:0:0:1 front-cache-local-1 guest
 *  2016-06-03T15:06:35,565-0600 66223049-3269-4de2-8d0e-a467b83a8390 example.com GET success toplevel cacheable dynamic 12 1676 "http://myfc.example.com:8080/fc/include-header.htm?view=desktop&locale=en" 0:0:0:0:0:0:0:1 front-cache-local-1 guest
 *  2016-06-03T15:06:35,578-0600 cac3e17f-2084-4f18-b4f7-cb7ae6ee8a37 example.com GET success toplevel direct dynamic 2 -1 "http://myfc.example.com:8080/uinfo" 0:0:0:0:0:0:0:1 front-cache-local-1 guest
 *  2016-06-03T15:06:35,741-0600 55ba8287-cedd-43b6-ae47-357292664cb3 example.com GET success toplevel cacheable dynamic 4 9662 "http://myfc.example.com:8080/favicon.ico" 0:0:0:0:0:0:0:1 front-cache-local-1 bot
 *
 *  The examples above predate the user-agent and client-type-rule columns (and the quotes around the
 *  client IP); a current line ends with the client type, the conf/bots.conf rule that decided it, and
 *  the evidence:
 *
 *  2026-09-21T09:14:02,118-0600 55ba8287-cedd-43b6-ae47-357292664cb3 example.com GET success toplevel cacheable from-cache 0 50874 "https://www.example.com/index.htm" "203.0.113.7" front-cache-local-1 bot "bingbot" "Mozilla/5.0 (compatible; bingbot/2.0; +http://www.bing.com/bingbot.htm)" "bot-whitelisted"
 *
 *  <b>client-type-rule was INSERTED, not appended</b>, and it is the only column ever to have been:
 *  it is unreadable apart from the client type it explains, so the two are kept side by side and the
 *  user-agent column moved right by one in 2.10.0. Every column before the client type is where it
 *  always was, and an ELK pipeline reading from the left keeps working - but the request log is
 *  parsed by position outside this jar (2.7.0 pins the layout), so a NEXT column goes on the END
 *  unless there is as strong a reason as this one.
 *
 *  <b>visitor-type</b> (2.13.0) is such a next column: the leaf of the client type when bots.conf declares visitor
 *  types ({@code @type bot-whitelisted like bot}), the client type itself otherwise. The client-type column keeps
 *  the root, so a dashboard splitting on bot / guest stays right. It is the last token of every line - on the
 *  failed-requests log too, after the reason and the status (see {@link #appendVisitorType}).
 *
 *  <b>guard</b> (2.14.0) is the next: what the guard rules did with the request - each matching rule as
 *  {@code <rule>:<disposition>}, comma separated, {@code -} when none matched - so {@code grep presence-gate} finds the
 *  requests a dry-run rule would act on, beside how they were served. It is the last token of every line of THIS log
 *  only (see {@link #appendGuard}); the failed-requests log keeps the visitor type last, its guard lines naming the
 *  rule as their reason already. A request a guard rule answered (rejected / redirected / challenged) has a line here
 *  too since 2.14.0 - the disposition in is-cached, runtime 0 (as of 2.15.0 the time a {@code delay:} rule held the
 *  answer), length -1 - written by {@link #logGuardedRequest}:
 *
 *  2026-12-02T09:14:02,118-0600 8e1c… www.example.com GET error toplevel direct rejected 0 -1 "www.example.com/en/coins.htm" "203.0.113.7" front-cache-local-1 guest "default" "Mozilla/5.0 …" "guest" "listed:rejected"
 *
 *  A request a {@code delay:<d>} rule held and then served (2.15.0, the slow lane) has one line, as any served request,
 *  with the hold in its runtime - what its client waited - and {@code <rule>:delayed} in the guard column.
 *
 *  <b>tls-fingerprint</b> (2.16.0) is appended last of all, on both logs: the visitor's JA4 as the node resolved it
 *  ({@code RequestContext.getTlsFingerprint()} - from a trusted proxy, shaped like a JA4), or {@code -}. After the
 *  guard column on this log, after the visitor type on the failed-requests log (see {@link #appendTlsFingerprint}).
 *  Never a value the node dropped (an untrusted peer's, a malformed one), and never on an include logged under its
 *  page's context. Never in the trace header.
 *
 */
public class RequestLogger {

	private final static String SEPARATOR = " ";

	/**
	 * Timestamp of a log line, e.g. {@code 2016-06-03T15:06:35,092-0600}.
	 *
	 * This was one shared {@code SimpleDateFormat}, which is <b>not thread safe</b> - and this is the
	 * most concurrent logger in the product: every Jetty request thread, every include-processor worker
	 * and every soft-invalidation thread formats through it at once, with no synchronization. The
	 * documented failure modes are silently wrong timestamps and intermittent
	 * ArrayIndexOutOfBoundsException / NumberFormatException out of Calendar - in a field an ELK
	 * pipeline parses.
	 *
	 * {@link DateTimeFormatter} is immutable and thread safe, and formats without building a Calendar.
	 * The pattern is unchanged and the output is byte-identical to what SimpleDateFormat produced -
	 * {@code RequestLoggerTimestampTest} pins that, because the log format is a consumed contract.
	 */
	private static final DateTimeFormatter LOG_TIME_FORMAT =
			DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss,SSSZ").withZone(ZoneId.systemDefault());

	/** package-private for RequestLoggerTimestampTest */
	static String formatLogTime(Instant instant) {
		return LOG_TIME_FORMAT.format(instant);
	}

	private static Logger logger = LoggerFactory.getLogger(RequestLogger.class);

	// dedicated logger for non-successful requests: guard-rule actions (reject / redirect / dry-run)
	// and fallbacks (short-circuited / timeout / rejected / failure). Routed to its own file
	// via logback (frontcache-failed-requests.log).
	private static Logger failedRequestLogger = LoggerFactory.getLogger("frontcache.failed-requests");

	private RequestLogger() {
	}

	/**
	 * Logs a request a guard rule acted on before it touched cache or origin - rejected (e.g. a 400
	 * for a malformed query), redirected (e.g. a scanner hitting the node by IP), or matched by a
	 * dry-run rule that only observed it. Written to the dedicated failed-requests log with the GUARD
	 * rule name as the reason and the sent HTTP status as the last two columns - NOT to error.log, so
	 * a high-volume bad-crawler flood stays filterable without drowning real errors. (A second rule name
	 * sits earlier in the line, beside the client type - the bots.conf one behind it; see
	 * {@link #clientTypeRule}. A guard rule matching on {@code client-type:} is exactly where that
	 * matters.)
	 *
	 * The trailing status column is written for guard actions only; the fallback lines that
	 * {@link #logRequest} adds to the same file end at the reason (the response there is a normal
	 * - usually 200 - fallback response, whose status this logger does not read: includes are
	 * logged off the request thread, where HttpServletResponse is not safe to touch).
	 *
	 * @param url         request URL (host + URI + query)
	 * @param reason      guard rule name, e.g. "bad-request" / "ip-access"
	 * @param status      HTTP status sent to the client (0 for dry-run, where nothing was sent)
	 * @param disposition what happened: "rejected" | "redirected" | "challenged" | "dry-run" - written to the
	 *                    is_cached column, which is what the ELK pipeline buckets on
	 * @param toRequestLog true when the guard ANSWERED the request (2.14.0): the request has no other line, so the
	 *                    request log gets one too - the same head, then the visitor type and the guard column (no
	 *                    reason, no status). False for a dry-run match: that request carries on, and its own line
	 *                    names the rule. No {@code request.completed} event either way - the request produced
	 *                    {@code guard.matched}, and an alerts rule on requests must not start counting refusals.
	 */
	public static void logGuardedRequest(String url, String reason, int status, String disposition, boolean toRequestLog,
			RequestContext context)
	{
		logGuardedRequest(url, reason, status, disposition, toRequestLog, context, 0);
	}

	/**
	 * @param runtimeMillis the runtime column (2.15.0): how long the answer was held ({@code delay:<d> => ...}), 0 for
	 *                      one answered at once; on a dry-run line, the hold the rule WOULD have applied - what
	 *                      enforcing it would cost, seen before it is switched on
	 */
	public static void logGuardedRequest(String url, String reason, int status, String disposition, boolean toRequestLog,
			RequestContext context, long runtimeMillis)
	{
		HttpServletRequest request = context.getRequest();
		String userAgent = header(request, "User-Agent");

		StringBuilder sb = new StringBuilder();
		sb.append(formatLogTime(Instant.now()))
			.append(SEPARATOR).append(context.getRequestId())
			.append(SEPARATOR).append(context.getDomain())
			.append(SEPARATOR).append((null != request) ? request.getMethod() : "-")
			.append(SEPARATOR).append("error")
			.append(SEPARATOR).append(context.getRequestType())
			.append(SEPARATOR).append("direct")
			.append(SEPARATOR).append(disposition)
			.append(SEPARATOR).append(runtimeMillis)
			.append(SEPARATOR).append(-1)  // lengthBytes
			.append(SEPARATOR).append("\"").append(url).append("\"")
			.append(SEPARATOR).append("\"").append(context.getClientIP()).append("\"")
			.append(SEPARATOR).append(context.getFrontCacheId())
			.append(SEPARATOR).append(context.getClientType())
			.append(SEPARATOR).append("\"").append(clientTypeRule(context)).append("\"")
			.append(SEPARATOR).append("\"").append(userAgent).append("\"");

		int beforeReason = sb.length();
		sb.append(SEPARATOR).append("\"").append(reason).append("\"")
			.append(SEPARATOR).append(status);
		appendVisitorType(sb, context);
		appendTlsFingerprint(sb, context);
		failedRequestLogger.trace(sb.toString());

		if (toRequestLog)
		{
			sb.setLength(beforeReason);
			appendVisitorType(sb, context);
			appendGuard(sb, context);
			appendTlsFingerprint(sb, context);
			logger.trace(sb.toString());
		}
		return;
	}

	/**
	 * A header off a request that may no longer exist.
	 *
	 * An include is logged from whichever thread resolved it, and an ASYNC include is resolved
	 * fire-and-forget after the top-level response has completed - by which time the container has
	 * recycled the servlet request and reading it throws
	 * {@code NullPointerException: ... ServletApiRequest.getRequest() is null} rather than returning
	 * null. That escaped as a Throwable out of the include, which then resolved a fallback for a
	 * fragment it had already successfully fetched. The same hazard {@code FCUtils.getClientIP}
	 * documents, in the same place, for the same reason: a log field is best-effort and must never
	 * fail the request it describes.
	 */
	private static String header(HttpServletRequest request, String name) {

		if (null == request)
			return null;

		try {
			return request.getHeader(name);
		} catch (Exception e) {
			return null;
		}
	}

	/** The method of a request that may no longer exist - {@code "-"}, as {@link #logGuardedRequest} writes it. */
	private static String method(HttpServletRequest request) {

		if (null == request)
			return "-";

		try {
			return request.getMethod();
		} catch (Exception e) {
			return "-";
		}
	}

	/**
	 * The conf/bots.conf rule that decided this request's client type - the {@code bingbot} behind a
	 * {@code bot}, which is what makes the client-type column actionable: it names the line to edit.
	 *
	 * Only the DECIDING rule is named, so a {@code sort | uniq -c} over this column is the console's
	 * Visitor Types Hits column, from the other side. Three of the values are not rule names from the
	 * file: the built-in {@code no-user-agent} / {@code default}, and {@code propagated} - an include
	 * whose client type was adopted from a trusted peer, where THIS node ran no rule at all.
	 *
	 * <b>Written quoted</b>, because a bare-keyword line's rule name is the keyword itself and a
	 * keyword may contain a space ({@code Yahoo! Slurp} is in the shipped file). Unquoted, exactly the
	 * lines worth reading would be the ones whose column count changed.
	 *
	 * Written <b>immediately after the client type</b>, which is the one thing in this format that was
	 * inserted rather than appended - {@code bot "bingbot"} is one fact and reads as one, and a
	 * consumer that has to skip a user-agent to pair them will eventually pair them wrong.
	 *
	 * @return the rule name, or {@code "-"} for a context the engine never stamped (a hand-built one;
	 *         every served request is classified in FrontCacheEngine.init)
	 */
	private static String clientTypeRule(RequestContext context) {

		String rule = context.getClientTypeRule();

		return (null != rule && 0 < rule.length()) ? rule : "-";
	}

	/**
	 * The visitor type - the leaf ({@code customer}) of the root the client-type column keeps logging, the same value
	 * when bots.conf declares no type - after the user-agent of every line that has a client-type column: the request
	 * line, the plugin-served line, the guard line, the fallback lines and the trace header. It is the LAST token of
	 * each of them except on the request log, where the guard column follows it (2.14.0, {@link #appendGuard}). Appended, never inserted
	 * (the 2.7.0 contract): on the failed-requests log the columns after the user-agent differ by line kind - a guard
	 * line ends {@code "<reason>" <status>}, a fallback line {@code "<reason>"}, a failed plugin-served line
	 * {@code "plugin:<id>" <status>} - so it goes after whatever a line's trailing columns are, and a consumer reading
	 * those by position keeps reading them. Quoted, like the user-agent.
	 */
	private static void appendVisitorType(StringBuilder sb, RequestContext context) {

		String visitorType = context.getVisitorType();
		sb.append(SEPARATOR).append("\"").append((null != visitorType) ? visitorType : "-").append("\"");
	}

	/**
	 * The guard column - {@link RequestContext#getGuardSummary}, {@code -} when no rule matched or the guard did not
	 * run - as the LAST token of every line of the request log: the request line, the plugin-served line and the
	 * guard line {@link #logGuardedRequest} writes there. Appended after the visitor type (the 2.7.0 contract), and
	 * on the request log only: the failed-requests copies end at the visitor type, as a consumer of that file reads
	 * them, and its guard lines name the rule as their reason already. Never in the trace header - any client can
	 * ask for that one, and the names of the rules that matched would let it tune its requests until a dry-run rule
	 * stops matching, before it is ever enforced. Quoted; the names in it are {@code GuardRule.getLogName()}, which
	 * hold no quote, comma or space.
	 */
	/**
	 * The slow lane's hold of the request this line is for (2.15.0, {@code delay:<d>} alone): a served request's runtime
	 * is what its client waited, hold included. Only the top-level request's own line - an include logged on a copy of
	 * its page's context carries none ({@code RequestContext.forInclude}).
	 */
	private static long heldMillis(RequestContext context) {
		return FCHeaders.COMPONENT_TOPLEVEL.equals(context.getRequestType()) ? context.getGuardHeldMillis() : 0;
	}

	private static void appendGuard(StringBuilder sb, RequestContext context) {

		String guard = context.getGuardSummary();
		sb.append(SEPARATOR).append("\"").append((null != guard) ? guard : "-").append("\"");
	}

	/**
	 * The tls-fingerprint column (2.16.0) - the visitor's JA4 as the node resolved it, {@code -} when it has none - as
	 * the LAST token of every line of both logs: after the guard column here, after the visitor type on the
	 * failed-requests log. Appended, never inserted (the 2.7.0 contract). Only a {@code PRESENT} value is ever written
	 * ({@link RequestContext#getTlsFingerprint}): a header from an untrusted peer or a malformed one was dropped before
	 * anything read it. Quoted, like the columns before it; a JA4 holds no quote or space. Not in the trace header.
	 */
	private static void appendTlsFingerprint(StringBuilder sb, RequestContext context) {

		String fingerprint = context.getTlsFingerprint();
		sb.append(SEPARATOR).append("\"").append((null != fingerprint) ? fingerprint : "-").append("\"");
	}

	/**
	 *
	 * @param url - request URL
	 * @param isCacheable - true if request is run through FrontCache engine (e.g. GET method, text data). false - otherwise (request forwarded to origin)
	 * @param isCached - true if origin has been cached. false/0 - otherwise (origin is called).
	 * @param runtimeMillis - runtime is milliseconds
	 * @param lengthBytes - content length in bytes.
	 */
	public static void logRequest(String url, boolean isCacheable, boolean isCached, long runtimeMillis, long lengthBytes, RequestContext context) {

		runtimeMillis += heldMillis(context);
		StringBuilder sb4file = new StringBuilder();
        HttpServletRequest request = context.getRequest();
        boolean isFallbackError = context.isFallbackUsed();
        String userAgent = header(request, "User-Agent");

        String requestTypeDynamicCachedSoft = (isCached) ? "from-cache" : "dynamic";
        if (!isCached && "true".equals(header(request, FCHeaders.X_FRONTCACHE_SOFT_REFRESH)))
        	requestTypeDynamicCachedSoft = "dynamic-soft";

		sb4file.append(formatLogTime(Instant.now()))
		.append(SEPARATOR).append(context.getRequestId())
		.append(SEPARATOR).append(context.getDomain())
		.append(SEPARATOR).append(method(request))
		.append(SEPARATOR).append((isFallbackError) ? "error" : "success")
		.append(SEPARATOR).append(context.getRequestType()) // toplevel | include | include-async
		.append(SEPARATOR).append((isCacheable) ? "cacheable" : "direct")
		.append(SEPARATOR).append(requestTypeDynamicCachedSoft)
		.append(SEPARATOR).append(runtimeMillis)
		.append(SEPARATOR).append(lengthBytes)
		.append(SEPARATOR).append("\"").append(url).append("\"")
		.append(SEPARATOR).append("\"").append(context.getClientIP()).append("\"")
		.append(SEPARATOR).append(context.getFrontCacheId())
		.append(SEPARATOR).append(context.getClientType())
		.append(SEPARATOR).append("\"").append(clientTypeRule(context)).append("\"")
		.append(SEPARATOR).append("\"").append(userAgent).append("\"");

		// the request line ends with the visitor type and the guard column; the failed-requests copy below reuses the
		// line WITHOUT them, appends its reason, and then its own visitor type - the last token of every line there
		int beforeVisitorType = sb4file.length();
		appendVisitorType(sb4file, context);
		appendGuard(sb4file, context);
		appendTlsFingerprint(sb4file, context);
		logger.trace(sb4file.toString());

		// the same line, as an event for a plugin that observes requests (sampled; top-level requests only)
		CoreEvents.requestCompleted(context, isCacheable, requestTypeDynamicCachedSoft, runtimeMillis, lengthBytes);

		// also write non-successful requests to the dedicated failed-requests log, with the
		// failure category appended as the last column for easy filtering. No HTTP-status column
		// here - see logGuardedRequest(), which writes one for guard actions only.
		if (isFallbackError)
		{
			sb4file.setLength(beforeVisitorType);
			sb4file.append(SEPARATOR).append("\"").append(context.getFallbackReason()).append("\"");
			appendVisitorType(sb4file, context);
			appendTlsFingerprint(sb4file, context);
			failedRequestLogger.trace(sb4file.toString());
		}

		return;
	}

	/**
	 * Logs a request the node answered without cache or origin, under {@code /fc-x/} - a plugin's own path (E2).
	 * The request log's line, with {@code direct} and the answerer in the is-cached column: {@code plugin:<id>}, or
	 * {@code plugin:none} when no started plugin owns the path. Its status goes on the failed-requests log as well
	 * when the plugin failed or was refused (5xx, 413), with the answerer as the reason.
	 *
	 * @param answeredBy {@code plugin:<id>} or {@code plugin:none}
	 */
	public static void logServedRequest(String url, String answeredBy, int status, long runtimeMillis, long lengthBytes,
			RequestContext context) {

		runtimeMillis += heldMillis(context);
		HttpServletRequest request = context.getRequest();
		StringBuilder sb = new StringBuilder();
		sb.append(formatLogTime(Instant.now()))
			.append(SEPARATOR).append(context.getRequestId())
			.append(SEPARATOR).append(context.getDomain())
			.append(SEPARATOR).append(method(request))
			.append(SEPARATOR).append((500 <= status || 413 == status) ? "error" : "success")
			.append(SEPARATOR).append(context.getRequestType())
			.append(SEPARATOR).append("direct")
			.append(SEPARATOR).append(answeredBy)
			.append(SEPARATOR).append(runtimeMillis)
			.append(SEPARATOR).append(lengthBytes)
			.append(SEPARATOR).append("\"").append(url).append("\"")
			.append(SEPARATOR).append("\"").append(context.getClientIP()).append("\"")
			.append(SEPARATOR).append(context.getFrontCacheId())
			.append(SEPARATOR).append(context.getClientType())
			.append(SEPARATOR).append("\"").append(clientTypeRule(context)).append("\"")
			.append(SEPARATOR).append("\"").append(header(request, "User-Agent")).append("\"");

		int beforeVisitorType = sb.length();
		appendVisitorType(sb, context);
		appendGuard(sb, context);
		appendTlsFingerprint(sb, context);
		logger.trace(sb.toString());

		CoreEvents.requestCompleted(context, false, answeredBy, runtimeMillis, lengthBytes);

		if (500 <= status || 413 == status)
		{
			sb.setLength(beforeVisitorType);
			sb.append(SEPARATOR).append("\"").append(answeredBy).append("\"").append(SEPARATOR).append(status);
			appendVisitorType(sb, context);
			appendTlsFingerprint(sb, context);
			failedRequestLogger.trace(sb.toString());
		}
	}

	/**
	 *
	 * @param url
	 * @param requestType
	 * @param isCached
	 * @param softRefresh
	 * @param runtimeMillis
	 * @param lengthBytes
	 * @param context
	 * @param includeLevel
	 * @param dummy
	 */
	public static void logRequestToHeader(String url, String requestType, boolean isCached, boolean softRefresh, long runtimeMillis, long lengthBytes, RequestContext context, String includeLevel) {
        boolean isFallbackError = context.isFallbackUsed();
        String requestTypeDynamicCachedSoft = (isCached) ? "from-cache" : "dynamic";
        if (!isCached && softRefresh)
        	requestTypeDynamicCachedSoft = "dynamic-soft";

        if (context.getLogToHTTPHeaders())
        {
    		StringBuilder sb4header = new StringBuilder();
    		sb4header.append((isFallbackError) ? "error" : "success")
    		.append(SEPARATOR).append(requestType) // toplevel | include | include-async
    		.append(SEPARATOR).append(requestTypeDynamicCachedSoft)
    		.append(SEPARATOR).append(runtimeMillis)
    		.append(SEPARATOR).append(lengthBytes)
    		.append(SEPARATOR).append("\"").append(url).append("\"")
    		.append(SEPARATOR).append(context.getFrontCacheId())
//    		.append(SEPARATOR).append(dummy)
    		.append(SEPARATOR).append(context.getClientType())
    		.append(SEPARATOR).append("\"").append(clientTypeRule(context)).append("\"");
    		appendVisitorType(sb4header, context);

    		// Never touch HttpServletResponse from here: includes are resolved on the include-processor's
    		// worker threads and the servlet response is not thread safe (concurrent setHeader() corrupts
    		// Jetty's HttpFields -> NPE in HttpFields$Mutable$Wrapper.put), while a late/timed-out include
    		// can hit an already committed/recycled response. Buffer instead; FrontCacheEngine flushes the
    		// buffer onto the response on the request thread. Anything arriving after the flush is simply
    		// dropped from the headers - it is still captured in the log files via logRequest().
    		context.getTraceHeaders().put(FCHeaders.X_FRONTCACHE_TRACE_REQUEST + "." + includeLevel, sb4header.toString());
        }

	}

}
