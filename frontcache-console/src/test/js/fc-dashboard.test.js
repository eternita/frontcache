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
 * fc-dashboard.js as a console with NO plugin renders it - the Community console. The cluster arithmetic is
 * the Pro plugin's (fc-dashboard-cluster.js, tested in fc-dashboard-cluster.test.js); without it a stream
 * that names a cluster - a config the server would not even produce without the plugin - must still render
 * as an unclustered one, never as a broken one.
 *
 * Run: ./gradlew :frontcache-console:jsTest   (node --test; skipped when node is not installed)
 */
const test = require("node:test");
const assert = require("node:assert");

const { internals, FcDashboard, newContainer, stylesheet } = require("./harness");

const STREAMS = [
	{ name: "us", url: "https://fc-edge.example.com:443/", cluster: "Edge layer" },
	{ name: "eu", url: "https://fc-eu.example.com:443/", cluster: "Edge layer" },
	{ name: "solo", url: "http://filter.example.com:8082/", cluster: null }
];

test("with no plugin no cluster is built, whatever the streams say", () => {
	internals.resetClusterFactory();
	assert.deepStrictEqual(internals.clustersOf(STREAMS), {});
	assert.deepStrictEqual(internals.clustersOf([]), {});
	assert.deepStrictEqual(internals.clustersOf(null), {});
});

test("the core no longer carries the cluster arithmetic", () => {
	assert.strictEqual(internals.ClusterRates, undefined);
	assert.strictEqual(internals.canonicalCommand, undefined);
});

test("an installed factory is called once per cluster, with that cluster's members in edge order", () => {
	const calls = [];
	FcDashboard.setClusterFactory((name, members) => {
		calls.push([name, members]);
		return { name: name, members: members };
	});
	try {
		const clusters = internals.clustersOf(STREAMS);
		assert.deepStrictEqual(calls, [["Edge layer", ["https://fc-edge.example.com:443/", "https://fc-eu.example.com:443/"]]]);
		assert.deepStrictEqual(Object.keys(clusters), ["Edge layer"]);
	} finally {
		internals.resetClusterFactory();
	}
});


// ---- the Guard card (2.15.0) ----------------------------------------------------------------------

const WINDOW_KEY = "propertyValue_metricsRollingStatisticalWindowInMilliseconds";

function commandFrame(name, extra) {
	return Object.assign({
		type: "HystrixCommand", name: name, group: "example.com", requestCount: 100, errorPercentage: 0,
		isCircuitBreakerOpen: false, rollingCountSuccess: 100, rollingCountFailure: 0, rollingCountTimeout: 0,
		latencyExecute_mean: 12, latencyExecute: { "50": 10, "90": 20, "99": 40, "99.5": 50 },
		[WINDOW_KEY]: 10000, reportingHosts: 1
	}, extra || {});
}

/** The frame G1's FcDashboardJson.guardFrame writes - the proposal's example (docs: guard-frame-keys.txt). */
function guardFrame(extra) {
	return Object.assign({
		type: "FrontcacheGuard", name: "Guard", group: "example.com", currentTime: 1765000000000,
		requestCount: 412, refusedPercentage: 21,
		rollingCountPassed: 301, rollingCountSlowed: 24, rollingCountRejected: 78, rollingCountChallenged: 6,
		rollingCountRedirected: 3, rollingCountDryRun: 15, rollingCountRuleErrors: 0,
		rules: 14, rulesDryRun: 2, heldNow: 9,
		latencyHeldCount: 31, latencyHeld_mean: 1840,
		latencyHeld: { "0": 0, "25": 1000, "50": 2000, "75": 2000, "90": 2000, "95": 3000, "99": 5000, "99.5": 5000, "100": 5000 },
		[WINDOW_KEY]: 10000, reportingHosts: 1
	}, extra || {});
}

function newPanel(cluster) {
	return new internals.StreamPanel(newContainer(), { name: "us", url: "https://fc-edge.example.com:443/" }, cluster || null);
}

function send(panel, frame) {
	panel.onFrame(typeof frame === "string" ? frame : JSON.stringify(frame));
}

