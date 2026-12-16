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
package org.frontcache.resilience;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.frontcache.core.FCUtils;
import org.frontcache.core.FrontCacheException;
import org.frontcache.core.RequestContext;
import org.frontcache.core.WebResponse;
import org.frontcache.resilience.fr.FallbackResolverFactory;
import org.frontcache.wrapper.FrontCacheHttpResponseWrapper;
import org.frontcache.wrapper.HttpResponseWrapperImpl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


public class FC_ThroughCache_WebFilter extends FcCommand<WebResponse> {


	String url = "open-circuit-default-key"; // when circuit is open - the value is not overriden during run() call
	private final RequestContext context;
	private Logger logger = LoggerFactory.getLogger(FC_ThroughCache_WebFilter.class);

    public FC_ThroughCache_WebFilter(RequestContext context) {

        super(Setter
                .withGroupKey(context.getDomain())
                .andCommandKey(FcCommandKeys.CACHE_MISS)
				.andThreadPoolKey(FcCommandKeys.ORIGIN_POOL)
        		);

        this.context = context;
    }

    @Override
    protected WebResponse run() throws FrontCacheException {
		HttpServletRequest httpRequest = context.getRequest();
		url = FCUtils.getRequestURL(httpRequest);
		HttpServletResponse httpResponse = context.getResponse();
		FilterChain chain = context.getFilterChain();

		FrontCacheHttpResponseWrapper wrappedResponse = new HttpResponseWrapperImpl(httpResponse);

		try {
			chain.doFilter(httpRequest, wrappedResponse); // run request to origin

			// sendError - the application's, or the container's for a path nothing serves: the container writes the answer,
			// the engine writes nothing over it (a 5xx still fails the command below, for the circuit breaker)
			if (0 != wrappedResponse.getErrorSent())
				context.setOriginSentError(wrappedResponse.getErrorSent());

			WebResponse webResponse = FCUtils.httpResponse2WebComponent(url, wrappedResponse, context);
			return webResponse;

		} catch (IOException | ServletException e) {
			logger.error("Can't read from " + url, e);
			throw new FrontCacheException("FilterChain exception", e);
		}

    }

    @Override
    protected WebResponse getFallback() {
		context.setFallbackUsed(FallbackLogger.failureType(getExecutionEvents()));

		String failedExceptionMessage = "";
		if (null != getFailedExecutionException())
			failedExceptionMessage += getFailedExecutionException().getMessage();

		logger.error("FC_ThroughCache_WebFilter - ERROR FOR - " + url + " " + failedExceptionMessage + ", Events " + getExecutionEvents() + ", " + context, getFailedExecutionException());

		WebResponse webResponse = FallbackResolverFactory.getInstance().getFallback(this.getClass().getName(), url);
		return webResponse;
    }

	/** The application behind the filter, on the request's own thread - the client's cost (cost=origin-time). */
	@Override
	protected boolean isClientOriginCall()
	{
		return true;
	}

	@Override
	protected RequestContext eventContext()
	{
		return context;
	}
}
