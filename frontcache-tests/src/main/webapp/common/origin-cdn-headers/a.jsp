<%@ taglib uri="http://frontcache.org/core" prefix="fc" %><%@ page session="false" %><%
	// A cacheable page answered as an origin behind a CDN answers: the CDN's own headers beside the site's.
	// FRONTCACHE_HOME_STANDALONE's frontcache.properties strips x-cdn-* and nel (front-cache.origin.strip-response-headers)
	// and the cdn_bot cookie;
	// the filter node strips nothing, so asked directly it shows every header the page sets.
	response.setHeader("X-Cdn-Request-Id", "e2e" + System.nanoTime());
	response.setHeader("X-Cdn-Cache-Status", "DYNAMIC");
	response.setHeader("Nel", "{\"report_to\":\"cdn-nel\",\"max_age\":604800}");
	response.setHeader("X-Site-Own", "kept");
	// and a CDN's cookie beside the site's: the standalone node drops cdn_bot (front-cache.origin.strip-response-cookies)
	response.addHeader("Set-Cookie", "cdn_bot=e2e" + System.nanoTime() + "; Path=/; HttpOnly");
	response.addHeader("Set-Cookie", "site_session=kept; Path=/; HttpOnly");
%><fc:component maxage="1h" />cdn