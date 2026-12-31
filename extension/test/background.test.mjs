// background.js against an xrnrule that takes the call and never answers: stopped (kill -STOP) or
// hung. Its port still accepts, so only a time limit on the call tells it from one answering
// slowly. Run: node --test extension/test
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import vm from "node:vm";

const read = (name) => readFileSync(new URL(`../${name}`, import.meta.url), "utf8");

/** A chrome.* where every call resolves to nothing and every event takes listeners. */
function fakeChrome(overrides) {
  const stub = (path) => new Proxy(function () {}, {
    get: (_t, key) => {
      const name = `${path}.${String(key)}`;
      if (key === "then") return undefined;
      return Object.hasOwn(overrides, name) ? overrides[name] : stub(name);
    },
    apply: () => Promise.resolve(path.endsWith("query") || path.endsWith("Rules") ? [] : {}),
  });
  return stub("chrome");
}

const settle = () => new Promise((resolve) => setImmediate(resolve));

/** chrome.storage.local.get: one key or a list of them. */
const pick = (stored, keys) => Object.fromEntries([keys].flat().filter((k) => k in stored).map((k) => [k, stored[k]]));

test("an xrnrule that never answers is unreachable, and a minute on everything with a rule is blocked", { timeout: 5000 }, async () => {
  let now = 1_800_000_000_000;
  const timers = [];
  // The last rules xrnrule sent: nothing blocked yet, reddit.com has a limit.
  const stored = { rules: { v: "1", blocked: [], watched: [{ domain: "reddit.com", except: [] }] } };
  const written = [];
  const sandbox = {
    URL, console, AbortController,
    Date: class extends Date { static now() { return now; } },
    // Takes the call, never answers: only giving up ends it.
    fetch: (_url, { signal } = {}) => new Promise((_resolve, reject) => signal?.addEventListener("abort", () => reject(new Error("aborted")))),
    setTimeout: (fn, ms) => timers.push({ fn, ms }),
    clearTimeout: () => {},
  };
  sandbox.self = sandbox;
  sandbox.chrome = fakeChrome({
    "chrome.runtime.getURL": (p) => `chrome-extension://test/${p}`,
    "chrome.runtime.getManifest": () => ({ version: "0" }),
    "chrome.management.getSelf": async () => ({ installType: "normal" }),
    "chrome.storage.local.get": async (keys) => pick(stored, keys),
    "chrome.storage.local.set": async (values) => { Object.assign(stored, values); },
    "chrome.storage.local.remove": async (key) => { delete stored[key]; },
    "chrome.declarativeNetRequest.getSessionRules": async () => [],
    "chrome.declarativeNetRequest.updateSessionRules": async ({ addRules }) => { written.push(addRules); },
  });
  vm.runInNewContext(read("shared.js"), sandbox);
  vm.runInNewContext(read("background.js"), sandbox);
  const limit = sandbox.Xrn.CALL_TIMEOUT_MS;

  /** One rule fetch, xrnrule never answering: given up once it has waited its limit. */
  async function refreshWhileHung() {
    timers.length = 0;
    const done = sandbox.refreshRules();
    await settle();
    const giveUp = timers.find((t) => t.ms === limit);
    assert.ok(giveUp, "a call to xrnrule has a time limit");
    giveUp.fn();
    await done;
    await settle();
  }

  await refreshWhileHung();
  assert.equal(stored.offlineSince, now, "unreachable from the first call it didn't answer");
  assert.ok(!written.flat().some((r) => r.condition.requestDomains.includes("reddit.com")), "not yet a minute");

  now += sandbox.Xrn.FAIL_CLOSED_MS;
  await refreshWhileHung();
  assert.ok(written.at(-1).some((r) => r.condition.requestDomains.includes("reddit.com")), "a minute on, everything with a rule");
});

/** background.js loaded with xrnrule answering every call at once; [overrides] add to chrome.*. */
function answering(overrides = {}) {
  const urls = [];
  const bodies = [];
  const stored = {};
  const sandbox = {
    URL, console, AbortController, setTimeout, clearTimeout,
    fetch: async (url, init) => {
      urls.push(String(url));
      bodies.push(init?.body ? JSON.parse(init.body) : null);
      return { ok: true, json: async () => ({ v: "1", blocked: [], watched: [] }) };
    },
  };
  sandbox.self = sandbox;
  sandbox.chrome = fakeChrome({
    "chrome.runtime.getURL": (p) => `chrome-extension://test/${p}`,
    "chrome.runtime.getManifest": () => ({ version: "0" }),
    "chrome.management.getSelf": async () => ({ installType: "normal" }),
    "chrome.storage.local.get": async (keys) => pick(stored, keys),
    "chrome.storage.local.set": async (values) => { Object.assign(stored, values); },
    "chrome.storage.local.remove": async (key) => { delete stored[key]; },
    ...overrides,
  });
  vm.runInNewContext(read("shared.js"), sandbox);
  vm.runInNewContext(read("background.js"), sandbox);
  return { sandbox, urls, bodies, stored };
}