const cards = (panel) => panel.board.node.children;
const commandsOf = (panel) => cards(panel).map((card) => card.getAttribute("data-command"));
const guardCardOf = (panel) => cards(panel).find((card) => card.hasClass("fc-guard")) || null;
const bubbleOf = (card) => card.children[0].children[0];
const sparklinesOf = (card) => card.children[0].children.slice(1);

/** Red, or a colour a reader would call red: the red channel high and green low. "#FF9900" is amber. */
function looksRed(color) {
	if ("red" === color)
		return true;
	const rgb = /^rgb\((\d+),(\d+),(\d+)\)$/.exec(color);
	const hex = /^#([0-9a-f]{2})([0-9a-f]{2})([0-9a-f]{2})$/i.exec(color);
	const [r, g] = rgb ? [Number(rgb[1]), Number(rgb[2])] : hex ? [parseInt(hex[1], 16), parseInt(hex[2], 16)] : [0, 0];
	return r > 200 && g < 100;
}

/** The `order` of every .fc-circuit rule in the stylesheet, by selector. */
function circuitOrders() {
	const orders = {};
	const rule = /([^{}]*\.fc-circuit[^{}]*)\{([^}]*)\}/g;
	let match;
	const css = stylesheet().replace(/\/\*[\s\S]*?\*\//g, "");
	while ((match = rule.exec(css)) !== null) {
		const order = /(?:^|;)\s*order:\s*(\d+)/.exec(match[2]);
		if (order)
			orders[match[1].trim()] = Number(order[1]);
	}
	return orders;
}

test("the Guard card is first in the row - in the document and by the stylesheet's order", () => {
	const panel = newPanel();

	send(panel, commandFrame("Input-Request"));
	send(panel, commandFrame("Cache-Hit"));
	send(panel, guardFrame());
	send(panel, commandFrame("Include-Request"));
	send(panel, commandFrame("Cache-Bypass"));

	assert.deepStrictEqual(commandsOf(panel), ["Guard", "Cache-Bypass", "Cache-Hit", "Include-Request", "Input-Request"]);
	assert.ok(cards(panel)[0].hasClass("fc-guard"));
	assert.strictEqual(panel.board.node.style.getPropertyValue("--fc-cards"), "5");

	const orders = circuitOrders();
	const guardOrder = orders[".fc-dashboard .fc-circuit.fc-guard"];
	assert.strictEqual(guardOrder, 0, "the Guard card's order");
	for (const [selector, order] of Object.entries(orders))
		if (selector !== ".fc-dashboard .fc-circuit.fc-guard")
			assert.ok(order > guardOrder, selector + " sorts after the Guard card (order " + order + ")");
	assert.strictEqual(orders[".fc-dashboard .fc-circuit"], 9, "an unknown command still sorts after the known ones");
});

test("an old node - no guard frame - renders the row it always did", () => {
	const panel = newPanel();

	["Input-Request", "Cache-Miss", "Cache-Hit", "Include-Request", "Cache-Bypass"]
		.forEach((name) => send(panel, commandFrame(name)));

	assert.deepStrictEqual(commandsOf(panel), ["Cache-Bypass", "Cache-Hit", "Cache-Miss", "Include-Request", "Input-Request"]);
	assert.strictEqual(guardCardOf(panel), null);
	assert.strictEqual(panel.guardLegend.style.display, "none", "no Guard line under the legend");

	for (const card of cards(panel)) {
		assert.ok(!card.hasClass("fc-guard"));
		assert.strictEqual(sparklinesOf(card).length, 1, "one sparkline");
		assert.strictEqual(card.find("fc-circuit-status").textContent, "Circuit Closed");
		assert.strictEqual(card.find("fc-name").title, card.getAttribute("data-command"));
		assert.ok(card.find("fc-success"), "Hystrix counters");
		assert.strictEqual(card.find("fc-rate").textContent, "Host: 10.0/s");
		assert.strictEqual(bubbleOf(card).getAttribute("fill"), "green");
	}
});

