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
 * The Edges status block's JVM CPU figure. The node reports its share of ALL cores (0..1); top shows
 * a process as a share of ONE core, so on a 2-core host the console's 38.5 % is top's 77 %. The core
 * count beside the figure is what keeps the two from reading as a disagreement.
 */
const test = require("node:test");
const assert = require("node:assert");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");

const SCRIPT = path.join(__dirname, "..", "..", "main", "webapp", "WEB-INF", "static", "js", "fc-edges-status.js");

function load() {
	const context = {};
	vm.createContext(context);
	vm.runInContext(fs.readFileSync(SCRIPT, "utf8") + "\nthis.FcEdgesStatus = FcEdgesStatus;", context);
	return context.FcEdgesStatus._format;
}

const format = load();

test("the share of the machine is shown with the cores it is a share of", () => {
	const shown = format.cpu(0.385, 2);
	assert.strictEqual(shown.text, "38.5 % of 2 cores");
	assert.strictEqual(shown.title, "77.0 % of one core, as top shows this process");
});

test("one core is singular", () => {
	assert.strictEqual(format.cpu(0.5, 1).text, "50.0 % of 1 core");
});

test("a node before 2.16.0 sends no core count: the share alone", () => {
	assert.strictEqual(format.cpu(0.385, -1).text, "38.5 %");
	assert.strictEqual(format.cpu(0.385, undefined).text, "38.5 %");
});

test("an unknown load is a dash whatever the core count", () => {
	assert.strictEqual(format.cpu(-1, 2).text, "—");
	assert.strictEqual(format.cpu(undefined, 2).text, "—");
});
