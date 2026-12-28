// The status page (server/web/status.js) signed in, on a few stand-ins for the browser: elements
// in a tree, a keyboard focus that goes with the element it is on, and a server with one block.
//
//     node --test server        (from the repo root)
import { test } from "node:test";
import assert from "node:assert/strict";

class Node {
  parent = null;
}
class Element extends Node {
  constructor(tag) {
    super();
    Object.assign(this, { tag, attributes: {}, listeners: {}, children: [], style: { setProperty() {}, cssText: "" } });
  }
  setAttribute(name, value) { this.attributes[name] = String(value); }
  addEventListener(type, listener) { this.listeners[type] = listener; }
  append(...nodes) {
    for (const n of nodes) {
      if (n instanceof Node) n.parent = this;
      this.children.push(n);
    }
  }
  replaceChildren(...nodes) {
    for (const c of this.children) if (c instanceof Node) c.parent = null;
    this.children = [];
    this.append(...nodes);
    // What is taken off the page loses the keyboard.
    if (document.activeElement && !app.contains(document.activeElement)) document.activeElement = null;
  }
  get firstChild() { return this.children[0] ?? null; }
  get childNodes() { return this.children; }
  contains(el) {
    for (let n = el; n; n = n.parent) if (n === this) return true;
    return false;
  }
  get dataset() { return { key: this.attributes["data-key"] }; }
  matches() { return document.activeElement === this; } // :focus-visible, after a key
  focus() { document.activeElement = this; }
  all(test) { return [...(test(this) ? [this] : []), ...this.children.flatMap((c) => (c instanceof Element ? c.all(test) : []))]; }
  querySelector(selector) {
    const [, key] = /^\[data-key="(.+)"\]$/.exec(selector);
    return this.all((e) => e.attributes["data-key"] === key)[0] ?? null;
  }
  get text() { return this.children.map((c) => (c instanceof Element ? c.text : String(c))).join(""); }
}

const app = new Element("div");
const stored = new Map([["xrn.signedIn", "true"]]);
globalThis.Node = Node;
globalThis.CSS = { escape: (s) => s };
globalThis.document = {
  activeElement: null,
  createElement: (tag) => new Element(tag),
  createElementNS: (_, tag) => new Element(tag),
  createTextNode: (text) => text,
  getElementById: () => app,
};
globalThis.window = { addEventListener() {}, scrollY: 0, scrollTo() {}, history: { replaceState() {} } };
globalThis.location = { hash: "", href: "https://example.test/xrnrule/", pathname: "/xrnrule/", search: "" };
globalThis.localStorage = {
  getItem: (key) => stored.get(key) ?? null,
  setItem: (key, value) => stored.set(key, String(value)),
  removeItem: (key) => stored.delete(key),
};
let halfMinute; // the page's redraw
globalThis.setInterval = (run) => void (halfMinute = run);

const HABIT = { type: "CHECKLIST", requiredAmount: -1, unit: "ITEMS" };
const state = {
  zones: { phone: { zone: "UTC", atWall: 1 } },
  blocks: { b: { id: "b", name: "Feeds", enabled: true, mode: "HABIT", trigger: HABIT, reward: { unlockDurationMs: 300_000 }, targetSites: ["example.org"], devices: "BOTH", enforcementTier: "SOFT" } },
  items: {
    i1: { id: "i1", blockId: "b", order: 0, text: "Stretch", habitId: "h1", linkedDay: "TODAY", unitAmount: 0, done: false },
    i2: { id: "i2", blockId: "b", order: 1, text: "Wash up", habitId: null, done: false },
    i3: { id: "i3", blockId: "b", order: 2, text: "Read", habitId: null, done: true },
  },
};
const at = Date.now();
const answers = { state, icons: {}, limits: { limits: {} }, devices: { devices: { phone: at }, versions: {} }, usage: { usage: {}, names: {} }, events: { events: [{ t: "blocked", at: at - 60_000, dev: "phone", blocks: ["b"], site: "example.org" }] } };
globalThis.fetch = async (url) => {
  const path = new URL(url).pathname.split("/").pop();
  if (new URL(url).searchParams.has("wait")) return new Promise(() => {}); // nothing new to say
  return { status: 200, ok: true, headers: new Map(), json: async () => structuredClone(answers[path]) };
};

const settled = () => new Promise((resolve) => setTimeout(resolve, 5));
const { icon } = await import("./web/ui.js");
await import("./web/status.js");
await settled();

const only = (test, what) => {
  const found = app.all(test);
  assert.equal(found.length, 1, what);
  return found[0];
};
const rowOf = (label) => only((e) => String(e.className).startsWith("rrow") && e.text.includes(label), label);
const paths = (el) => el.all((e) => e.tag === "path").map((e) => e.attributes.d);
const TICK = paths(icon("task"))[0];

test("a linked habit has the habits' own mark, not a tick: the page can't know whether it's done", () => {
  const linked = rowOf("Stretch");
  assert.ok(!paths(linked).includes(TICK), "no tick beside it");
  assert.deepEqual(linked.all((e) => e.tag === "img").map((e) => e.attributes.src), ["xrnloop.svg"]);
  assert.equal(linked.all((e) => e.tag === "input").length, 0, "nor a ring, empty or filled");
  // What the shared state does say, the ring at the end of its row says.
  const ring = (label) => rowOf(label).all((e) => e.tag === "input")[0].attributes["aria-label"];
  assert.deepEqual([ring("Wash up"), ring("Read")], ["Not done", "Done"]);
});

test("the half-minute redraw leaves the keyboard where it was", async () => {
  const button = (text) => app.all((e) => e.tag === "button" && e.text === text)[0];
  const pressed = async (el) => {
    el.focus();
    el.listeners.click();
    await settled();
  };
  const on = (text) => assert.equal(document.activeElement?.text, text);

  await pressed(button("Insights"));
  on("Insights");
  const before = document.activeElement;
  await halfMinute();
  on("Insights");
  assert.notEqual(document.activeElement, before, "the one on the page now, not the one that went");

  // Insights is drawn anew at each choice on it, and whenever its figures change.
  await pressed(button("30 days"));
  on("30 days");
  const day = app.all((e) => e.className === "hday-head")[0];
  await pressed(day);
  assert.equal(document.activeElement.attributes["aria-expanded"], "false", "the day that was closed, to open it again");

  // Nothing had the keyboard, so nothing takes it.
  document.activeElement = null;
  await halfMinute();
  assert.equal(document.activeElement, null);
});
