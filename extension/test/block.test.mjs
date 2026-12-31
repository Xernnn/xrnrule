// block.js, the page a blocked site turns into, against a stubbed page and background.
// Run: node --test extension/test
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import vm from "node:vm";

const read = (name) => readFileSync(new URL(`../${name}`, import.meta.url), "utf8");

/**
 * block.js opened at [url], with xrnrule answering every beat with [verdict]. [android]: in the
 * phone's browser; [answer]: xrnrule's own answer to the served page (null: it doesn't answer).
 */
function blockPage(url, verdict, { android = false, answer = verdict, framed = false, storage, engine } = {}) {
  const u = new URL(url);
  const elements = {};
  const element = (id) => (elements[id] ??= {
    id, textContent: "", hidden: false, href: "",
    classList: { toggle() {}, add() {}, remove() {} },
    addEventListener() {},
  });
  const replaced = [];
  const asked = [];
  const bodyClasses = new Set();
  const sandbox = {
    URL, URLSearchParams, console, sessionStorage: storage,
    navigator: { userAgent: android ? "Mozilla/5.0 (Linux; Android 15) Mobile" : "Mozilla/5.0 (X11; Linux x86_64)" },
    document: {
      body: { classList: { toggle: (c, on) => (on ? bodyClasses.add(c) : bodyClasses.delete(c)) } },
      title: "", visibilityState: "visible", hasFocus: () => true,
      getElementById: element, addEventListener() {},
    },
    window: { addEventListener() {}, close() {} },
    history: { length: 1, back() {} },
    location: { href: url, origin: u.origin, protocol: u.protocol, search: u.search, hash: u.hash, replace: (to) => { replaced.push(to); } },
    setInterval: () => 0, setTimeout: () => 0, clearTimeout() {},
    chrome: { runtime: { sendMessage: (msg, reply) => { if (msg.type === "engine") return reply(engine); asked.push(msg); reply(verdict); }, lastError: undefined } },
    // Answered at once, as a then() chain: what follows runs in the same turn as the await below.
    fetch: (...call) => (asked.push(call), answer ? { then: (f) => ({ then: (g) => g(f({ ok: true, json: () => answer })) }) } : { then: () => ({ then: (_g, h) => h(new Error("refused")) }) }),
  };
  sandbox.self = sandbox;
  sandbox.window.top = framed ? { someone: "else" } : sandbox.window;
  vm.runInNewContext(read("shared.js"), sandbox);
  vm.runInNewContext(read("block.js"), sandbox);
  return { replaced, elements, bodyClasses, asked };
}

const PAGE = "chrome-extension://test/block.html";

test("once the site opens again, the block page goes back where it came from", () => {
  const back = "https://m.example.com/watch?v=1";
  const p = blockPage(`${PAGE}?site=example.com#${back}`, { blocked: false });
  assert.deepEqual(p.replaced, [back]);
});

test("the block page only goes back to the site it stands in for, not anywhere it was given", () => {
  // block.html is open to every site (web_accessible_resources), so any page could send a
  // visitor through it to an address of its choosing, from the extension's own origin.
  for (const elsewhere of ["https://phish.example/login", "https://example.com.phish.example/", "javascript:alert(1)"]) {
    const p = blockPage(`${PAGE}?site=example.com#${elsewhere}`, { blocked: false });
    assert.deepEqual(p.replaced, [], elsewhere);
    assert.equal(p.elements.title.textContent, "example.com is open again");
  }
  // A rule on a path stands in for that site too.
  assert.deepEqual(blockPage(`${PAGE}?site=example.com%2Fshorts#https://www.example.com/shorts/1`, { blocked: false }).replaced, ["https://www.example.com/shorts/1"]);
});

test("a block page in another page's frame tells xrnrule nothing", () => {
  // block.html is open to every site (web_accessible_resources). Framed out of sight by any page,
  // it beat as the stand-in for whatever ?site= said, so that site was "in front" and a wait
  // timer on it (I4) ran with nobody on the block page.
  const p = blockPage(`${PAGE}?site=example.com#https://example.com/`, { blocked: true }, { framed: true });
  assert.deepEqual(p.asked, []);
  assert.deepEqual(p.replaced, []);
  const own = blockPage(`${PAGE}?site=example.com#https://example.com/`, { blocked: true });
  assert.equal(own.asked.length, 1, "in its own tab it does");
});

test("served, the page follows only a block page on its own address", () => {
  // Served by xrnrule on the phone, the page went to whatever block page the answer named. Were
  // another app holding the port while xrnrule was down, it could send the tab anywhere.
  const served = "http://127.0.0.1:47321/block?site=youtube.com#https://m.youtube.com/";
  const elsewhere = blockPage(served, null, { answer: { site: "youtube.com", blocked: true, page: "https://phish.example/block" } });
  assert.deepEqual(elsewhere.replaced, []);
  const own = blockPage(served, null, { answer: { site: "youtube.com", blocked: true, page: "http://127.0.0.1:47321/other" } });
  assert.equal(own.replaced.length, 1);
  assert.match(own.replaced[0], /^http:\/\/127\.0\.0\.1:47321\/other/);
});

