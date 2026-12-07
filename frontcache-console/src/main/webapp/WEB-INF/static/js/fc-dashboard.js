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
/*
 * Realtime monitor for the Frontcache console.
 *
 * Replaces the vendored Netflix Hystrix dashboard (hystrixCommand.js + hystrixThreadPool.js + their
 * templates, d3 v2, jQuery 1.7, tinysort, tmpl.js, and underscore off a CDN). This file has no
 * dependencies at all - it is the whole monitor.
 *
 * (realtime.jsp still loads jQuery + bootstrap.js for the console's navbar, as every other console page
 * does. That is the console's chrome, not the monitor, and vendoring it is a separate job.)
 *
 * ---------------------------------------------------------------------------------------------
 * The wire format is NOT ours to change here.
 *
 * The console is deployed separately from the nodes it monitors, so this has to read a 2.6 node's
 * frames as well as a 2.7 one's - and 'type':'HystrixCommand' is pinned indefinitely anyway, because
 * an external Hystrix Dashboard or Turbine may be reading the same stream (see
 * docs/console-dashboards.md). So the field names below are the
 * documented contract, deliberately unchanged; only the renderer was replaced.
 *
 * What did change is what happens when a field is absent. The vendored dashboard asserted 36 keys and
 * threw on the first missing one, which blanked the whole panel with nothing but a browser-console
 * error - the highest-risk failure mode of the migration. Nothing here throws: a
 * missing number renders as a dash and the rest of the card still draws.
 * ---------------------------------------------------------------------------------------------
 */
