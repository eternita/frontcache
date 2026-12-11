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
		rollingCountPassed: 301, rollingCountPlugin: 24, rollingCountRejected: 78, rollingCountChallenged: 6,
		rollingCountRedirected: 3, rollingCountSlowed: 70, rollingCountDryRun: 15, rollingCountRuleErrors: 0,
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
const bubblesOf = (card) => card.children[0].children.filter((node) => "CIRCLE" === node.tagName);
const bubbleOf = (card) => bubblesOf(card)[0];
const sparklinesOf = (card) => card.children[0].children.filter((node) => node.hasClass("fc-sparkline"));
const tableOf = (card, className) => card.find(className).children[0].children.map((row) => row.children.map((cell) => cell.textContent));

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

	send(panel, commandFrame("Cache-Input"));
	send(panel, commandFrame("Cache-Hit"));
	send(panel, guardFrame());
	send(panel, commandFrame("Cache-Include"));
	send(panel, commandFrame("Cache-Bypass"));

	assert.deepStrictEqual(commandsOf(panel), ["Guard", "Cache-Bypass", "Cache-Hit", "Cache-Include", "Cache-Input"]);
	assert.ok(cards(panel)[0].hasClass("fc-guard"));
	assert.strictEqual(panel.board.node.style.getPropertyValue("--fc-cards"), "5");
	assert.strictEqual(panel.board.header.style.getPropertyValue("--fc-cards"), "5", "the header's titles sit on the row's tracks");

	const orders = circuitOrders();
	const guardOrder = orders[".fc-dashboard .fc-circuit.fc-guard"];
	assert.strictEqual(guardOrder, 0, "the Guard card's order");
	for (const [selector, order] of Object.entries(orders))
		if (selector !== ".fc-dashboard .fc-circuit.fc-guard")
			assert.ok(order > guardOrder, selector + " sorts after the Guard card (order " + order + ")");
	assert.strictEqual(orders[".fc-dashboard .fc-circuit"], 9, "an unknown command still sorts after the known ones");
});

test("an older node's name for a circuit takes the place of the name that replaced it", () => {
	const orders = circuitOrders();
	const orderOf = (command) => orders[".fc-dashboard .fc-circuit[data-command=\"" + command + "\"]"];

	for (const [current, older] of [["Cache-Input", ["Input-Request", "Input-Requests"]],
			["Cache-Include", ["Include-Request", "Include-Requests"]]]) {
		assert.ok(orderOf(current) !== undefined, current + " is pinned");
		for (const name of older)
			assert.strictEqual(orderOf(name), orderOf(current), name + " sorts where " + current + " does");
	}
	assert.ok(orderOf("Cache-Input") < orderOf("Cache-Include"), "the client circuit first");
});