test("a page in a private window says so, for the laptop to leave its site out of screen time", async () => {
  const messages = [];
  const bg = answering({ "chrome.runtime.onMessage.addListener": (fn) => { messages.push(fn); } });
  const [onMessage] = messages;
  const heartbeats = () => bg.bodies.filter((_b, i) => bg.urls[i].endsWith("/ext/heartbeat"));
  // What the private tab is comes from the browser (the sender's tab), not from the page's message.
  await new Promise((resolve) => onMessage({ type: "beat", host: "example.com", focused: true, inPrivate: false }, { tab: { id: 1, incognito: true } }, resolve));
  await new Promise((resolve) => onMessage({ type: "beat", host: "example.org", focused: true, inPrivate: true }, { tab: { id: 2, incognito: false } }, resolve));
  assert.deepEqual(heartbeats().map((b) => [b.host, b.inPrivate]), [["example.com", true], ["example.org", false]]);
});

test("every rule fetch says whether a window the extension can see has focus (I49)", async () => {
  // A private window it may not run in, or another profile's, is in front when none has: the
  // laptop then treats the window in front as the extension being off.
  let focused = false;
  const bg = answering({ "chrome.windows.getLastFocused": async () => ({ id: 1, focused }) });
  await bg.sandbox.refreshRules();
  assert.ok(bg.urls.some((u) => u.endsWith("/ext/rules?focused=0")), bg.urls.join(" "));
  // The new tab page, about:addons, xrnrule's block page: no content script, but its own window.
  focused = true;
  await bg.sandbox.refreshRules();
  assert.ok(bg.urls.at(-1).endsWith("/ext/rules?focused=1"), bg.urls.at(-1));

  // Only private windows open: no window it can see at all, so none has focus.
  const none = answering({ "chrome.windows.getLastFocused": async () => { throw new Error("No last-focused window"); } });
  await none.sandbox.refreshRules();
  assert.ok(none.urls.at(-1).endsWith("/ext/rules?focused=0"), none.urls.at(-1));

  // A browser that can't say (no windows API) says nothing, which xrnrule takes as before.
  const blind = answering({ "chrome.windows.getLastFocused": undefined });
  await blind.sandbox.refreshRules();
  assert.ok(blind.urls.at(-1).endsWith("/ext/rules"), blind.urls.at(-1));
});

test("the rules alarm is made only when it isn't there, so a start of the worker doesn't put the poll off", async () => {
  const created = [];
  const create = (name) => { created.push(name); };
  // Already there, a minute after the last poll: a new start of the worker keeps it.
  answering({ "chrome.alarms.get": async (name) => (name === "rules" ? { name, periodInMinutes: 1 } : undefined), "chrome.alarms.create": create });
  await settle();
  assert.deepEqual(created, []);
  // None yet (just installed, or dropped at a browser restart): it's made.
  answering({ "chrome.alarms.get": async () => undefined, "chrome.alarms.create": create });
  await settle();
  assert.deepEqual(created, ["rules"]);
});

test("setPort and checkUpdate are taken from the extension's own pages only, not a content script", async () => {
  const listeners = [];
  const bg = answering({ "chrome.runtime.onMessage.addListener": (fn) => { listeners.push(fn); } });
  const [onMessage] = listeners;
  const page = { id: "test", tab: { id: 7 }, frameId: 0, url: "https://evil.example/" };
  let replied = false;
  assert.equal(onMessage({ type: "setPort", port: 9999 }, page, () => { replied = true; }), false);
  assert.equal(onMessage({ type: "checkUpdate" }, page, () => { replied = true; }), false);
  await settle();
  assert.equal(bg.stored.port, undefined, "the port stays");
  assert.equal(replied, false);
  // A page's content script still reports the site in front.
  assert.ok(await new Promise((resolve) => onMessage({ type: "beat", host: "example.com", focused: true }, page, resolve)));
  // The options page, in a tab of its own, may.
  const options = { id: "test", tab: { id: 8 }, url: "chrome-extension://test/options.html" };
  await new Promise((resolve) => onMessage({ type: "setPort", port: 9999 }, options, resolve));
  assert.equal(bg.stored.port, 9999);
});

test("without its site access the extension says nothing to xrnrule, so xrnrule takes the browser as one without it (I49)", async () => {
  // Chromium's "Site access: on specific sites" with only xrnrule's address, or Zen's https://*/*
  // switched off: no content script runs and no redirect applies, yet the worker still reached
  // xrnrule every minute, and on the laptop and the phone alike that is the extension being here.
  let granted = false;
  const asked = [];
  const added = [];
  const messages = [];
  const bg = answering({
    "chrome.permissions.contains": async ({ origins }) => { asked.push([...origins]); return granted; },
    "chrome.permissions.onAdded.addListener": (fn) => { added.push(fn); },
    "chrome.runtime.onMessage.addListener": (fn) => { messages.push(fn); },
    "chrome.windows.getLastFocused": async () => ({ id: 1, focused: true }),
  });
  await settle();
  assert.ok(asked.length, "read at start-up");
  assert.deepEqual(asked[0], JSON.parse(read("manifest.json")).host_permissions);
  const [onMessage] = messages;
  const page = { id: "test", tab: { id: 7 }, frameId: 0, url: "http://example.com/" };
  const ask = (msg) => new Promise((resolve) => onMessage(msg, page, resolve));

  await bg.sandbox.refreshRules();
  const beat = await ask({ type: "beat", host: "example.com", focused: true });
  const check = await ask({ type: "check", host: "example.com" });
  await settle();
  assert.deepEqual(bg.urls, [], "no rule fetch, heartbeat or check");
  assert.equal(beat.access, false);
  assert.equal(check.access, false);

  // Given back: xrnrule hears from it at once, not at the next poll.
  granted = true;
  for (const fn of added) fn({ origins: ["https://*/*"] });
  await settle();
  await settle();
  assert.ok(bg.urls.some((u) => u.endsWith("/ext/rules?focused=1")), bg.urls.join(" "));
  await ask({ type: "beat", host: "example.com", focused: true });
  assert.ok(bg.urls.some((u) => u.endsWith("/ext/heartbeat")), bg.urls.join(" "));
});

