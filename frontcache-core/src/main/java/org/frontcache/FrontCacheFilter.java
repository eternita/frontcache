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
package org.frontcache;

import java.io.IOException;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.frontcache.guard.GuardHold;
import org.frontcache.plugin.host.FrontcachePlugins;
import org.frontcache.plugin.NodeMode;


/**
 *
 *
 */
public class FrontCacheFilter implements Filter {

	@Override
	public void init(FilterConfig arg0) throws ServletException {

		// before the engine exists, so a module learns how the node is deployed before it starts (the
		// Pro module's first usage record then says so - a node in filter mode is one application replica)
		FrontcachePlugins.modeKnown(NodeMode.FILTER);

		FrontCacheEngine.getFrontCache();

		return;
	}

	@Override
	public void destroy() {

		FrontCacheEngine.destroy();
		return;
	}

	@Override
	public void doFilter(ServletRequest servletRequest, ServletResponse servletResponse, FilterChain chain)
			throws IOException, ServletException {

		// Mapped for ASYNC as well as REQUEST (2.15.0) so a request the guard's slow lane held comes back here to be
		// served. Any other async dispatch is the application's own, of a request this filter already handled: it
		// passes through, never processed - guarded, cached, logged - a second time.
		if (DispatcherType.ASYNC == servletRequest.getDispatcherType()
				&& null == servletRequest.getAttribute(GuardHold.RELEASED_ATTRIBUTE))
		{
			chain.doFilter(servletRequest, servletResponse);
			return;
		}

        try {
            // per request, never kept: the reload action replaces the engine (see FrontCacheServlet)
            FrontCacheEngine.getFrontCache().processRequest((HttpServletRequest) servletRequest, (HttpServletResponse) servletResponse, chain);
        } catch (Throwable e) {
        	e.printStackTrace();
        	// TODO: handle error
        }

		return;
	}



}