test("a frame of a type this console does not know is still dropped", () => {
	const panel = newPanel();

	send(panel, { type: "HystrixThreadPool", name: "Origin", currentTime: 1 });
	send(panel, Object.assign(guardFrame(), { type: "FrontcacheSomethingNewer", name: "Newer" }));
	send(panel, Object.assign(guardFrame(), { type: undefined }));
	send(panel, Object.assign(guardFrame(), { name: undefined }));
	send(panel, "{ not json");
	send(panel, "null");

	assert.deepStrictEqual(commandsOf(panel), []);
	assert.strictEqual(panel.guardLegend.style.display, "none");
});

test("refusals never turn the Guard bubble red; a rule error does, and only a rule error", () => {
	for (const refused of [0, 5, 10, 21, 25, 40, 50, 75, 99, 100, 250, null]) {
		const panel = newPanel();
		send(panel, guardFrame({ refusedPercentage: refused, rollingCountRuleErrors: 0 }));
		const fill = bubbleOf(guardCardOf(panel)).getAttribute("fill");
		assert.ok(!looksRed(fill), refused + " % refused is drawn " + fill);
		assert.strictEqual(guardCardOf(panel).find("fc-guard-rule-errors"), null);
		assert.ok(!looksRed(guardCardOf(panel).find("fc-error-percentage").style.color), "the percentage at " + refused);
	}

	assert.strictEqual(internals.guardBubbleColor(0, 0), "green");
	assert.strictEqual(internals.guardBubbleColor(100, null), "#FF9900", "no rule-error counter (an absent one) is no error");

	const panel = newPanel();
	send(panel, guardFrame({ refusedPercentage: 0, rollingCountRuleErrors: 1 }));
	assert.strictEqual(bubbleOf(guardCardOf(panel)).getAttribute("fill"), "red");
	assert.strictEqual(guardCardOf(panel).find("fc-guard-rule-errors").textContent, "1 rule error");

	send(panel, guardFrame({ rollingCountRuleErrors: 3 }));
	assert.strictEqual(guardCardOf(panel).find("fc-guard-rule-errors").textContent, "3 rule errors");
});

test("the Guard card shows what became of each arrival", () => {
	const panel = newPanel();
	send(panel, guardFrame());

	const card = guardCardOf(panel);
	const counter = (className) => card.find(className).textContent;

	assert.strictEqual(card.find("fc-name").textContent, "Guard");
	assert.match(card.find("fc-name").title, /Passed \+ Slowed \+ Rejected \+ Challenged \+ Redirected = arrivals/);

	assert.strictEqual(counter("fc-error-percentage"), "21 %");
	assert.deepStrictEqual(
		["fc-guard-passed", "fc-guard-slowed", "fc-guard-dry-run", "fc-guard-rejected", "fc-guard-challenged", "fc-guard-redirected"].map(counter),
		["301", "24", "15", "78", "6", "3"]);
	for (const className of ["fc-guard-passed", "fc-guard-dry-run", "fc-guard-rejected"])
		assert.ok(card.find(className).title, className + " has a tooltip");
	assert.strictEqual(card.find("fc-success"), null, "no Hystrix counter on the Guard card");

	assert.strictEqual(card.find("fc-rate").textContent, "Host: 41.2/s");
	assert.strictEqual(card.find("fc-cluster-rate"), null, "no Cluster line on an unclustered edge");
	assert.strictEqual(card.find("fc-circuit-status").textContent, "14 rules \u00b7 2 dry-run \u00b7 9 held");
	assert.doesNotMatch(card.textContent, /Circuit/);

	const rows = card.find("fc-latency").children[0].children.map((row) => row.children.map((cell) => cell.textContent));
	assert.deepStrictEqual(rows, [
		["Held", "31", "90th", "2000 ms"],
		["Median", "2000 ms", "99th", "5000 ms"],
		["Mean", "1840 ms", "99.5th", "5000 ms"]]);

	assert.strictEqual(panel.guardLegend.style.display, "", "the legend gains its Guard line");
	assert.strictEqual(panel.guardLegend.textContent, "Guard: Passed | Slowed | Dry-run | Rejected | Challenged | Redirected");

	// no dry-run rule: not said; one rule: singular
	send(panel, guardFrame({ rules: 1, rulesDryRun: 0, heldNow: 0 }));
	assert.strictEqual(card.find("fc-circuit-status").textContent, "1 rule \u00b7 0 held");
});