/**
 * background.js with xrnrule refusing the connection while [down] says so, answering at once
 * otherwise, under a clock the test moves; reddit.com has a limit and nothing is blocked yet.
 */
function sometimesDown() {
  const clock = { now: 1_800_000_000_000, down: false };
  const stored = {};
  const written = [];
  const rules = { v: "1", blocked: [], watched: [{ domain: "reddit.com", except: [] }] };
  const sandbox = {
    URL, console, AbortController, setTimeout, clearTimeout,
    Date: class extends Date { static now() { return clock.now; } },
    fetch: async () => {
      if (clock.down) throw new Error("connection refused");
      return { ok: true, json: async () => structuredClone(rules) };
    },
  };
  sandbox.self = sandbox;
  sandbox.chrome = fakeChrome({
    "chrome.runtime.getURL": (p) => `chrome-extension://test/${p}`,
    "chrome.runtime.getManifest": () => ({ version: "0" }),
    "chrome.management.getSelf": async () => ({ installType: "normal" }),
    "chrome.storage.local.get": async (keys) => pick(stored, keys),
    "chrome.storage.local.set": async (values) => { Object.assign(stored, values); },
    "chrome.storage.local.remove": async (key) => { delete stored[key]; },
    "chrome.declarativeNetRequest.getSessionRules": async () => [],
    "chrome.declarativeNetRequest.updateSessionRules": async ({ addRules }) => { written.push(addRules); },
  });
  vm.runInNewContext(read("shared.js"), sandbox);
  vm.runInNewContext(read("background.js"), sandbox);
  const refresh = async () => {
    await sandbox.refreshRules();
    for (let i = 0; i < 5; i++) await settle();
  };
  const failingClosed = () => (written.at(-1) ?? []).some((r) => r.condition.requestDomains.includes("reddit.com"));
  return { clock, stored, refresh, failingClosed };
}

test("stops shorter than a minute add up: a minute of them in all blocks everything with a rule (I48)", async () => {
  // Stopped for 50 s, let answer once, stopped again: each answer started the minute over, so
  // limited sites stayed open through the stops, and none of that time was counted.
  const bg = sometimesDown();
  await bg.refresh();
  bg.clock.down = true;
  await bg.refresh();
  bg.clock.now += 50_000;
  await bg.refresh();
  assert.equal(bg.failingClosed(), false, "50 s gone");
  bg.clock.down = false;
  await bg.refresh(); // one answer
  assert.equal(bg.failingClosed(), false, "answering: what's blocked now");
  bg.clock.now += 1_000;
  bg.clock.down = true;
  await bg.refresh();
  bg.clock.now += 10_000;
  await bg.refresh();
  assert.equal(bg.failingClosed(), true, "50 s and 10 s: a minute in all");
});

test("the clock set back while xrnrule is gone is past the minute, not short of it", async () => {
  // Date.now() - offlineSince went negative, so it stayed "under a minute" until the clock
  // caught up, and with the daemon stopped its own clock guard (I54) can't help.
  const bg = sometimesDown();
  await bg.refresh();
  bg.clock.down = true;
  await bg.refresh();
  assert.equal(bg.failingClosed(), false);
  bg.clock.now -= 3_600_000;
  await bg.refresh();
  assert.equal(bg.failingClosed(), true);
});

test("a worker started while xrnrule has been gone a minute never puts the narrower list back (I48)", async () => {
  // The worker comes and goes. Started again, its first word from xrnrule's silence came before
  // the stored silence was read: the redirects went back to only what was blocked, and the page
  // asking was told it wasn't blocked, until the next beat or poll.
  const now = 1_800_000_000_000;
  const stored = {
    rules: { v: "1", blocked: [], watched: [{ domain: "reddit.com", except: [] }] },
    offlineSince: now - 120_000, offlineMs: 0, offlineFrom: now - 120_000,
  };
  const written = [];
  const messages = [];
  const sandbox = {
    URL, console, AbortController, setTimeout, clearTimeout,
    Date: class extends Date { static now() { return now; } },
    fetch: async () => { throw new Error("connection refused"); },
  };
  sandbox.self = sandbox;
  sandbox.chrome = fakeChrome({
    "chrome.runtime.getURL": (p) => `chrome-extension://test/${p}`,
    "chrome.runtime.getManifest": () => ({ version: "0" }),
    "chrome.runtime.onMessage.addListener": (fn) => { messages.push(fn); },
    "chrome.management.getSelf": async () => ({ installType: "normal" }),
    // Read from disk: a moment later than the rest.
    "chrome.storage.local.get": async (keys) => { await settle(); return pick(stored, keys); },
    "chrome.storage.local.set": async (values) => { Object.assign(stored, values); },
    "chrome.storage.local.remove": async (key) => { delete stored[key]; },
    "chrome.declarativeNetRequest.getSessionRules": async () => [],
    "chrome.declarativeNetRequest.updateSessionRules": async ({ addRules }) => { written.push(addRules); },
  });
  vm.runInNewContext(read("shared.js"), sandbox);
  vm.runInNewContext(read("background.js"), sandbox);
  const [onMessage] = messages;
  const page = { id: "test", tab: { id: 7 }, frameId: 0, url: "https://reddit.com/" };
  const verdict = await new Promise((resolve) => onMessage({ type: "beat", host: "reddit.com", focused: true }, page, resolve));
  for (let i = 0; i < 10; i++) await settle();
  assert.equal(verdict.blocked, true, "the page asking is blocked");
  assert.ok(written.length, "the redirects were written");
  for (const rules of written) {
    assert.ok(rules.some((r) => r.condition.requestDomains.includes("reddit.com")), "never the narrower list");
  }
});

