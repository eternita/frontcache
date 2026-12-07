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
 * Loads fc-dashboard.js outside a browser so it can be tested.
 *
 * The file is a browser script, not a module: one IIFE assigned to a global `var FcDashboard`. So it
 * is read and evaluated with the globals it touches stubbed - `window` (console, for warnOnce),
 * `EventSource` (a panel opens one, and the tests hand it frames through onFrame instead), and
 * `document`, as a small fake DOM: enough of one for a StreamPanel to draw its cards into, so a test
 * can walk what the realtime page would show. Not a browser - no layout, no CSS; a test that needs the
 * stylesheet reads fc-dashboard.css as text.
 */
const fs = require("node:fs");
const path = require("node:path");

const STATIC = path.join(__dirname, "..", "..", "main", "webapp", "WEB-INF", "static");
const SCRIPT = path.join(STATIC, "js", "fc-dashboard.js");
const STYLESHEET = path.join(STATIC, "css", "fc-dashboard.css");

const warnings = [];

class FakeNode {

	constructor(tag) {
		this.tagName = String(tag).toUpperCase();
		this.children = [];
		this.parentNode = null;
		this.attributes = {};
		this.className = "";
		this.title = "";
		this.text = "";
		const properties = {};
		this.style = { setProperty(name, value) { properties[name] = String(value); }, getPropertyValue(name) { return properties[name]; } };
	}

	get textContent() {
		return this.text + this.children.map((child) => child.textContent).join("");
	}

	set textContent(value) {
		this.children.forEach((child) => { child.parentNode = null; });
		this.children = [];
		this.text = value === undefined || value === null ? "" : String(value);
	}

	appendChild(child) {
		return this.insertBefore(child, null);
	}

	insertBefore(child, reference) {
		if (child.parentNode)
			child.parentNode.removeChild(child);
		const at = reference ? this.children.indexOf(reference) : -1;
		if (at < 0)
			this.children.push(child);
		else
			this.children.splice(at, 0, child);
		child.parentNode = this;
		return child;
	}

	removeChild(child) {
		const at = this.children.indexOf(child);
		if (at >= 0)
			this.children.splice(at, 1);
		child.parentNode = null;
		return child;
	}

	setAttribute(name, value) { this.attributes[name] = String(value); }
	getAttribute(name) { return Object.prototype.hasOwnProperty.call(this.attributes, name) ? this.attributes[name] : null; }
	addEventListener() {}

	/** className for an HTML element; an SVG element's class is an attribute (fc-dashboard.js's svg()). */
	hasClass(name) {
		return (String(this.className) + " " + (this.getAttribute("class") || "")).split(/\s+/).indexOf(name) >= 0;
	}

	/** Every descendant with this class, in document order. */
	findAll(className) {
		const found = [];
		const walk = (node) => {
			if (node.hasClass && node.hasClass(className))
				found.push(node);
			(node.children || []).forEach(walk);
		};
		this.children.forEach(walk);
		return found;
	}

	find(className) {
		return this.findAll(className)[0] || null;
	}
}

class FakeText {
	constructor(text) { this.text = String(text); this.children = []; this.parentNode = null; }
	get textContent() { return this.text; }
}

// warnOnce guards on window.console and then calls the global console.warn - the same object in a
// browser. Capture it there.
global.window = { console: console, setInterval: () => 0 };

const realWarn = console.warn;
console.warn = (message) => { warnings.push(String(message)); };
void realWarn;
global.document = {
	createElement: (tag) => new FakeNode(tag),
	createElementNS: (namespace, tag) => new FakeNode(tag),
	createTextNode: (text) => new FakeText(text)
};
global.EventSource = class { addEventListener() {} };

eval(fs.readFileSync(SCRIPT, "utf8"));

module.exports = {
	internals: FcDashboard._internals, FcDashboard: FcDashboard, warnings,
	newContainer: () => new FakeNode("div"),
	stylesheet: () => fs.readFileSync(STYLESHEET, "utf8")
};