test("the letter's square is xrnrule's tile, and its white letter reaches 3:1 for large text", () => {
  const tile = read("icons/icon.svg").match(/<rect [^>]*fill="(#[0-9A-Fa-f]{6})"/)[1].toLowerCase();
  const brand = read("page.css").match(/--brand:\s*(#[0-9a-fA-F]{6})/)[1].toLowerCase();
  assert.equal(brand, tile);
  const lum = (hex) => [1, 3, 5].map((i) => parseInt(hex.slice(i, i + 2), 16) / 255)
    .map((c) => (c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4))
    .reduce((sum, c, i) => sum + c * [0.2126, 0.7152, 0.0722][i], 0);
  assert.match(read("page.css"), /\.shield \.pic \{[^}]*font-size: 34px[^}]*color: #fff|\.shield \.pic \{[^}]*color: #fff[^}]*font-size: 34px/);
  assert.ok(1.05 / (lum(brand) + 0.05) >= 3);
});

test("on the phone, under xrnrule's own block screen, the page is only a backdrop", () => {
  // 2026-11-24: Quetta showed the overlay and, behind it, this page saying it all again in
  // another look. Served by xrnrule on Android, it now shows only its tile while xrnrule answers.
  const served = "http://127.0.0.1:47321/block?site=youtube.com#https://m.youtube.com/";
  const blocked = { site: "youtube.com", blocked: true, back: "Back at 14:00", why: "Blocked hours" };
  assert.ok(blockPage(served, blocked, { android: true }).bodyClasses.has("backdrop"));
  const unanswered = blockPage(served, blocked, { android: true, answer: null });
  assert.ok(!unanswered.bodyClasses.has("backdrop"), "with no block screen over it, it says so itself");
  assert.equal(unanswered.elements.why.textContent, "xrnrule offline");
  assert.ok(!blockPage(`${PAGE}?site=youtube.com`, blocked, { android: true }).bodyClasses.has("backdrop"), "the extension's own copy is for when xrnrule doesn't answer");
  assert.ok(!blockPage(served, blocked).bodyClasses.has("backdrop"), "the laptop has no block screen over it");
});

test("I56: refused for not being paired, the page says so and leads to where Pair is, not \"offline\"", () => {
  const url = `${PAGE}?site=example.com#https://example.com/`;
  const p = blockPage(url, { site: "example.com", blocked: true, offline: true, unpaired: true }, { engine: "http://127.0.0.1:47321" });
  assert.equal(p.elements.why.textContent, "This browser isn't paired");
  assert.equal(p.elements.open.hidden, false);
  assert.equal(p.elements.open.href, "http://127.0.0.1:47321/#settings");
  const off = blockPage(url, { site: "example.com", blocked: true, offline: true, unpaired: false }, { engine: "http://127.0.0.1:47321" });
  assert.equal(off.elements.why.textContent, "xrnrule offline");
  assert.equal(off.elements.open.hidden, true, "nothing to open while it doesn't answer");
});

test("served, the page reports as xrnrule's own page, never as the extension (I56)", () => {
  // /ext/heartbeat takes only the extension's signed calls; the served page has no key and is
  // no extension. It says only what it stands in for, on its own door.
  const served = "http://127.0.0.1:47321/block?site=youtube.com#https://m.youtube.com/";
  const p = blockPage(served, null, { answer: { site: "youtube.com", blocked: true } });
  const [url, init] = p.asked[0];
  assert.equal(url, "/block/beat");
  assert.equal(init.method, "POST");
  assert.deepEqual(JSON.parse(init.body), { host: "youtube.com", focused: true, standIn: true });
  assert.ok(!("X-Xrnrule-Key" in init.headers));
});

test("sent right back by a browser that hasn't heard, the page waits before trying again", () => {
  const kept = {};
  const storage = { getItem: (k) => kept[k] ?? null, setItem: (k, v) => { kept[k] = v; } };
  const back = "https://example.com/";
  const load = () => blockPage(`${PAGE}?site=example.com#${back}`, { blocked: false }, { storage }).replaced;
  assert.deepEqual(load(), [back]);
  assert.deepEqual(load(), [], "a moment later: not in a loop");
  kept.returned = JSON.stringify({ url: back, at: Date.now() - 2500 });
  assert.deepEqual(load(), [back]);
});

test("under a block on everything, the page stands in for the site the tab was going to (I70)", () => {
  const back = "https://www.example.com/a?b=1";
  const shut = blockPage(`${PAGE}?site=*#${back}`, { blocked: true });
  assert.equal(shut.elements.title.textContent, "example.com is blocked");
  assert.equal(shut.asked[0].host, "example.com");
  assert.deepEqual(blockPage(`${PAGE}?site=*#${back}`, { blocked: false }).replaced, [back]);
});