test("the browser hearing a tab is told to that tab's page, which can't hear an inner frame itself (I47)", async () => {
  const updated = [];
  const told = [];
  answering({
    "chrome.tabs.onUpdated.addListener": (fn) => { updated.push(fn); },
    "chrome.tabs.sendMessage": async (tabId, msg, options) => { told.push([tabId, msg, options]); },
  });
  const fire = (id, info, tab) => updated.forEach((fn) => fn(id, info, { id, active: false, ...tab }));
  fire(7, { audible: true }, { audible: true, mutedInfo: { muted: false } });
  fire(8, { audible: true }, { audible: true, mutedInfo: { muted: true } }); // muted: nothing heard
  fire(7, { title: "x" }, { audible: true });
  fire(7, { audible: false }, { audible: false });
  await settle();
  assert.deepEqual(told.map(([id, msg]) => [id, msg.type, msg.audible]), [[7, "audible", true], [8, "audible", false], [7, "audible", false]]);
  assert.equal(told[0][2]?.frameId, 0);
});

test("only xrnrule's own address is left out; any other page on this computer is a site", async () => {
  // Every port of 127.0.0.1 and localhost was skipped: an update put no script in a game or a
  // video server run there, and the manifest kept it out of them for good.
  const messages = [];
  const installed = [];
  const injected = [];
  const moved = [];
  const tabs = [
    { id: 1, url: "http://127.0.0.1:47321/" },
    { id: 2, url: "http://localhost:47321/block?site=x" },
    { id: 3, url: "http://localhost:3000/play" },
    { id: 4, url: "http://127.0.0.1:8096/web" },
  ];
  const bg = answering({
    "chrome.runtime.onMessage.addListener": (fn) => { messages.push(fn); },
    "chrome.runtime.onInstalled.addListener": (fn) => { installed.push(fn); },
    "chrome.tabs.query": async () => tabs,
    "chrome.tabs.get": async (id) => tabs.find((t) => t.id === id),
    "chrome.tabs.update": async (id) => { moved.push(id); },
    "chrome.scripting.executeScript": async ({ target }) => { injected.push(target.tabId); },
  });
  const [onMessage] = messages;
  const heartbeats = () => bg.bodies.filter((_b, i) => bg.urls[i].endsWith("/ext/heartbeat"));
  const beatFrom = (url) => new Promise((resolve) => onMessage({ type: "beat", host: bg.sandbox.Xrn.locationOf(url), focused: true }, { tab: { id: 9 }, frameId: 0, url }, resolve));
  assert.equal((await beatFrom("http://127.0.0.1:47321/")).engine, true);
  assert.equal((await beatFrom("http://localhost:47321/block?site=x")).engine, true);
  assert.equal(heartbeats().length, 0, "xrnrule's own pages are no site in front");
  await beatFrom("http://localhost:3000/play");
  await beatFrom("http://127.0.0.1:8096/web");
  assert.deepEqual(heartbeats().map((b) => b.host), ["localhost/play", "127.0.0.1/web"]);
  // Another port set in the options: that one is xrnrule's, 47321 is a site.
  bg.stored.port = 47400;
  assert.equal((await beatFrom("http://127.0.0.1:47400/")).engine, true);
  await beatFrom("http://127.0.0.1:47321/");
  assert.equal(heartbeats().at(-1).host, "127.0.0.1");
  delete bg.stored.port;
  // An update puts the new copy in every page but xrnrule's own.
  for (const fn of installed) await fn({ reason: "update" });
  await settle();
  assert.deepEqual(injected, [3, 4]);
  // A rule blocking 127.0.0.1 moves its open tabs, never xrnrule's own pages.
  bg.sandbox.sent = { v: "2", blocked: [{ domain: "127.0.0.1" }, { domain: "localhost" }], watched: [] };
  await vm.runInContext("applyRules((rulesCache = sent))", bg.sandbox);
  for (let i = 0; i < 10; i++) await settle();
  assert.deepEqual(moved, [3, 4]);
});

// ---- pairing (I56) ---------------------------------------------------------------------------

import { createHmac } from "node:crypto";

const ENGINE = "http://127.0.0.1:47321";
const KEY = `00112233aabbccdd.${"0123456789abcdef".repeat(4)}`;

/**
 * background.js with xrnrule answering through [answer] (url, init) → { status, body }, the
 * extension holding [stored] in storage; listeners on tabs.onUpdated and calls of tabs.update
 * and action.setTitle are kept.
 */