test("an old node - no guard frame, the front-door circuits' pre-2.15.0 names - renders the row it always did", () => {
	const panel = newPanel();

	["Input-Request", "Cache-Miss", "Cache-Hit", "Include-Request", "Cache-Bypass"]
		.forEach((name) => send(panel, commandFrame(name)));

	assert.deepStrictEqual(commandsOf(panel), ["Cache-Bypass", "Cache-Hit", "Cache-Miss", "Include-Request", "Input-Request"]);
	assert.strictEqual(guardCardOf(panel), null);

	for (const card of cards(panel)) {
		assert.ok(!card.hasClass("fc-guard"));
		assert.strictEqual(sparklinesOf(card).length, 1, "one sparkline");
		assert.strictEqual(bubblesOf(card).length, 1, "one bubble");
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
});

test("refusals never turn the Guard bubble red; a rule error does, and only a rule error", () => {
	for (const refused of [0, 5, 10, 21, 25, 40, 50, 75, 99, 100, 250, null]) {
		const panel = newPanel();
		send(panel, guardFrame({ refusedPercentage: refused, rollingCountRuleErrors: 0 }));
		for (const bubble of bubblesOf(guardCardOf(panel)))
			assert.ok(!looksRed(bubble.getAttribute("fill")), refused + " % refused is drawn " + bubble.getAttribute("fill"));
		assert.ok(!guardCardOf(panel).find("fc-guard-errors").style.color, "no rule error: black, as every figure in the table");
	}

	assert.strictEqual(internals.guardBubbleColor(0), "#FFCC00");
	assert.strictEqual(internals.guardBubbleColor(null), "#FFCC00", "no rule-error counter (an absent one) is no error");

	const panel = newPanel();
	send(panel, guardFrame({ refusedPercentage: 0, rollingCountRuleErrors: 1 }));
	assert.deepStrictEqual(bubblesOf(guardCardOf(panel)).map((bubble) => bubble.getAttribute("fill")), ["red", "green"],
			"the arrivals bubble turns red; what was served stays green");
	assert.strictEqual(guardCardOf(panel).find("fc-guard-errors").textContent, "1");
	assert.strictEqual(guardCardOf(panel).find("fc-guard-errors").style.color, "red", "the only red number on the card");
});

test("the Guard card shows what became of each arrival", () => {
	const panel = newPanel();
	send(panel, guardFrame());

	const card = guardCardOf(panel);
	const counter = (className) => card.find(className).textContent;

	assert.strictEqual(card.find("fc-name").textContent, "Guard");
	assert.match(card.find("fc-name").title, /Passed \+ Plugin \+ Rejected \+ Challenged \+ Redirected = Arrived/);
	assert.match(card.find("fc-name").title, /Passed ≈ Cache-Input/);

	// where a circuit card has its error percentage: how many arrived, and the share passed on (301 / 412)
	assert.strictEqual(card.find("fc-guard-arrived").textContent, "Arrived:412");
	assert.strictEqual(card.find("fc-guard-passed-share").textContent, "Passed:73 %");
	assert.strictEqual(card.find("fc-error-percentage"), null, "no refused percentage");
	assert.deepStrictEqual(
		["fc-guard-passed", "fc-guard-slowed", "fc-guard-rejected", "fc-guard-challenged", "fc-guard-errors"].map(counter),
		["301", "70", "78", "6", "0"]);
	for (const className of ["fc-guard-arrived", "fc-guard-passed-share", "fc-guard-passed", "fc-guard-slowed", "fc-guard-rejected", "fc-guard-errors"])
		assert.ok(card.find(className).title, className + " has a tooltip");
	assert.strictEqual(card.find("fc-guard-dry-run"), null, "Dry-run is not on the card");
	assert.strictEqual(card.find("fc-guard-redirected"), null, "Redirected is not on the card - it is in Arrived");
	assert.strictEqual(card.find("fc-guard-plugin"), null, "Plugin is not on the card - it is in Arrived");
	assert.strictEqual(card.find("fc-success"), null, "no Hystrix counter on the Guard card");

	// where a circuit card has its latency table, in as many rows: let through, held and rule errors on the left, refused on the right
	assert.deepStrictEqual(tableOf(card, "fc-guard-outcomes"), [
		["Passed", "301", "Rejected", "78"],
		["Slowed", "70", "Challenged", "6"],
		["Errors", "0", "", ""]]);
	for (const cell of card.find("fc-guard-outcomes").findAll("fc-guard-passed").concat(card.find("fc-guard-outcomes").findAll("fc-guard-rejected")))
		assert.ok(!cell.style.color, "the figures are black, as a latency table's");
	assert.doesNotMatch(card.textContent, /\bms\b|Median|Mean|90th|99th|99\.5th/, "no hold times on the card");
	assert.match(card.find("fc-guard-slowed").title, /whatever its answer/);

	assert.strictEqual(card.find("fc-rate").textContent, "Host: 41.2/s");
	assert.strictEqual(card.find("fc-cluster-rate"), null, "no Cluster line on an unclustered edge");
	// a blank where a circuit card says "Circuit Closed", so the table sits where theirs do
	assert.strictEqual(card.find("fc-circuit-status").textContent, "\u00a0", "no rules, dry-run rules or held-now count");
	assert.doesNotMatch(card.textContent, /Circuit|rules|held|Dry-run|Redirected/);

	// the outcomes are named on the card, so the panel's legend stays the Hystrix one; the header titles the
	// Guard column and the circuits' apart
	const legend = panel.root.find("fc-legend");
	assert.strictEqual(legend.find("fc-legend-guard").textContent, "Guard");
	assert.strictEqual(legend.find("fc-legend-circuits").textContent, "Circuits");
	assert.strictEqual(legend.getAttribute("data-guard"), "true");
	assert.strictEqual(legend.textContent, "GuardCircuitsSuccess | Short-Circuited | Bad Request | Timeout | Rejected | Failure");
	assert.doesNotMatch(legend.textContent, /Passed|Slowed/);

});

test("the header names a Guard column only while the row has a Guard card", () => {
	const panel = newPanel();
	const legend = panel.root.find("fc-legend");
	assert.strictEqual(legend.getAttribute("data-guard"), "false", "before any frame");

	send(panel, commandFrame("Cache-Input"));
	assert.strictEqual(legend.getAttribute("data-guard"), "false", "a node before 2.15.0: Circuits alone");

	send(panel, guardFrame());
	assert.strictEqual(legend.getAttribute("data-guard"), "true");

	const css = stylesheet().replace(/\/\*[\s\S]*?\*\//g, "");
	assert.match(css, /\.fc-legend\[data-guard="false"\] \.fc-legend-guard\s*\{\s*display: none;/);
	assert.match(css, /\.fc-dashboard \.fc-circuits,\s*\.fc-dashboard \.fc-legend-titles\s*\{/, "one grid template for the cards and the titles");
});

test("two concentric bubbles on the circuits' scale: arrivals outside, what was passed - Cache-Input's size - inside", () => {
	const panel = newPanel();
	// 412 arrived, 301 passed on to Cache-Input (and 24 to a plugin's path, which never gets there), over 10 s
	send(panel, guardFrame());
	send(panel, commandFrame("Cache-Input", { requestCount: 301 }));

	const [arrivals, served] = bubblesOf(guardCardOf(panel));
	assert.ok(arrivals.hasClass("fc-bubble-arrivals"));
	assert.ok(served.hasClass("fc-bubble-passed"));
	assert.strictEqual(arrivals.getAttribute("fill"), "#FFCC00");
	assert.strictEqual(served.getAttribute("fill"), "green");

	assert.strictEqual(Number(arrivals.getAttribute("r")), internals.bubbleRadius(41.2));
	assert.strictEqual(Number(served.getAttribute("r")), internals.bubbleRadius(30.1));
	const inputRequest = cards(panel).find((card) => "Cache-Input" === card.getAttribute("data-command"));
	assert.strictEqual(served.getAttribute("r"), bubbleOf(inputRequest).getAttribute("r"), "the inner bubble is Cache-Input's size");

	assert.strictEqual(served.getAttribute("cx"), arrivals.getAttribute("cx"), "concentric");
	assert.strictEqual(served.getAttribute("cy"), arrivals.getAttribute("cy"), "concentric");

	// drawn in that order, so the inner one is on top and the ring around it is what was turned away
	const chart = guardCardOf(panel).children[0].children;
	assert.ok(chart.indexOf(arrivals) < chart.indexOf(served));

	// per reporting host, as the rate line is
	send(panel, guardFrame({ reportingHosts: 2 }));
	assert.strictEqual(Number(served.getAttribute("r")), internals.bubbleRadius(15.05));
});

test("a guard frame missing every number still draws a card, of dashes", () => {
	const panel = newPanel();
	send(panel, { type: "FrontcacheGuard", name: "Guard" });

	const card = guardCardOf(panel);
	assert.strictEqual(card.find("fc-guard-arrived").textContent, "Arrived:-");
	assert.strictEqual(card.find("fc-guard-passed-share").textContent, "Passed:- %");
	assert.strictEqual(card.find("fc-guard-passed").textContent, "-");
	assert.strictEqual(card.find("fc-rate").textContent, "Host: 0.0/s");
	assert.deepStrictEqual(bubblesOf(card).map((bubble) => bubble.getAttribute("r")), ["5", "5"]);
	assert.deepStrictEqual(tableOf(card, "fc-guard-outcomes"), [
		["Passed", "-", "Rejected", "-"],
		["Slowed", "-", "Challenged", "-"],
		["Errors", "-", "", ""]]);
});

test("Passed % is of Arrived, and nothing arrived is a dash, not 0 %", () => {
	const panel = newPanel();
	send(panel, guardFrame({ requestCount: 141, rollingCountPassed: 47 }));
	assert.strictEqual(guardCardOf(panel).find("fc-guard-passed-share").textContent, "Passed:33 %");

	send(panel, guardFrame({ requestCount: 0, rollingCountPassed: 0, rollingCountPlugin: 0, rollingCountRejected: 0,
		rollingCountChallenged: 0, rollingCountRedirected: 0 }));
	assert.strictEqual(guardCardOf(panel).find("fc-guard-arrived").textContent, "Arrived:0");
	assert.strictEqual(guardCardOf(panel).find("fc-guard-passed-share").textContent, "Passed:- %");
});

test("two sparklines to match the bubbles, on one scale: arrivals dashed, what was passed solid over it", () => {
	const panel = newPanel();
	send(panel, guardFrame({ requestCount: 100, rollingCountPassed: 100, rollingCountPlugin: 0 }));
	// a plugin's path and a slowed count are not Cache-Input's: the solid line is Passed alone
	send(panel, guardFrame({ requestCount: 200, rollingCountPassed: 100, rollingCountPlugin: 40, rollingCountSlowed: 60 }));

	const [arrivals, served] = sparklinesOf(guardCardOf(panel));
	assert.ok(arrivals.hasClass("fc-sparkline-arrivals"));
	assert.ok(served.hasClass("fc-sparkline-passed"));

	const ys = (line) => line.getAttribute("d").split(/[ML]/).filter(Boolean).map((point) => Number(point.split(",")[1]));
	// 10/s then 20/s arriving, 10/s then 10/s passed: one scale of 10..20/s over 60px
	assert.deepStrictEqual(ys(arrivals), [60, 0]);
	assert.deepStrictEqual(ys(served), [60, 60]);

	// the stylesheet dashes the arrivals line and nothing else
	const css = stylesheet().replace(/\/\*[\s\S]*?\*\//g, "");
	assert.match(css, /\.fc-sparkline-arrivals\s*\{[^}]*stroke-dasharray/);
	assert.doesNotMatch(css, /\.fc-sparkline\s*\{[^}]*stroke-dasharray/);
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

// ---- cards whose command the node no longer has (STALE_CARD_MS) ------------------------------------

const T0 = 1765000000000;
const TICK = 500;

/** One node tick: a frame per command, all at the tick's time, as FcSampleSseServlet publishes them. */
function tick(panel, at, names) {
	names.forEach((name) => send(panel, commandFrame(name, { currentTime: at })));
}

/** Ticks every 500 ms from `from` for `ms`; returns the time after the last one. */
function run(panel, from, ms, names) {
	let at = from;
	for (; at < from + ms; at += TICK)
		tick(panel, at, names);
	return at;
}

const sorted = (names) => names.slice().sort();
const cardByName = (panel, name) => cards(panel).find((card) => card.getAttribute("data-command") === name);

test("after a node restarts under renamed commands, the pre-upgrade cards leave and the live ones are untouched", () => {
	const dropped = [];
	const cluster = {
		name: "Origin", members: ["https://fc-edge.example.com:443/"],
		subscribe() {}, accept() {}, drop(member, name) { dropped.push(name); },
		ratePerSecond: () => null, reporting: () => 1
	};
	const panel = newPanel(cluster);

	// a 2.14 node...
	const before = ["Input-Request", "Include-Request", "Cache-Hit", "Cache-Miss", "Cache-Bypass"];
	run(panel, T0, 5000, before);
	const hitCard = cardByName(panel, "Cache-Hit");

	// ...restarted on 2.15.0, a minute later. The EventSource reconnected by itself; the same panel now
	// hears the new spellings.
	const after = ["Cache-Input", "Cache-Include", "Cache-Hit", "Cache-Miss", "Cache-Bypass"];
	const restart = T0 + 60000;
	tick(panel, restart, after);
	assert.deepStrictEqual(sorted(commandsOf(panel)), sorted(before.concat(["Cache-Input", "Cache-Include"])),
			"the restart's first tick removes nothing - every card gets a window from the reconnect");

	const end = run(panel, restart + TICK, internals.STALE_CARD_MS + TICK, after);
	assert.deepStrictEqual(sorted(commandsOf(panel)), sorted(after), "the frozen Input-Request / Include-Request cards are gone");
	assert.strictEqual(cardByName(panel, "Cache-Hit"), hitCard, "a command both versions have kept its card - and its sparkline");
	assert.deepStrictEqual(sorted(dropped), ["Include-Request", "Input-Request"], "the cluster forgets exactly those two");

	run(panel, end, 3 * internals.STALE_CARD_MS, after);
	assert.deepStrictEqual(sorted(commandsOf(panel)), sorted(after), "a card heard every tick is never stale");
});

test("a card survives a gap in its own frames up to the window, and not past it", () => {
	const panel = newPanel();

	tick(panel, T0, ["Warm-Request", "Cache-Hit"]);
	let at = run(panel, T0 + TICK, internals.STALE_CARD_MS, ["Cache-Hit"]);
	assert.strictEqual(at, T0 + internals.STALE_CARD_MS + TICK);
	assert.deepStrictEqual(commandsOf(panel), ["Cache-Hit", "Warm-Request"], "exactly the window is not yet stale");

	tick(panel, T0 + internals.STALE_CARD_MS + 1, ["Cache-Hit"]);
	assert.deepStrictEqual(commandsOf(panel), ["Cache-Hit"]);
});

test("a reconnect after an outage loses no card that is still reported", () => {
	const panel = newPanel();
	const names = ["Cache-Input", "Cache-Hit", "Cache-Miss"];

	run(panel, T0, 3000, names);
	const before = cards(panel).slice();

	// down for five minutes; frames resume, one at a time, in whatever order the node writes them
	tick(panel, T0 + 300000, names.slice().reverse());
	run(panel, T0 + 300000 + TICK, 2 * internals.STALE_CARD_MS, names);

	assert.deepStrictEqual(cards(panel), before, "the same card objects, none removed and drawn again");
});

test("cards are not swept without the node's timestamps, nor while no frames arrive", () => {
	// a frame with no currentTime never sweeps and is never swept - this console's behaviour before
	const panel = newPanel();
	send(panel, commandFrame("Input-Request"));
	run(panel, T0, 3 * internals.STALE_CARD_MS, ["Cache-Input"]);
	assert.deepStrictEqual(commandsOf(panel), ["Cache-Input", "Input-Request"]);

	// a node that goes quiet - down, or the relay dropped - keeps its last cards: nothing arrives to sweep them
	const quiet = newPanel();
	tick(quiet, T0, ["Cache-Input", "Cache-Hit"]);
	assert.deepStrictEqual(commandsOf(quiet), ["Cache-Hit", "Cache-Input"]);
});

test("the Guard card is swept like a command card, by its own key", () => {
	const panel = newPanel();

	send(panel, guardFrame({ currentTime: T0 }));
	send(panel, commandFrame("Guard", { currentTime: T0 }));
	run(panel, T0 + TICK, internals.STALE_CARD_MS + TICK, ["Guard"]);

	assert.strictEqual(guardCardOf(panel), null, "a node rolled back to one with no guard frame loses the Guard card");
	assert.deepStrictEqual(commandsOf(panel), ["Guard"], "the command called Guard is a different card, still reported");
});