var FcDashboard = (function () {
	"use strict";

	var SPARKLINE_WIDTH = 140;
	var SPARKLINE_HEIGHT = 60;
	var SPARKLINE_WINDOW_MS = 2 * 60 * 1000;
	var SPARKLINE_MAX_POINTS = 200;

	var SVG_NS = "http://www.w3.org/2000/svg";

	// ---- number handling -----------------------------------------------------------------------

	/** A number from the frame, or null when the node did not send it. Never throws. */
	function num(data, key) {
		var value = data[key];
		if (value === undefined || value === null)
			return null;
		value = Number(value);
		return isNaN(value) ? null : value;
	}

	function integer(data, key) {
		var value = num(data, key);
		return value === null ? null : Math.floor(value);
	}

	/** Renders a possibly-absent number: absent is "-", not 0 - a zero would be a claim we cannot make. */
	function show(value) {
		return value === null ? "-" : addCommas(value);
	}

	function addCommas(value) {
		return String(value).replace(/(\d)(?=(\d\d\d)+(?!\d))/g, "$1,");
	}

	function round1(value) {
		var result = Math.round(value * 10) / 10;
		var text = String(result);
		return text.indexOf(".") === -1 ? text + ".0" : text;
	}

	function clamp(value, min, max) {
		return value < min ? min : (value > max ? max : value);
	}

	// ---- cluster request rate: a plugin's ---------------------------------------------------------
	//
	// The arithmetic behind the "Cluster:" line on a card is the Pro console plugin's
	// (its realtime-page script, loaded after this file through the console plugin SPI). It installs a
	// factory here; with none, every stream renders as an unclustered one,
	// which is exactly what a console with no frontcache.console.clusters renders.
	//
	// What the factory returns is rendered, not computed, by this file, so its shape is the contract:
	//   name, members (edge urls)          - the panel note and the tooltip
	//   subscribe(listener)                - called whenever any member reports
	//   accept(memberUrl, frame)           - every frame of every member
	//   drop(memberUrl, commandName)       - a member's command went away
	//   ratePerSecond(commandName)         - the total, or null when nothing live reports it
	//   reporting(commandName)             - how many members are counted, for the tooltip
	//   canonicalCommand(commandName)      - optional: the command's current spelling, for the tooltip

	var clusterFactory = null;

	/**
	 * Groups the streams by their cluster and builds one shared object per cluster - or nothing at all
	 * when no plugin installed a factory. Pure: no DOM, so the "no plugin" path is testable.
	 *
	 * @return cluster name -> what the factory built
	 */
	function clustersOf(streams) {

		var clusters = {};
		if (!clusterFactory || !streams)
			return clusters;

		var members = {};
		streams.forEach(function (stream) {
			if (!stream.cluster)
				return;
			if (!members[stream.cluster])
				members[stream.cluster] = [];
			members[stream.cluster].push(stream.url);
		});

		for (var name in members)
			if (members.hasOwnProperty(name))
				clusters[name] = clusterFactory(name, members[name]);

		return clusters;
	}


	// ---- colour ramps --------------------------------------------------------------------------
	// Piecewise-linear RGB over a sorted domain, clamped at both ends. The vendored dashboard got this
	// from d3.scale.linear(); the stops below are its exact values, so the panel keeps its colours.

	function ramp(domain, colors) {
		return function (value) {
			if (value === null)
				return colors[0];
			if (value <= domain[0])
				return colors[0];
			if (value >= domain[domain.length - 1])
				return colors[colors.length - 1];

			for (var i = 1; i < domain.length; i++)
				if (value <= domain[i]) {
					var t = (value - domain[i - 1]) / (domain[i] - domain[i - 1]);
					return mixRgb(colors[i - 1], colors[i], t);
				}

			return colors[colors.length - 1];
		};
	}

	var NAMED = { green: [0, 128, 0], red: [255, 0, 0], grey: [128, 128, 128], black: [0, 0, 0] };

	function toRgb(color) {
		if (NAMED[color])
			return NAMED[color];
		return [parseInt(color.substr(1, 2), 16), parseInt(color.substr(3, 2), 16), parseInt(color.substr(5, 2), 16)];
	}

	function mixRgb(from, to, t) {
		var a = toRgb(from), b = toRgb(to);
		var channel = function (i) { return Math.round(a[i] + (b[i] - a[i]) * t); };
		return "rgb(" + channel(0) + "," + channel(1) + "," + channel(2) + ")";
	}

	var circuitColor = ramp([10, 25, 40, 50], ["green", "#FFCC00", "#FF9900", "red"]);
	var errorPercentageColor = ramp([0, 10, 35, 50], ["grey", "black", "#FF9900", "red"]);

	// The Guard card's: the same stops as the two above with the red end cut off. A guard refusing half of
	// an attack is working, not failing, so no share of refusals is ever drawn red - red on that card means
	// a rule error and nothing else (guardBubbleColor).
	var refusedColor = ramp([10, 25, 40], ["green", "#FFCC00", "#FF9900"]);
	var refusedPercentageColor = ramp([0, 10, 35], ["grey", "black", "#FF9900"]);

	function guardBubbleColor(refusedPercentage, ruleErrors) {
		return ruleErrors !== null && ruleErrors > 0 ? "red" : refusedColor(refusedPercentage);
	}

	/** Bubble radius by request rate: sqrt-scaled over 0..400/s onto 5..125px, as the vendored one was. */
	function bubbleRadius(rate) {
		return 5 + 120 * Math.sqrt(clamp(rate, 0, 400) / 400);
	}

	/** Bubble centre drifts 30% -> 40% as the rate climbs, so a busy circuit is not clipped by the box. */
	function bubbleCentre(rate) {
		return (30 + 10 * clamp(rate, 0, 400) / 400) + "%";
	}

	// ---- small DOM helpers ---------------------------------------------------------------------

	function el(tag, className, text) {
		var node = document.createElement(tag);
		if (className)
			node.className = className;
		if (text !== undefined && text !== null)
			node.textContent = text;
		return node;
	}

	function svg(tag, attributes) {
		var node = document.createElementNS(SVG_NS, tag);
		for (var key in attributes)
			if (attributes.hasOwnProperty(key))
				node.setAttribute(key, attributes[key]);
		return node;
	}

	function counter(className, title, value) {
		var node = el("span", className, show(value));
		node.title = title;
		return node;
	}

	// ---- the frame types this page renders -----------------------------------------------------

	var COMMAND_FRAME = "HystrixCommand";

	/**
	 * The guard's frame (2.15.0): what arrived at the guard and what became of it. Shaped like a command frame
	 * where the rate arithmetic reads it - requestCount, the window key, reportingHosts - and nothing else: it
	 * is not a circuit, and its counters are the guard's outcomes, not Hystrix events. A node before 2.15.0
	 * sends none, and a console before 2.15.0 drops it as it drops any type it does not know.
	 */
	var GUARD_FRAME = "FrontcacheGuard";

	/**
	 * What a card is keyed by in its row. A command by its name, as always; the guard card by its type as
	 * well, so a custom command that happened to be called "Guard" would still be a circuit card of its own.
	 */
	function cardKey(frame) {
		return GUARD_FRAME === frame.type ? GUARD_FRAME + "/" + frame.name : frame.name;
	}

	// ---- the parts every card has --------------------------------------------------------------

	/**
	 * The chart behind the numbers (bubble + one sparkline path per series), the name, and the data block
	 * every frame redraws.
	 *
	 * @param lineClasses one class per sparkline series, in drawing order - the later one is drawn on top
	 */
	function cardShell(card, name, nameTitle, lineClasses) {

		card.name = name;
		card.points = [];

		card.root = el("div", "fc-circuit");
		card.root.setAttribute("data-command", name);

		var chart = svg("svg", { "class": "fc-circuit-chart" });
		card.bubble = svg("circle", { cx: "30%", cy: "30%", r: "5", fill: "green" });
		chart.appendChild(card.bubble);

		card.lines = lineClasses.map(function (lineClass) {
			var line = svg("path", { "class": lineClass, transform: "translate(0,30)" });
			chart.appendChild(line);
			return line;
		});
		card.root.appendChild(chart);

		card.body = el("div", "fc-circuit-body");
		card.root.appendChild(card.body);

		// the name never changes, so it is written once rather than on every 500 ms frame
		var displayName = name.length > 32
				? name.substring(0, 4) + "..." + name.substring(name.length - 20)
				: name;
		var nameNode = el("p", "fc-name", displayName);
		nameNode.title = nameTitle;
		card.body.appendChild(nameNode);

		card.data = el("div", "fc-circuit-data");
		card.body.appendChild(card.data);
	}

	/**
	 * The "Cluster:" line, where there is a cluster to add up - see Circuit.update. Keeps the handle
	 * setClusterRate writes through on the card.
	 */
	function appendClusterLine(card, frame, cluster) {

		var clusterRate = cluster ? cluster.ratePerSecond(frame.name) : null;

		// Rebuilt with the rest of the card, so the handle setClusterRate writes through is replaced
		// here on every frame rather than kept across renders.
		card.clusterValue = null;

		if (clusterRate !== null) {
			var line = clusterRateLine(clusterRate, cluster, frame.name);
			card.clusterValue = line.value;
			card.data.appendChild(line.node);
		}
	}

	/**
	 * Writes a new cluster total into a card that already has the line, between full renders.
	 *
	 * Only the number is touched - not the card, not its own rate, not the sparkline, which stay on
	 * this node's own 500 ms frame. A null (every member of the cluster now silent) is left alone: the
	 * line goes when the card is next drawn, which is at most one tick away.
	 */
	function setClusterRate(value) {

		if (this.clusterValue && value !== null)
			this.clusterValue.textContent = round1(value);
	}

	/**
	 * Rolls the sparkline window forward one frame and redraws its paths.
	 *
	 * Every series of a card shares ONE scale, so two lines on one card can be compared - the Guard card's
	 * refusals rising toward its arrivals is the whole point of its second line. A card with one series
	 * draws exactly what it drew before it had a second.
	 *
	 * @param values one per path in card.lines
	 */
	function pushSample(card, values) {

		var now = Date.now();

		card.points.push({ v: values, t: now });

		while (card.points.length > SPARKLINE_MAX_POINTS || (card.points.length > 0 && now - card.points[0].t > SPARKLINE_WINDOW_MS))
			card.points.shift();

		// a lone zero is not a line worth drawing
		if (card.points.length < 2) {
			card.lines.forEach(function (line) { line.setAttribute("d", ""); });
			return;
		}

		var min = card.points[0].v[0], max = min;
		card.points.forEach(function (point) {
			point.v.forEach(function (value) {
				min = Math.min(min, value);
				max = Math.max(max, value);
			});
		});
		var span = (max - min) || 1;

		card.lines.forEach(function (line, series) {
			var d = "";
			for (var j = 0; j < card.points.length; j++) {
				var x = SPARKLINE_WIDTH * (1 - (now - card.points[j].t) / SPARKLINE_WINDOW_MS);
				var y = SPARKLINE_HEIGHT * (1 - (card.points[j].v[series] - min) / span);
				d += (j === 0 ? "M" : "L") + round1(clamp(x, 0, SPARKLINE_WIDTH)) + "," + round1(y);
			}
			line.setAttribute("d", d);
		});
	}

	// ---- one circuit card ----------------------------------------------------------------------

	function Circuit(commandName) {
		cardShell(this, commandName, commandName, ["fc-sparkline"]);
	}

	/**
	 * @param cluster the shared cluster object (a plugin's - see clustersOf) this edge belongs to, or null. The rate is read here rather
	 *                than passed in as a number so the line and its tooltip agree on how many
	 *                members are being counted.
	 */
	Circuit.prototype.update = function (frame, cluster) {

		var self = this;

		var reportingHosts = num(frame, "reportingHosts") || 1;
		var windowMs = num(frame, "propertyValue_metricsRollingStatisticalWindowInMilliseconds") || 10000;
		var requestCount = Math.max(0, num(frame, "requestCount") || 0);

		var ratePerSecond = requestCount / (windowMs / 1000);
		var ratePerSecondPerHost = ratePerSecond / reportingHosts;

		var errorPercentage = num(frame, "errorPercentage");
		if (errorPercentage !== null)
			errorPercentage = Math.round(errorPercentage / reportingHosts * 10) / 10;

		self.data.textContent = "";
		self.data.appendChild(counters(frame, errorPercentage));
		self.data.appendChild(rateLine("Host: ", ratePerSecondPerHost, "Total Request Rate per Second per Reporting Host"));

		// The old "Cluster:" line divided THIS frame by the same reportingHosts the Host line used, so
		// on a node's own frame - reportingHosts:1, which is every frame a node sends - it printed the
		// Host number a second time. It is now rendered only where there is a cluster to add up, and
		// it is the sum of the members' own rates rather than anything derived from this one frame.
		appendClusterLine(self, frame, cluster);

		self.data.appendChild(circuitStatus(frame, reportingHosts));
		self.data.appendChild(latencyTable(frame, reportingHosts));

		self.bubble.setAttribute("r", String(bubbleRadius(ratePerSecondPerHost)));
		self.bubble.setAttribute("cx", bubbleCentre(ratePerSecondPerHost));
		self.bubble.setAttribute("cy", bubbleCentre(ratePerSecondPerHost));
		self.bubble.setAttribute("fill", circuitColor(errorPercentage));

		pushSample(self, [ratePerSecond]);
	};

	Circuit.prototype.setClusterRate = setClusterRate;

	// ---- the Guard card ------------------------------------------------------------------------
	//
	// Shaped like a circuit card - same size, bubble, sparkline, place in the row (first, by CSS) - but it is
	// not one: the guard has no breaker, and its counters are what became of each arrival, not Hystrix events.
	// Every arrival lands in exactly one of passed / slowed / rejected / challenged / redirected; dry-run and
	// rule errors are not outcomes and add to nothing.

	var GUARD_IDENTITY = "Every top-level request that reached the guard (not a warm request, not an include). "
			+ "Passed + Slowed + Rejected + Challenged + Redirected = arrivals, this card's rate; "
			+ "Passed + Slowed ≈ Input-Request + /fc-x/ requests (a slowed request reaches Input-Request when it is released).";

	function GuardCard(name) {
		cardShell(this, name, GUARD_IDENTITY, ["fc-sparkline", "fc-sparkline fc-sparkline-refused"]);
		this.root.className += " fc-guard";
		this.root.setAttribute("data-kind", "guard");
	}

	GuardCard.prototype.update = function (frame, cluster) {

		var self = this;

		var reportingHosts = num(frame, "reportingHosts") || 1;
		var windowSeconds = (num(frame, "propertyValue_metricsRollingStatisticalWindowInMilliseconds") || 10000) / 1000;
		var arrivals = Math.max(0, num(frame, "requestCount") || 0);

		var ratePerSecond = arrivals / windowSeconds;
		var ratePerSecondPerHost = ratePerSecond / reportingHosts;

		var refusedPercentage = num(frame, "refusedPercentage");
		if (refusedPercentage !== null)
			refusedPercentage = Math.round(refusedPercentage / reportingHosts * 10) / 10;

		var ruleErrors = integer(frame, "rollingCountRuleErrors");

		self.data.textContent = "";
		self.data.appendChild(guardCounters(frame, refusedPercentage));
		self.data.appendChild(rateLine("Host: ", ratePerSecondPerHost, "Requests arriving at the guard per second per reporting host"));
		appendClusterLine(self, frame, cluster);
		self.data.appendChild(guardStatus(frame, ruleErrors));
		self.data.appendChild(heldTable(frame, reportingHosts));

		// the same scale as a circuit's bubble, so Guard and Input-Request can be compared at a glance:
		// the gap between the two is what the guard refused
		self.bubble.setAttribute("r", String(bubbleRadius(ratePerSecondPerHost)));
		self.bubble.setAttribute("cx", bubbleCentre(ratePerSecondPerHost));
		self.bubble.setAttribute("cy", bubbleCentre(ratePerSecondPerHost));
		self.bubble.setAttribute("fill", guardBubbleColor(refusedPercentage, ruleErrors));

		pushSample(self, [ratePerSecond, refusedCount(frame) / windowSeconds]);
	};

	GuardCard.prototype.setClusterRate = setClusterRate;

	/** Rejected + challenged + redirected in the window; an absent counter adds nothing. */
	function refusedCount(frame) {
		return ["rollingCountRejected", "rollingCountChallenged", "rollingCountRedirected"]
			.reduce(function (sum, key) { return sum + Math.max(0, num(frame, key) || 0); }, 0);
	}

	function guardCounters(frame, refusedPercentage) {

		var node = el("div", "fc-counters");

		var percentage = el("span", "fc-error-percentage",
				(refusedPercentage === null ? "-" : refusedPercentage) + " %");
		percentage.title = "Refused Percentage [Rejected + Challenged + Redirected / Arrivals] - slowed requests were served, so they are not refusals";
		percentage.style.color = refusedPercentageColor(refusedPercentage);

		var percentageCell = el("div", "fc-cell");
		percentageCell.appendChild(percentage);
		node.appendChild(percentageCell);

		var served = el("div", "fc-cell fc-border-right");
		served.appendChild(counter("fc-guard-passed", "Passed: no enforcing rule acted (no match, an allow, a pace within its rate, a slow lane the node could not hold)",
				integer(frame, "rollingCountPassed")));
		served.appendChild(counter("fc-guard-slowed", "Slowed: held by delay: or a pace: turn, then served",
				integer(frame, "rollingCountSlowed")));
		served.appendChild(counter("fc-guard-dry-run", "Dry-run: requests a dry-run rule matched - what the guard would act on with the rules enforced. Not an outcome: not in the total",
				integer(frame, "rollingCountDryRun")));

		var refused = el("div", "fc-cell fc-border-right");
		refused.appendChild(counter("fc-guard-rejected", "Rejected: a reject:, a pace's else past max-wait or a full bound, a held answer that rejects",
				integer(frame, "rollingCountRejected")));
		refused.appendChild(counter("fc-guard-challenged", "Challenged: sent to a challenge page",
				integer(frame, "rollingCountChallenged")));
		refused.appendChild(counter("fc-guard-redirected", "Redirected: a redirect, held or not",
				integer(frame, "rollingCountRedirected")));

		node.appendChild(served);
		node.appendChild(refused);

		return node;
	}

	/** "1 rule", "14 rules", "- rules" when the node did not say. */
	function plural(value, word) {
		return show(value) + " " + word + (value === 1 ? "" : "s");
	}

	/** Where a circuit card says "Circuit Closed": the rules, how many are dry-run, what is held now. */
	function guardStatus(frame, ruleErrors) {

		var node = el("div", "fc-circuit-status");

		var dryRunRules = integer(frame, "rulesDryRun");
		var parts = [plural(integer(frame, "rules"), "rule")];
		if (dryRunRules !== null && dryRunRules > 0)
			parts.push(show(dryRunRules) + " dry-run");
		parts.push(show(integer(frame, "heldNow")) + " held");

		var state = el("span", "", parts.join(" · "));
		state.title = "Guard rules loaded, how many of them are dry-run, and requests held right now (delay:, pace:, held answers)";
		node.appendChild(state);

		// The guard's one real failure, and the only red on the card. It fails open per rule, so traffic
		// still flows - which is exactly why it has to be said.
		if (ruleErrors !== null && ruleErrors > 0) {
			var errors = el("div", "fc-guard-rule-errors", plural(ruleErrors, "rule error"));
			errors.title = "Rule evaluations that threw and were skipped (the guard fails open per rule), and plugin predicates with no answer, in the window";
			node.appendChild(errors);
		}

		return node;
	}

	/**
	 * How long held requests waited - the slow lane, pace turns and held answers - over the holds that ended in
	 * the window. Milliseconds an operator tunes delay: and max-wait= by. The guard's own decision time is not
	 * here: it is microseconds and would read 0 ms everywhere.
	 *
	 * With nothing held the figures are "-", not "0 ms": a zero would say requests were held for no time.
	 */
	function heldTable(frame, reportingHosts) {

		var count = integer(frame, "latencyHeldCount");
		var nothingHeld = count === 0;

		var table = latencyRows("Held", show(count),
				nothingHeld ? {} : (frame.latencyHeld || {}),
				nothingHeld ? null : num(frame, "latencyHeld_mean"),
				reportingHosts);
		table.title = "Hold durations: how long slowed requests and held answers waited, over the holds that ended in the window";

		return table;
	}

	function counters(frame, errorPercentage) {

		var node = el("div", "fc-counters");

		var percentage = el("span", "fc-error-percentage",
				(errorPercentage === null ? "-" : errorPercentage) + " %");
		percentage.title = "Error Percentage [Timed-out + Rejected + Failure / Total]";
		percentage.style.color = errorPercentageColor(errorPercentage);

		var percentageCell = el("div", "fc-cell");
		percentageCell.appendChild(percentage);
		node.appendChild(percentageCell);

		var errors = el("div", "fc-cell fc-border-right");
		errors.appendChild(counter("fc-timeout", "Timed-out Request Count", integer(frame, "rollingCountTimeout")));

		// which rejection counter is meaningful depends on how the command is isolated: a semaphore
		// command has no thread pool to be rejected by, and vice versa
		if ("SEMAPHORE" === frame.propertyValue_executionIsolationStrategy)
			errors.appendChild(counter("fc-rejected", "Semaphore Rejected Request Count", integer(frame, "rollingCountSemaphoreRejected")));
		else
			errors.appendChild(counter("fc-rejected", "Threadpool Rejected Request Count", integer(frame, "rollingCountThreadPoolRejected")));

		errors.appendChild(counter("fc-failure", "Failure Request Count", integer(frame, "rollingCountFailure")));

		var successes = el("div", "fc-cell fc-border-right");
		successes.appendChild(counter("fc-success", "Successful Request Count", integer(frame, "rollingCountSuccess")));
		successes.appendChild(counter("fc-short-circuited", "Short-circuited Request Count", integer(frame, "rollingCountShortCircuited")));
		successes.appendChild(counter("fc-bad-request", "Bad Request Count", integer(frame, "rollingCountBadRequests")));

		// right-aligned, so the rightmost cell is appended first
		node.appendChild(successes);
		node.appendChild(errors);

		return node;
	}

	function rateLine(label, value, title) {

		var node = el("div", "fc-rate");
		node.title = title;
		node.appendChild(el("span", "fc-smaller", label));
		node.appendChild(el("span", "fc-value", round1(value)));
		node.appendChild(document.createTextNode("/s"));

		return node;
	}

	/**
	 * The cluster total, on a member's own card - the same shape as the Host line above it, since it
	 * is the same quantity over more nodes.
	 *
	 * Returns the value span alongside the line, rather than leaving the caller to find it by child
	 * position: setClusterRate writes through that reference twice a second per member, and "the
	 * second child" would break silently the first time anything is added to the line.
	 */
	function clusterRateLine(value, cluster, commandName) {

		var node = el("div", "fc-rate fc-cluster-rate");

		node.title = "Total request rate per second across cluster \u201c" + cluster.name + "\u201d - "
				+ cluster.reporting(commandName) + " of " + cluster.members.length
				+ " node(s) currently reporting "
				+ (cluster.canonicalCommand ? cluster.canonicalCommand(commandName) : commandName) + ":\n"
				+ cluster.members.map(hostOf).join("\n");

		var valueNode = el("span", "fc-value", round1(value));

		node.appendChild(el("span", "fc-smaller", "Cluster: "));
		node.appendChild(valueNode);
		node.appendChild(document.createTextNode("/s"));

		return { node: node, value: valueNode };
	}

	function circuitStatus(frame, reportingHosts) {

		var node = el("div", "fc-circuit-status");

		if (frame.propertyValue_circuitBreakerForceClosed)
			node.appendChild(el("span", "", "[ Forced Closed ] "));

		var state = el("span");
		var open = num(frame, "isCircuitBreakerOpen");

		if (frame.propertyValue_circuitBreakerForceOpen) {
			state.textContent = "Circuit Forced Open";
			state.style.color = "red";
		} else if (frame.isCircuitBreakerOpen === undefined) {
			state.textContent = "Circuit -";
			state.style.color = "grey";
		} else if (frame.isCircuitBreakerOpen === true || open === reportingHosts) {
			state.textContent = "Circuit Open";
			state.style.color = "red";
		} else if (frame.isCircuitBreakerOpen === false || open === 0) {
			state.textContent = "Circuit Closed";
			state.style.color = "green";
		} else {
			// an aggregated stream where only some hosts have tripped
			state.textContent = "Circuit " + open + " of " + reportingHosts + " Open";
			state.style.color = "orange";
		}

		node.appendChild(state);
		return node;
	}

	function latencyTable(frame, reportingHosts) {

		return latencyRows(reportingHosts > 1 ? "Hosts" : "Host",
				reportingHosts > 1 ? String(reportingHosts) : "Single",
				frame.latencyExecute || {}, num(frame, "latencyExecute_mean"), reportingHosts);
	}

	/** The latency table's three rows; the first cell pair is the card's own (hosts, or how many were held). */
	function latencyRows(firstHeader, firstValue, percentiles, mean, reportingHosts) {

		var perHost = function (value) {
			if (value === undefined || value === null || isNaN(Number(value)))
				return "-";
			return String(Math.floor(Number(value) / reportingHosts));
		};

		var table = el("table", "fc-latency");
		var body = document.createElement("tbody");

		var row = function (leftHeader, leftValue, rightHeader, rightValue) {
			var tr = document.createElement("tr");
			tr.appendChild(el("th", "", leftHeader));
			tr.appendChild(el("td", "", leftValue));
			tr.appendChild(el("th", "", rightHeader));
			tr.appendChild(el("td", "", rightValue));
			return tr;
		};

		var ms = function (value) { return value + " ms"; };

		body.appendChild(row(firstHeader, firstValue, "90th", ms(perHost(percentiles["90"]))));
		body.appendChild(row("Median", ms(perHost(percentiles["50"])), "99th", ms(perHost(percentiles["99"]))));
		body.appendChild(row("Mean", ms(mean === null ? "-" : Math.floor(mean / reportingHosts)),
				"99.5th", ms(perHost(percentiles["99.5"]))));

		table.appendChild(body);
		return table;
	}

	// ---- the row of cards ----------------------------------------------------------------------

	/**
	 * A row of circuit cards, keyed by command name. Owns the cards' lifecycle and nothing else.
	 *
	 * @param cluster the shared cluster object the panel's edge belongs to, or null - handed to every card so
	 *                it can show what the whole cluster is taking beside what this node is taking.
	 */
	function CircuitBoard(cluster) {

		var self = this;

		self.circuits = {};
		self.cluster = cluster || null;
		self.node = el("div", "fc-circuits");

		if (self.cluster)
			self.cluster.subscribe(function () { self.refreshClusterRates(); });
	}

	/** Any member reported: re-read the totals this row is showing. */
	CircuitBoard.prototype.refreshClusterRates = function () {

		var self = this;

		for (var key in self.circuits)
			if (self.circuits.hasOwnProperty(key))
				self.circuits[key].setClusterRate(self.cluster.ratePerSecond(self.circuits[key].name));
	};

	/** Draws a frame on its card - a GuardCard for the guard's frame, a Circuit for a command's. */
	CircuitBoard.prototype.update = function (frame) {

		var key = cardKey(frame);
		var circuit = this.circuits[key];

		if (!circuit) {
			circuit = GUARD_FRAME === frame.type ? new GuardCard(frame.name) : new Circuit(frame.name);
			this.circuits[key] = circuit;
			this.insertSorted(circuit);
		}

		circuit.update(frame, this.cluster);
	};

	/** Whether this row is showing the guard's card - the panel's legend gains a line for it. */
	CircuitBoard.prototype.hasGuard = function () {

		for (var key in this.circuits)
			if (this.circuits.hasOwnProperty(key) && this.circuits[key] instanceof GuardCard)
				return true;

		return false;
	};

	/**
	 * How many cards this row holds. The row is a responsive grid that fits as many cards per row as
	 * the column width allows (see .fc-circuits in fc-dashboard.css); this is what stops it from
	 * reserving room for cards that do not exist.
	 */
	CircuitBoard.prototype.syncCardCount = function () {
		this.node.style.setProperty("--fc-cards", this.node.children.length);
	};

	/**
	 * Alphabetical, which was the vendored panel's default sort. CSS `order` then pins the known commands.
	 *
	 * The guard card goes first in the document too, not only on screen (its CSS order is 0), so the order
	 * a screen reader or a copy of the page gives is the one the eye gets - the path a request takes.
	 */
	CircuitBoard.prototype.insertSorted = function (circuit) {

		var existing = this.node.children;

		if (circuit instanceof GuardCard) {
			if (existing.length > 0)
				this.node.insertBefore(circuit.root, existing[0]);
			else
				this.node.appendChild(circuit.root);
			this.syncCardCount();
			return;
		}

		for (var i = 0; i < existing.length; i++)
			if ("guard" !== existing[i].getAttribute("data-kind") && existing[i].getAttribute("data-command") > circuit.name) {
				this.node.insertBefore(circuit.root, existing[i]);
				this.syncCardCount();
				return;
			}

		this.node.appendChild(circuit.root);
		this.syncCardCount();
	};

	/** @param key the card's key in this row - cardKey(frame) */
	CircuitBoard.prototype.remove = function (key) {

		var circuit = this.circuits[key];
		if (!circuit)
			return;

		this.node.removeChild(circuit.root);
		delete this.circuits[key];
		this.syncCardCount();
	};

	function legendEntries(parent, entries) {
		entries.forEach(function (entry, index) {
			if (index > 0)
				parent.appendChild(document.createTextNode(" | "));
			parent.appendChild(el("span", entry[0], entry[1]));
		});
	}

	function legendNode() {

		var legend = el("div", "fc-legend");
		legend.appendChild(el("span", "fc-legend-title", "Circuits"));
		legendEntries(legend, [["fc-success", "Success"], ["fc-short-circuited", "Short-Circuited"], ["fc-bad-request", "Bad Request"],
			["fc-timeout", "Timeout"], ["fc-rejected", "Rejected"], ["fc-failure", "Failure"]]);

		return legend;
	}

	/**
	 * The Guard card's colours, as a second line under the panel's legend - which is in Hystrix terms and would
	 * otherwise be the only key to a card whose counters mean something else. Hidden until the panel has a
	 * Guard card, so a node before 2.15.0 gets the legend it always had.
	 */
	function guardLegendNode() {

		var line = el("div", "fc-legend-guard");
		line.appendChild(document.createTextNode("Guard: "));
		legendEntries(line, [["fc-guard-passed", "Passed"], ["fc-guard-slowed", "Slowed"], ["fc-guard-dry-run", "Dry-run"],
			["fc-guard-rejected", "Rejected"], ["fc-guard-challenged", "Challenged"], ["fc-guard-redirected", "Redirected"]]);
		line.style.display = "none";

		return line;
	}

	// ---- one edge's stream ---------------------------------------------------------------------

	/**
	 * @param cluster the cluster object shared with this edge's peers, or null. Every frame is rendered
	 *                on this panel AND added to that - one EventSource either way, since the frames a
	 *                cluster total needs are the ones this panel is already receiving.
	 */
	function StreamPanel(container, stream, cluster) {

		var self = this;

		self.url = stream.url;
		self.cluster = cluster || null;
		self.board = new CircuitBoard(self.cluster);

		self.root = el("div", "fc-dashboard");

		var legend = legendNode();
		self.guardLegend = guardLegendNode();
		legend.appendChild(self.guardLegend);
		self.root.appendChild(legend);

		var name = el("div", "fc-stream-name", stream.name || stream.url);

		// On the hostname's own line rather than under it: it qualifies the hostname ("this node, as
		// part of that group"), and a line of its own read as a heading for the cards below it.
		if (self.cluster) {
			var note = el("span", "fc-cluster-member",
					" in cluster \u201c" + self.cluster.name + "\u201d, "
					+ self.cluster.members.length + " nodes");
			note.title = self.cluster.members.map(hostOf).join("\n");
			name.appendChild(note);
		}

		self.root.appendChild(name);

		self.status = el("span", "fc-status", "Connecting ...");
		self.root.appendChild(self.status);

		self.root.appendChild(self.board.node);

		container.appendChild(self.root);

		self.connect(stream.url);
	}

	StreamPanel.prototype.connect = function (edgeUrl) {

		var self = this;

		// The proxy takes the EDGE url and appends the stream path itself; the browser does not get to
		// choose what is fetched from the node, and only edges the console already knows are contacted.
		var source = new EventSource("fc-dashboard-proxy.stream?origin=" + encodeURIComponent(edgeUrl));

		source.addEventListener("message", function (event) {
			self.status.style.display = "none";
			self.onFrame(event.data);
		}, false);

		source.addEventListener("error", function () {
			// EventSource reconnects on its own; say so rather than leaving a dead "Loading ..."
			self.status.style.display = "";
			self.status.className = "fc-status failed";
			self.status.textContent = "Unable to read the metrics stream from " + edgeUrl + " - retrying ...";

			// One of the reasons for that error is that the session expired while the page was
			// open, and EventSource never surfaces it: it does not expose the HTTP status and it
			// retries a 401 forever, so the page would sit on "retrying ..." for good. Probe a
			// normal endpoint once per error event to find out.
			probeForSignOut();
		}, false);
	};

	/**
	 * Hand the browser to the login page if - and only if - the console is answering 401.
	 *
	 * Any other outcome (the node is down, the relay dropped, the console is unreachable) is left
	 * to the "retrying ..." message above, which is the honest description of it.
	 *
	 * At most one probe is in flight: an error event fires per reconnect, per panel, and a fleet of
	 * edges behind a signed-out console would otherwise issue a burst of them.
	 */
	var signOutProbeInFlight = false;

	function probeForSignOut() {

		if (signOutProbeInFlight || !window.fetch)
			return;

		signOutProbeInFlight = true;

		fetch("edges-status.json", { credentials: "same-origin", headers: { "Accept": "application/json" } })
			.then(function (response) {
				if (401 === response.status)
				{
					// The last path segment only - see the same note in fc-edges-status.js.
					var path = window.location.pathname;
					var here = path.substring(path.lastIndexOf("/")) + window.location.search;

					window.location.replace("login?next=" + encodeURIComponent(here));
				}
			})
			.catch(function () {
				// The console itself is unreachable. Not a sign-out; the panel already says so.
			})
			.then(function () {
				signOutProbeInFlight = false;
			});
	}

	StreamPanel.prototype.onFrame = function (raw) {

		var self = this;
		var frame;

		try {
			frame = JSON.parse(raw);
		} catch (e) {
			return;
		}

		// Thread-pool frames ride the same stream. The console has not rendered them since the pool
		// section was commented out; frontcache_threadpool_* in the Prometheus export is where those
		// numbers live now. Any other type - one from a Frontcache newer than this console - is dropped
		// the same way, which is what lets a node add a frame type without breaking an older console.
		if (!frame || (COMMAND_FRAME !== frame.type && GUARD_FRAME !== frame.type) || !frame.name)
			return;

		if ("true" === String(frame.deleteData)) {
			self.board.remove(cardKey(frame));
			if (self.cluster)
				self.cluster.drop(self.url, frame.name);
			self.syncGuardLegend();
			return;
		}

		// The cluster is fed BEFORE the card is drawn, so the line this node's own card shows includes
		// this node's own contribution. The other order lags one frame behind, per member, forever.
		// The guard's frame too: it carries the rate fields a command frame does, so a clustered edge's
		// Guard card gets the whole site's arrival rate - the figure a fleet-wide attack is read by.
		if (self.cluster)
			self.cluster.accept(self.url, frame);

		self.board.update(frame);
		self.syncGuardLegend();
	};

	StreamPanel.prototype.syncGuardLegend = function () {
		this.guardLegend.style.display = this.board.hasGuard() ? "" : "none";
	};

	/**
	 * An edge url's host AND port, for the cluster tooltip - the full urls would be unreadable.
	 *
	 * The port stays. Dropping it would be FrontCacheClient.getName(), which strips the scheme and
	 * everything from the first colon, so localhost:8080 and localhost:9080 - the e2e topology - come
	 * out as one name; a tooltip listing the same node twice is the mildest form of that bug.
	 */
	function hostOf(edgeUrl) {
		return String(edgeUrl).replace(/^[a-z]+:\/\//i, "").replace(/\/.*$/, "");
	}


	// ---- entry point ---------------------------------------------------------------------------

	return {
		/**
		 * @param container  the element to render into
		 * @param streams    [{name, url, cluster}] - one per edge, from the console's edge list.
		 *                   cluster is null for an edge in none, which is every edge on a console
		 *                   config that predates frontcache.console.clusters.
		 *
		 * One panel per edge, in the console's edge order, exactly as before - a cluster adds a line
		 * to its members' cards and no panel of its own. Members of one cluster share one cluster object,
		 * which is the only thing on the page that knows two edges belong together.
		 */
		attach: function (container, streams) {

			if (!streams || !streams.length) {
				container.appendChild(el("span", "fc-status", "No edges configured."));
				return;
			}

			var clusters = clustersOf(streams);

			streams.forEach(function (stream) {
				new StreamPanel(container, stream, (stream.cluster && clusters[stream.cluster]) || null);
			});
		},

		/**
		 * The hook a console plugin installs the cluster arithmetic through - see the comment above
		 * clustersOf. Called by the plugin's script as it loads, before attach.
		 *
		 * @param factory function (name, memberUrls) -> the object a cluster's members share
		 */
		setClusterFactory: function (factory) {
			clusterFactory = factory;
		},

		// exposed for the console's own tests, not for page code
		_internals: {
			num: num, ramp: ramp, bubbleRadius: bubbleRadius, addCommas: addCommas,
			clustersOf: clustersOf, guardBubbleColor: guardBubbleColor,
			StreamPanel: StreamPanel,
			resetClusterFactory: function () { clusterFactory = null; }
		}
	};

})();