function withEngine(answer, stored = {}, overrides = {}) {
  const calls = [];
  const onUpdated = [];
  const updated = [];
  const titles = [];
  const sandbox = {
    URL, console, AbortController, setTimeout, clearTimeout, TextEncoder, crypto: globalThis.crypto,
    fetch: async (url, init) => {
      calls.push({ url: String(url), init });
      const { status = 200, body = { v: "1", blocked: [], watched: [] } } = answer(String(url), init) ?? {};
      return { ok: status >= 200 && status < 300, status, json: async () => body };
    },
  };
  sandbox.self = sandbox;
  sandbox.chrome = fakeChrome({
    "chrome.runtime.getURL": (p) => `chrome-extension://test/${p}`,
    "chrome.runtime.getManifest": () => ({ version: "0" }),
    "chrome.management.getSelf": async () => ({ installType: "normal" }),
    "chrome.storage.local.get": async (keys) => pick(stored, keys),
    "chrome.storage.local.set": async (values) => { Object.assign(stored, values); },
    "chrome.storage.local.remove": async (key) => { delete stored[key]; },
    "chrome.tabs.onUpdated.addListener": (fn) => { onUpdated.push(fn); },
    "chrome.tabs.update": async (id, props) => { updated.push([id, props.url]); },
    "chrome.action.setTitle": ({ title }) => { titles.push(title); },
    ...overrides,
  });
  vm.runInNewContext(read("shared.js"), sandbox);
  vm.runInNewContext(read("background.js"), sandbox);
  return { sandbox, calls, onUpdated, updated, titles, stored };
}

/** Until [ok] holds, or 2 s: signing is real work off the main thread, not a microtask. */
async function until(ok) {
  for (const end = Date.now() + 2000; !ok() && Date.now() < end;) await new Promise((resolve) => setTimeout(resolve, 5));
}

/** Whether [header] signs [call] with [key], as xrnrule checks it. */
function signedWith(key, call) {
  const [id, secret] = key.split(".");
  const [hid, ts, mac] = call.init.headers["X-Xrnrule-Key"].split(".");
  const target = call.url.slice(ENGINE.length);
  const want = createHmac("sha256", secret).update(`${id}\n${ts}\n${call.init.method}\n${target}\n${call.init.body ?? ""}`).digest("hex");
  return hid === id && mac === want;
}

test("I56: paired, every call is signed with the key, and the secret itself never goes with one", async () => {
  const bg = withEngine(() => ({}), { pairKey: KEY });
  await bg.sandbox.refreshRules();
  const secret = KEY.split(".")[1];
  assert.ok(bg.calls.length >= 1);
  for (const call of bg.calls) {
    assert.ok(signedWith(KEY, call), call.url);
    assert.ok(!JSON.stringify([call.url, call.init.headers, call.init.body]).includes(secret), "the secret stays here");
  }
  // Not yet paired: no key, nothing to sign with (an xrnrule still in its grace period takes it).
  const unpaired = withEngine(() => ({}));
  await unpaired.sandbox.refreshRules();
  assert.ok(unpaired.calls.every((c) => !("X-Xrnrule-Key" in c.init.headers)));
});

test("I56: a page with an apostrophe in its address is asked about like any other, paired", async () => {
  // As the browser sends a call: what it writes otherwise ("'" as %27 in a query) is what arrives.
  const arrived = (url, init) => ({ url: ENGINE + new URL(url).pathname + new URL(url).search, init });
  const bg = withEngine((url, init) => (signedWith(KEY, arrived(url, init)) ? {} : { status: 401, body: { error: "not paired" } }), { pairKey: KEY });
  await bg.sandbox.refreshRules();
  for (const page of ["example.com/it's", "example.com/a'b/c(1)*!~", "example.com/caf%C3%A9 & more"]) {
    await vm.runInContext(`call("/ext/check?host=" + encodeURIComponent(${JSON.stringify(page)}))`, bg.sandbox);
  }
  assert.ok(!bg.titles.includes("xrnrule: not paired"), "never taken for unpaired");
});

test("I56: xrnrule's pairing page hands the key over; one xrnrule doesn't take is never kept", async () => {
  const handedOut = KEY;
  const made = `ffeeddccbbaa9988.${"f".repeat(64)}`; // a page sent a tab there with a key of its making
  const bg = withEngine((url, init) => {
    if (!url.endsWith("/ext/pair")) return {};
    return signedWith(handedOut, { url, init }) ? { body: { paired: true, next: "/" } } : { status: 401, body: { error: "not paired" } };
  });
  const [onUpdated] = bg.onUpdated;
  onUpdated(7, { url: `${ENGINE}/pair#${made}` });
  await until(() => bg.calls.length > 0);
  await bg.sandbox.pair(made, null);
  assert.equal(bg.stored.pairKey, undefined, "a key xrnrule never handed out isn't taken");
  const before = bg.calls.length;
  onUpdated(8, { url: `https://phish.example/pair#${handedOut}` });
  await new Promise((resolve) => setTimeout(resolve, 50));
  assert.equal(bg.calls.length, before, "a key in another site's page isn't tried");
  onUpdated(9, { url: `${ENGINE}/pair#${handedOut}` });
  await until(() => bg.updated.length > 0);
  assert.equal(bg.stored.pairKey, handedOut);
  assert.deepEqual(bg.updated, [[9, `${ENGINE}/`]], "the tab goes on to xrnrule's own page");
});