test("with nothing held in the window the hold table says '-', not 0 ms", () => {
	const panel = newPanel();
	send(panel, guardFrame({
		latencyHeldCount: 0, latencyHeld_mean: 0,
		latencyHeld: { "0": 0, "25": 0, "50": 0, "75": 0, "90": 0, "95": 0, "99": 0, "99.5": 0, "100": 0 }
	}));

	const rows = guardCardOf(panel).find("fc-latency").children[0].children.map((row) => row.children.map((cell) => cell.textContent));
	assert.deepStrictEqual(rows, [
		["Held", "0", "90th", "- ms"],
		["Median", "- ms", "99th", "- ms"],
		["Mean", "- ms", "99.5th", "- ms"]]);
});

test("a guard frame missing every number still draws a card, of dashes", () => {
	const panel = newPanel();
	send(panel, { type: "FrontcacheGuard", name: "Guard" });

	const card = guardCardOf(panel);
	assert.strictEqual(card.find("fc-error-percentage").textContent, "- %");
	assert.strictEqual(card.find("fc-guard-passed").textContent, "-");
	assert.strictEqual(card.find("fc-rate").textContent, "Host: 0.0/s");
	assert.strictEqual(card.find("fc-circuit-status").textContent, "- rules \u00b7 - held");
	assert.strictEqual(bubbleOf(card).getAttribute("fill"), "green");
});

test("the refusals line is drawn on the arrivals line's scale, over it", () => {
	const panel = newPanel();
	send(panel, guardFrame({ requestCount: 100, rollingCountRejected: 0, rollingCountChallenged: 0, rollingCountRedirected: 0 }));
	send(panel, guardFrame({ requestCount: 200, rollingCountRejected: 60, rollingCountChallenged: 30, rollingCountRedirected: 10 }));

	const [arrivals, refusals] = sparklinesOf(guardCardOf(panel));
	assert.ok(refusals.hasClass("fc-sparkline-refused"));
	assert.ok(!arrivals.hasClass("fc-sparkline-refused"));

	const ys = (line) => line.getAttribute("d").split(/[ML]/).filter(Boolean).map((point) => Number(point.split(",")[1]));
	// 10/s then 20/s arriving, 0/s then 10/s refused: one scale of 0..20/s over 60px
	assert.deepStrictEqual(ys(arrivals), [30, 0]);
	assert.deepStrictEqual(ys(refusals), [60, 30]);
});

test("a command called Guard is a circuit card of its own, beside the Guard card", () => {
	const panel = newPanel();
	send(panel, guardFrame());
	send(panel, commandFrame("Guard"));
	send(panel, commandFrame("Cache-Hit"));

	assert.deepStrictEqual(commandsOf(panel), ["Guard", "Cache-Hit", "Guard"]);
	assert.ok(cards(panel)[0].hasClass("fc-guard"));
	assert.ok(!cards(panel)[2].hasClass("fc-guard"));

	send(panel, Object.assign(commandFrame("Guard"), { deleteData: "true" }));
	assert.deepStrictEqual(commandsOf(panel), ["Guard", "Cache-Hit"]);
	assert.ok(cards(panel)[0].hasClass("fc-guard"), "deleting the command leaves the Guard card");
});

test("a clustered edge hands the guard frame to its cluster and shows the Cluster line", () => {
	const accepted = [];
	const cluster = {
		name: "Edge layer", members: ["https://fc-edge.example.com:443/", "https://fc-eu.example.com:443/"],
		subscribe() {}, accept(member, frame) { accepted.push([member, frame.type, frame.name]); }, drop() {},
		ratePerSecond: (name) => ("Guard" === name ? 82.4 : null), reporting: () => 2
	};
	const panel = newPanel(cluster);
	send(panel, guardFrame());

	assert.deepStrictEqual(accepted, [["https://fc-edge.example.com:443/", "FrontcacheGuard", "Guard"]]);
	assert.strictEqual(guardCardOf(panel).find("fc-cluster-rate").textContent, "Cluster: 82.4/s");
});
