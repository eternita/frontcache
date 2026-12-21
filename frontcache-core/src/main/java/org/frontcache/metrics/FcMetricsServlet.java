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
package org.frontcache.metrics;

import java.io.IOException;

import org.frontcache.management.ManagementGate;
import org.frontcache.management.ScopeTable;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * The Prometheus scrape endpoint, {@code /fc-metrics}.
 *
 * This exposes traffic volumes, error rates, circuit state and command names - and, since the JVM
 * binders were added, this node's heap and CPU.
 *
 * <h2>The API key is what protects it</h2>
 *
 * A scrape endpoint is unauthenticated by convention, and this one used to rely on that convention plus
 * a {@code front-cache.management.port} check. That check was never a boundary - it compared
 * {@code getServerPort()}, which comes from the Host header, so any caller able to reach any connector
 * could ask for {@code Host: host:443} and be served - and it has been removed. Restricting which
 * connector answers management traffic is the reverse proxy's job, not this node's.
 *
 * So when the node has a {@code front-cache.api-key}, a scrape must carry it as
 * {@code Authorization: Bearer <key>} - which is also the only form Prometheus can send, a
 * scrape_config having no way to set an arbitrary header. A node with no API key configured is open,
 * which is the historical default.
 *
 * Deliberately not {@code /fc-metrics.stream} - that name is reserved for the SSE stream's eventual
 * alias, and two endpoints one suffix apart, one a scrape and one an infinite stream, is a support
 * ticket waiting to happen.
 */
public class FcMetricsServlet extends HttpServlet {

	private static final long serialVersionUID = 1L;

	/** Prometheus text exposition format 0.0.4 - what a scraper expects when it sends no Accept header. */
	private static final String CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";

	@Override
	protected void doGet(HttpServletRequest request, HttpServletResponse response)
			throws ServletException, IOException {

		// metrics or read (2.17.0): the Prometheus key need hold nothing else - its config file is the least
		// guarded place a key lives. Open on an un-keyed node, as it always was.
		ManagementGate.Decision decision = ManagementGate.check(request, ScopeTable.METRICS_ENDPOINT, true);
		if (ManagementGate.Outcome.DENIED_CREDENTIAL == decision.outcome())
		{
			// The message names the fix, because the symptom - a scrape target that went red on
			// upgrade - does not. Prometheus sends this as authorization: { credentials: <key> }.
			response.setHeader("WWW-Authenticate", "Bearer realm=\"frontcache\"");
			response.sendError(401, "Metrics require this node's front-cache.api-key - send it as "
					+ "'Authorization: Bearer <api-key>' (in Prometheus: authorization.credentials)");
			return;
		}
		if (ManagementGate.Outcome.DENIED_SCOPE == decision.outcome())
		{
			response.sendError(403, "Management key '" + decision.grant().name() + "' has neither the 'metrics' nor"
					+ " the 'read' scope /fc-metrics needs");
			return;
		}

		// Commands and pools register their meters on first execution, so a scrape is also when a
		// newly-active command gets picked up. Cheap: it only walks what is already registered.
		FcMetricsExport.refresh();

		String scrape = FcMetricsExport.scrape();
		if (null == scrape)
		{
			// 404 rather than an empty 200: a scraper that silently receives nothing looks like a healthy
			// target with no metrics, which is indistinguishable from the feature being misconfigured.
			response.sendError(404, "Prometheus export is not enabled - set "
					+ FcMetricsExport.EXPORT_KEY + "=prometheus (or both)");
			return;
		}

		response.setContentType(CONTENT_TYPE);
		response.setHeader("Cache-Control", "no-cache, no-store, max-age=0, must-revalidate");
		response.getWriter().write(scrape);
	}
}