test("I56: 'not paired' is no answer: the badge says so, and a minute on everything with a rule is blocked", async () => {
  let now = 1_800_000_000_000;
  const stored = { rules: { v: "1", blocked: [], watched: [{ domain: "reddit.com", except: [] }] } };
  const written = [];
  const bg = withEngine(() => ({ status: 401, body: { error: "not paired" } }), stored, {
    "chrome.declarativeNetRequest.getSessionRules": async () => [],
    "chrome.declarativeNetRequest.updateSessionRules": async ({ addRules }) => { written.push(addRules); },
  });
  bg.sandbox.Date = class extends Date { static now() { return now; } };
  await bg.sandbox.refreshRules();
  assert.equal(bg.titles.at(-1), "xrnrule: not paired");
  assert.equal(stored.offlineSince != null, true, "silent from the first refusal");
  assert.equal((await vm.runInContext('beat("reddit.com", true)', bg.sandbox)).unpaired, true, "and the block page can say why");
  now += bg.sandbox.Xrn.FAIL_CLOSED_MS;
  await bg.sandbox.refreshRules();
  await settle();
  assert.ok(written.at(-1)?.some((r) => r.condition.requestDomains.includes("reddit.com")), "a minute on, everything with a rule");
});

test("the block page loading fetches the rule list, so a site that just opened isn't sent back until the next poll", async () => {
  const messages = [];
  const bg = answering({ "chrome.runtime.onMessage.addListener": (fn) => { messages.push(fn); } });
  const [onMessage] = messages;
  const fetches = async (url, frameId = 0) => {
    await settle();
    bg.urls.length = 0;
    await new Promise((resolve) => onMessage({ type: "beat", host: "x", focused: true }, { tab: { id: 9 }, frameId, url }, resolve));
    for (let i = 0; i < 10; i++) await settle();
    return bg.urls.filter((u) => u.includes("/ext/rules")).length;
  };
  assert.equal(await fetches("http://127.0.0.1:47321/block?site=youtube.com"), 1);
  assert.equal(await fetches("http://127.0.0.1:47321/"), 0, "its other pages stand in for nothing");
  assert.equal(await fetches("http://127.0.0.1:47321/block?site=youtube.com", 3), 0, "nor does one framed by another page");
});

/** Open tabs whose 3 s pause ends when the test says ([go]); the rules xrnrule sends are [rules.now]. */
function pausingTabs(tabs, rules) {
  const pauses = [];
  const moved = [];
  const written = [];
  const bg = withEngine((url) => (url.includes("/ext/rules") ? { body: structuredClone(rules.now) } : {}), {}, {
    "chrome.tabs.query": async () => tabs.map((t) => ({ ...t })),
    "chrome.tabs.get": async (id) => ({ ...tabs.find((t) => t.id === id) }),
    "chrome.tabs.sendMessage": (_id, msg) => (msg.type === "pauseBeforeBlock" ? new Promise((resolve) => pauses.push(resolve)) : Promise.resolve()),
    "chrome.tabs.update": async (id, { url }) => { moved.push([id, url]); },
    "chrome.declarativeNetRequest.updateSessionRules": async ({ addRules }) => { written.push(addRules); },
  });
  return { bg, pauses, moved, written, go: async () => { for (const p of pauses.splice(0)) p({ ok: true }); for (let i = 0; i < 20; i++) await settle(); } };
}
const REDDIT = { v: "1", blocked: [{ domain: "reddit.com", except: [] }], watched: [] };

test("a site that opens while its tabs wait out their pause opens at once, and those tabs stay", async () => {
  // The next list waited for every tab's 3 s, one after another: the block page went back to the
  // site it had just opened, and the browser sent it right back.
  const rules = { now: REDDIT };
  const tabs = [1, 2, 3].map((id) => ({ id, url: `https://www.reddit.com/r/${id}` }));
  const p = pausingTabs(tabs, rules);
  await p.bg.sandbox.refreshRules();
  for (let i = 0; i < 10; i++) await settle();
  assert.equal(p.pauses.length, 3, "all pause together, not in turn");
  rules.now = { v: "2", blocked: [], watched: [] };
  await p.bg.sandbox.refreshRules();
  assert.equal(p.written.at(-1).length, 0, "no redirect left, the pauses still running");
  await p.go();
  assert.deepEqual(p.moved, []);
});

test("only a tab still on the blocked site after its pause goes to the block page", async () => {
  const tabs = [{ id: 1, url: "https://www.reddit.com/" }, { id: 2, url: "https://www.reddit.com/r/2" }];
  const p = pausingTabs(tabs, { now: REDDIT });
  await p.bg.sandbox.refreshRules();
  for (let i = 0; i < 10; i++) await settle();
  tabs[0].url = "https://example.org/";
  await p.go();
  assert.deepEqual(p.moved.map(([id]) => id), [2]);
  assert.match(p.moved[0][1], /site=reddit\.com%2Fr%2F2#https:\/\/www\.reddit\.com\/r\/2$/);
});

/** A worker told by xrnrule that it has no logo for the site in front, with what draws a picture there. */
function drawing({ page = false } = {}) {
  let now = 1_800_000_000_000;
  const messages = [];
  const bg = answering({ "chrome.runtime.onMessage.addListener": (fn) => { messages.push(fn); } });
  const { sandbox, urls, bodies } = bg;
  const fetched = [];
  const calls = sandbox.fetch;
  sandbox.Date = class extends Date { static now() { return now; } };
  sandbox.fetch = async (url, init) => {
    if (String(url).startsWith("http://127.0.0.1")) {
      const res = await calls(url, init);
      if (!String(url).endsWith("/ext/heartbeat")) return res;
      const site = JSON.parse(init.body).host;
      return { ok: true, json: async () => ({ site, blocked: false, icon: true, rules: "1" }) };
    }
    fetched.push(String(url));
    const type = String(url).endsWith(".svg") ? "image/svg+xml" : "image/png";
    return { blob: async () => ({ type }) };
  };
  sandbox.createImageBitmap = async (blob) => {
    if (blob.type !== "image/png") throw new Error("not a picture");
    return { width: 192, height: 192 };
  };
  sandbox.OffscreenCanvas = class {
    constructor(w, h) { this.size = [w, h]; }
    getContext() { return { drawImage() {} }; }
    async convertToBlob() { return { arrayBuffer: async () => new Uint8Array(this.size).buffer }; }
  };
  sandbox.btoa = btoa;
  if (page) {
    sandbox.Image = class { width = 24; height = 24; async decode() {} };
    sandbox.URL = Object.assign(class extends URL {}, { createObjectURL: () => "blob:1", revokeObjectURL() {} });
  }
  const tab = { id: 7, url: "https://manga.example/title/1", status: "complete", favIconUrl: "https://manga.example/icon.png", incognito: false };
  return {
    fetched, tab,
    /** A beat from the page in [tab], [later] ms on from the last. */
    async beat(changes = {}, later = 2500) {
      now += later;
      const t = { ...tab, ...changes };
      await new Promise((resolve) => messages[0]({ type: "beat", host: new URL(t.url).host, focused: true }, { tab: t, frameId: 0, url: t.url }, resolve));
      for (let i = 0; i < 5; i++) await settle();
    },
    sent: () => bodies.filter((_b, i) => urls[i].endsWith("/ext/icon")),
  };
}

test("a site that gives xrnrule no logo has the one its tab shows, once it has settled", async () => {
  const w = drawing();
  await w.beat({ favIconUrl: "https://manga.example/checking.png" });
  await w.beat({ favIconUrl: "https://manga.example/checking.png" }, 5000);
  await w.beat(); // through the "checking your browser" page
  await w.beat({}, 9000);
  assert.deepEqual(w.sent(), [], "not ten seconds yet");
  await w.beat();
  assert.deepEqual(w.sent(), [{ host: "manga.example", png: btoa(String.fromCharCode(96, 96)) }], "drawn small");
  assert.deepEqual(w.fetched, ["https://manga.example/icon.png"]);
  await w.beat({}, 60_000);
  await w.beat({}, 60_000);
  assert.equal(w.sent().length, 1, "once");
});

test("a private window's logo, and one still loading, never go", async () => {
  const w = drawing();
  for (const changes of [{ incognito: true }, { status: "loading" }, { favIconUrl: undefined }]) {
    await w.beat(changes, 20_000);
    await w.beat(changes, 20_000);
  }
  assert.deepEqual(w.sent(), []);
});

test("a drawn logo (SVG) is drawn where there's a page to do it, else the site's plain file stands in", async () => {
  const svg = { favIconUrl: "https://manga.example/icon.svg" };
  const zen = drawing({ page: true });
  await zen.beat(svg);
  await zen.beat(svg, 11_000);
  assert.deepEqual(zen.fetched, ["https://manga.example/icon.svg"]);
  assert.equal(zen.sent().length, 1);
  const quetta = drawing();
  await quetta.beat(svg);
  await quetta.beat(svg, 11_000);
  assert.deepEqual(quetta.fetched, ["https://manga.example/icon.svg", "https://manga.example/favicon.ico"]);
  assert.equal(quetta.sent().length, 1);
});

/**
 * background.js on [os], with xrnrule answering as it does: [ruled] hosts have a rule, the others
 * none, under rule list [state].v. Pages speak through say(tab, host, focused).
 */
async function browserOn(os, { ruled = [], state = { v: "1" } } = {}) {
  const messages = [];
  const calls = [];
  const clock = { now: 1_800_000_000_000 };
  const stored = {};
  const sandbox = {
    URL, console, AbortController, setTimeout, clearTimeout,
    Date: class extends Date { static now() { return clock.now; } },
    fetch: async (url, init) => {
      const { pathname, searchParams } = new URL(url);
      if (state.down) throw new Error("connection refused");
      if (pathname === "/ext/rules") return { ok: true, json: async () => ({ v: state.v, blocked: [], watched: [] }) };
      const beat = init?.body ? JSON.parse(init.body) : null;
      const host = beat ? beat.host : searchParams.get("host");
      calls.push(beat ? `beat ${host} ${beat.focused ? "in front" : beat.playing ? "playing" : "behind"}` : `check ${host}`);
      const rule = ruled.includes(host);
      return { ok: true, json: async () => ({ site: host, blocked: false, page: null, left: null, label: rule ? "Videos" : null, showClock: true, rules: state.v, icon: false }) };
    },
  };
  sandbox.self = sandbox;
  sandbox.chrome = fakeChrome({
    "chrome.runtime.getURL": (p) => `chrome-extension://test/${p}`,
    "chrome.runtime.getManifest": () => ({ version: "0" }),
    "chrome.runtime.getPlatformInfo": async () => ({ os }),
    "chrome.runtime.onMessage.addListener": (fn) => { messages.push(fn); },
    "chrome.storage.local.get": async (keys) => pick(stored, keys),
    "chrome.storage.local.set": async (values) => { Object.assign(stored, values); },
    "chrome.storage.local.remove": async (key) => { delete stored[key]; },
  });
  vm.runInNewContext(read("shared.js"), sandbox);
  vm.runInNewContext(read("background.js"), sandbox);
  await sandbox.refreshRules();
  await settle();
  const say = (tab, host, focused, playing = false) => new Promise((resolve) => messages[0](
    { type: "beat", host, focused, playing }, { id: "test", tab: { id: tab }, frameId: 0, url: `https://${host}/` }, resolve,
  ));
  /** What xrnrule heard since the last look. */
  const heard = () => calls.splice(0);
  return { say, heard, clock, state, stored, sandbox };
}

test("a second window on the same site doesn't take the one in front out of it, so its time counts", async () => {
  // Two YouTube videos side by side: "youtube.com/watch" both. xrnrule takes an unfocused beat on
  // the site in front for that page having lost focus, so the page behind stopped the count 2.5 s
  // in every 2.5 s: of 30 s in front, 5 counted toward the limit.
  const b = await browserOn("linux", { ruled: ["youtube.com/watch"] });
  await b.say(1, "youtube.com/watch", true);
  await b.say(2, "youtube.com/watch", false);
  assert.deepEqual(b.heard(), ["beat youtube.com/watch in front", "check youtube.com/watch"], "the page behind only asks");
  // The page in front losing focus says so, as ever: its time stops there.
  await b.say(1, "youtube.com/watch", false);
  assert.deepEqual(b.heard(), ["beat youtube.com/watch behind"]);
  // Focus on the other one: now that is the one that speaks.
  await b.say(2, "youtube.com/watch", true);
  await b.say(1, "youtube.com/watch", false);
  assert.deepEqual(b.heard(), ["beat youtube.com/watch in front", "check youtube.com/watch"]);
  // Playing behind is use of its own (I47).
  await b.say(1, "youtube.com/watch", false, true);
  assert.deepEqual(b.heard(), ["beat youtube.com/watch playing"]);
});

test("on the phone every page in sight speaks for the site in front, focused or not", async () => {
  // The app counts them so: a page has no focus there while the address bar or a sheet has it.
  const b = await browserOn("android");
  await b.say(1, "example.com", true);
  await b.say(2, "example.org", false);
  await b.say(2, "example.org", false);
  assert.deepEqual(b.heard(), ["beat example.com in front", "beat example.org behind", "beat example.org behind"]);
  // Nor in a browser that doesn't say where it runs.
  const unknown = await browserOn(undefined);
  await unknown.say(1, "example.com", true);
  await unknown.say(2, "example.org", false);
  assert.deepEqual(unknown.heard(), ["beat example.com in front", "beat example.org behind"]);
});

test("pages behind on sites with no rule don't each ask xrnrule every 2.5 s; one question at a time does for all", async () => {
  // Fourteen pages in sight on a big screen, none with a rule: 12 calls a second all day, 7 ms of
  // xrnrule's time each, for fourteen times the answer "no rule".
  const b = await browserOn("linux", { ruled: ["youtube.com/watch"] });
  const behind = Array.from({ length: 14 }, (_, i) => `site${i}.example`);
  const round = async () => {
    await b.say(1, "example.com", true);
    for (const [i, host] of behind.entries()) assert.equal((await b.say(10 + i, host, false)).blocked, false);
  };
  await round(); // each asked once: xrnrule says there's no rule
  assert.equal(b.heard().length, 15);
  for (let i = 0; i < 4; i++) {
    b.clock.now += b.sandbox.Xrn.HEARTBEAT_MS;
    await round();
    assert.deepEqual(b.heard(), ["beat example.com in front"], "the page in front speaks every time");
  }

  // One with a rule is asked about every time: what's left of it runs on.
  await b.say(30, "youtube.com/watch", false);
  await b.say(30, "youtube.com/watch", false);
  assert.deepEqual(b.heard(), ["check youtube.com/watch", "check youtube.com/watch"]);

  // With no page in front, one of those behind asks at each beat, so a new rule is heard of as soon as ever.
  for (let i = 0; i < 3; i++) {
    b.clock.now += b.sandbox.Xrn.HEARTBEAT_MS - 400; // timers run a little early or late
    for (const [j, host] of behind.entries()) await b.say(10 + j, host, false);
    assert.equal(b.heard().length, 1);
  }

  // The rules change: what was said under the old ones is no answer any more.
  b.state.v = "2";
  b.clock.now += b.sandbox.Xrn.HEARTBEAT_MS;
  await b.say(1, "example.com", true);
  await settle();
  await settle();
  b.heard();
  await b.say(10, behind[0], false);
  assert.deepEqual(b.heard(), [`check ${behind[0]}`]);
});

test("a page behind doesn't pass for answered while xrnrule is gone", async () => {
  const b = await browserOn("linux");
  await b.say(1, "example.com", true);
  await b.say(2, "example.org", false);
  assert.equal((await b.say(2, "example.org", false)).offline, undefined);
  b.state.down = true;
  await b.say(1, "example.com", true);
  assert.equal((await b.say(2, "example.org", false)).offline, true, "it hears that xrnrule is gone, at once");
  assert.ok(b.stored.offlineSince, "and the silence is counted (I48)");
});
