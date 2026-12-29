// content.js, the script in every web page, against a stubbed page and background: what it does
// with xrnrule's answers. Run: node --test extension/test
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import vm from "node:vm";

const read = (name) => readFileSync(new URL(`../${name}`, import.meta.url), "utf8");

/**
 * content.js loaded in a page at [url], visible and focused, with the background answering each
 * beat with [answer](msg). Timers run only when the test says. location.replace records where it
 * was sent and leaves the page where it is, as a page whose beforeunload is cancelled does.
 */
function page(url, answer, { embedded = false } = {}) {
  const intervals = [];
  const timeouts = [];
  const sent = [];
  const replaced = [];
  const media = [];
  const node = () => ({
    classList: { add() {}, remove() {}, toggle() {} },
    attachShadow: () => ({ append() {}, querySelector: () => node() }),
    append() {}, appendChild() {}, replaceChildren() {}, remove() {},
    isConnected: true,
    getAttribute: () => null,
    setAttribute() {},
    removeAttribute() {},
  });
  const listeners = [];
  const created = [];
  const fonts = [];
  const u = new URL(url);
  const document = {
    visibilityState: "visible",
    hasFocus: () => true,
    addEventListener() {},
    querySelectorAll: (sel) => (sel === "video, audio" || sel === "video" ? media : []),
    createElement: (tag) => { const n = node(); n.tag = tag; created.push(n); return n; },
    documentElement: node(),
    fullscreenElement: null,
    fonts: { add: (face) => fonts.push(face) },
  };
  class FontFace {
    constructor(family, source, descriptors) { Object.assign(this, { family, source, descriptors }); }
    load() { return Promise.resolve(this); }
  }
  const sandbox = {
    URL, console, document, FontFace,
    location: { href: url, search: u.search, pathname: u.pathname, replace: (to) => { replaced.push(to); } },
    window: { addEventListener() {} },
    // In a frame, window.top is the page around it; in the tab's own page, the window itself.
    setInterval: (fn, ms) => intervals.push({ fn, ms }),
    clearInterval: () => {},
    setTimeout: (fn, ms) => timeouts.push({ fn, ms }),
    clearTimeout: () => {},
    requestAnimationFrame: () => {},
    chrome: {
      runtime: {
        getURL: (p) => `chrome-extension://test/${p}`,
        sendMessage: (msg, reply) => { sent.push(msg); reply(answer(msg)); },
        onMessage: { addListener: (fn) => listeners.push(fn) },
        lastError: undefined,
      },
    },
  };
  sandbox.self = sandbox;
  sandbox.window.top = embedded ? { embedding: true } : sandbox.window;
  vm.runInNewContext(read("shared.js"), sandbox);
  vm.runInNewContext(read("content.js"), sandbox);
  const heartbeat = intervals.find((t) => t.ms === sandbox.Xrn.HEARTBEAT_MS);
  const fromBackground = (msg) => listeners.forEach((fn) => fn(msg, { id: "test" }, () => {}));
  /** Fire every pending timeout of [ms] (the 3 s pause before the block page). */
  const flush = (ms) => { for (const t of timeouts.filter((x) => x.ms === ms)) t.fn(); };
  return { sandbox, document, sent, replaced, media, intervals, timeouts, created, fonts, fromBackground, flush, beatAgain: () => heartbeat.fn() };
}

const settle = () => new Promise((resolve) => setImmediate(resolve));

test("a page that stays after being sent to the block page (beforeunload cancelled) beats on and is sent again", async () => {
  // The page asks "Leave site?" and Cancel keeps it. The copy that stopped for good there was
  // never counted again, and in-page navigation (YouTube's) makes no request for the redirect
  // rules to catch.
  const p = page("https://www.example.com/watch?v=1", () => ({ site: "example.com", blocked: true, page: null }));
  const video = { paused: false, ended: false, muted: false, volume: 1, readyState: 4, pause() { this.paused = true; } };
  p.media.push(video);
  await settle();
  assert.ok(video.paused, "what plays behind the dialog stops");
  p.flush(p.sandbox.Xrn.BLOCK_PAUSE_MS); // plan #26: 3 s grey pause before the block page
  await settle();
  assert.equal(p.replaced.length, 1);
  assert.match(p.replaced[0], /^chrome-extension:\/\/test\/block\.html\?site=example\.com#https:\/\/www\.example\.com\/watch\?v=1$/);
  // After leaving starts, further beats are held until the pause ends; a new beat after replace still goes.
  p.beatAgain();
  await settle();
  p.flush(p.sandbox.Xrn.BLOCK_PAUSE_MS);
  await settle();
  assert.ok(p.sent.length >= 1, "still beating");
  assert.equal(p.replaced.length, 2, "and sent off again");
});

test("a tab out of sight whose sound comes from an inner frame or WebAudio is reported playing (I47)", async () => {
  // Only the page's own <video> and <audio> were heard: an embedded player in a background tab
  // played on, and its site's limit counted nothing.
  const p = page("https://example.com/", () => ({ site: "example.com", blocked: false }));
  await settle();
  p.document.visibilityState = "hidden";
  p.document.hasFocus = () => false;
  p.sent.length = 0;
  p.beatAgain();
  await settle();
  assert.deepEqual(p.sent, [], "a silent tab out of sight says nothing");
  p.fromBackground({ type: "audible", audible: true }); // the browser hears this tab
  await settle();
  assert.equal(p.sent.at(-1)?.playing, true);
  assert.equal(p.sent.at(-1)?.focused, false);
  p.fromBackground({ type: "audible", audible: false });
  p.sent.length = 0;
  p.beatAgain();
  await settle();
  assert.deepEqual(p.sent, []);
});

test("an embedded player of a limited site counts for that site", async () => {
  // The script ran in the tab's own page only, so a site with a daily limit, played in another
  // page's frame (a YouTube embed on a news page), was never counted, and played on past its limit.
  let answer = { site: "youtube.com/embed/x1", blocked: false, showClock: true, left: { kind: "LIMIT", ms: 600_000 } };
  const p = page("https://www.youtube.com/embed/x1", () => answer, { embedded: true });
  await settle();
  assert.deepEqual(p.sent, [], "a frame with nothing playing says nothing");
  const video = { paused: false, ended: false, muted: false, volume: 1, readyState: 4, pause() { this.paused = true; } };
  p.media.push(video);
  p.beatAgain();
  await settle();
  assert.deepEqual(
    p.sent.map((m) => [m.type, m.host, m.focused, m.playing]),
    [["beat", "youtube.com/embed/x1", false, true]],
    "playing, never in front: the frame doesn't speak for the page around it",
  );
  assert.equal(p.intervals.filter((t) => t.ms === 1000).length, 0, "no clock or warnings drawn inside someone else's page");
  answer = { site: "youtube.com/embed/x1", blocked: true, page: null };
  p.beatAgain();
  await settle();
  assert.ok(video.paused, "once the limit is used up it stops");
  p.flush(p.sandbox.Xrn.BLOCK_PAUSE_MS);
  await settle();
  assert.equal(p.replaced.length, 1, "and the frame, not the page, goes to the block page");
  assert.equal(JSON.parse(read("manifest.json")).content_scripts[0].all_frames, true, "the script runs in frames at all");
});

test("the once-a-second clock runs only while something is left on the page's site", async () => {
  // It ran in every tab, with or without a rule for its site.
  let answer = { site: "example.com", blocked: false };
  const p = page("https://example.com/", () => answer);
  await settle();
  const painters = () => p.intervals.filter((t) => t.ms === 1000).length;
  assert.equal(painters(), 0, "no rule, no clock");
  answer = { site: "example.com", blocked: false, showClock: true, left: { kind: "LIMIT", ms: 600_000 } };
  p.beatAgain();
  await settle();
  assert.equal(painters(), 1);
  p.beatAgain();
  await settle();
  assert.equal(painters(), 1, "one, however many answers");
});

test("a page on this computer is a site like any other; only xrnrule's own pages are left alone", async () => {
  // The manifest kept the script off every port of 127.0.0.1 and localhost, so a game or a
  // video server run there was never counted, timed or sent to the block page.
  const manifest = JSON.parse(read("manifest.json"));
  for (const skipped of manifest.content_scripts[0].exclude_matches ?? []) {
    assert.doesNotMatch(skipped, /127\.0\.0\.1|localhost/, "no port of this computer is skipped wholesale");
  }
  const local = page("http://localhost:3000/play", () => ({ site: "localhost/play", blocked: true, page: null }));
  await settle();
  assert.deepEqual(local.sent.map((m) => m.host), ["localhost/play"]);
  local.flush(local.sandbox.Xrn.BLOCK_PAUSE_MS);
  await settle();
  assert.equal(local.replaced.length, 1, "blocked there too");
  // On xrnrule's own address the background says so, and the script stops for good.
  const own = page("http://127.0.0.1:47321/", () => ({ engine: true }));
  await settle();
  own.beatAgain();
  own.fromBackground({ type: "audible", audible: true });
  await settle();
  assert.equal(own.sent.length, 1, "one beat, answered as xrnrule's own page, then nothing");
  assert.equal(own.replaced.length, 0);
});

test("the corner clock and the toast are in MiSans, loaded only on a page that draws them", async () => {
  // They were in system-ui, the one place xrnrule showed text in another font.
  const plain = page("https://example.com/", () => ({ site: "example.com", blocked: false }));
  await settle();
  assert.equal(plain.fonts.length, 0, "a page with no rule loads nothing");
  const timed = page("https://example.com/", () => ({ site: "example.com", blocked: false, showClock: true, left: { kind: "LIMIT", ms: 600_000 } }));
  await settle();
  assert.equal(timed.fonts.length, 1);
  const [face] = timed.fonts;
  assert.equal(face.source, 'url("chrome-extension://test/fonts/MiSansLatinVF.woff2") format("woff2")');
  const css = timed.created.find((n) => n.tag === "style")?.textContent ?? "";
  assert.match(css, new RegExp(`font: 500 13px/1\\.4 "${face.family}", "MiSans", system-ui`), "MiSans first; the system's own if a page refuses the file");
  assert.notEqual(face.family, "MiSans", "a name of its own, so a page's own MiSans is never replaced");
  timed.beatAgain();
  await settle();
  assert.equal(timed.fonts.length, 1, "once a page");
  const manifest = JSON.parse(read("manifest.json"));
  assert.ok(manifest.web_accessible_resources.some((w) => w.resources.includes("fonts/MiSansLatinVF.woff2")), "a page may load it");
});

test("a page that has gone on to an allowed address during its pause stays there", async () => {
  // youtube.com/shorts to /watch, without a load: the block page then stood in for /watch, which
  // was never blocked, and never went back.
  const p = page("https://www.example.com/shorts/1", (msg) => ({ site: "example.com", blocked: msg.host.includes("shorts"), page: null }));
  await settle();
  p.sandbox.location.href = "https://www.example.com/watch?v=1";
  p.flush(p.sandbox.Xrn.BLOCK_PAUSE_MS);
  await settle();
  assert.deepEqual(p.replaced, []);
});

test("put into a page twice, only the newest copy speaks", async () => {
  // An update puts the script into the pages already open: background.js does (Chromium leaves them
  // to it), and Firefox does so by itself too. Each such page then had two copies, and sent every
  // beat, and drew every clock and warning, twice, until it was loaded again.
  const p = page("https://example.com/", () => ({ site: "example.com", blocked: false, left: { kind: "LIMIT", ms: 600_000 }, showClock: true }));
  await settle();
  // page() ran the first copy; this is the second, in the same world.
  vm.runInContext(read("shared.js"), p.sandbox);
  vm.runInContext(read("content.js"), p.sandbox);
  await settle();
  p.sent.length = 0;
  const beats = p.intervals.filter((t) => t.ms === p.sandbox.Xrn.HEARTBEAT_MS);
  assert.equal(beats.length, 2);
  for (const t of beats) t.fn();
  await settle();
  assert.equal(p.sent.length, 1, "one beat, not two");
  // Nor does the older copy answer for the page: the tab greys once, from the one that's left.
  const drawn = p.created.filter((n) => n.id === "xrnrule-host").length;
  p.fromBackground({ type: "audible", audible: true });
  p.fromBackground({ type: "pauseBeforeBlock", ms: 3000 });
  await settle();
  assert.equal(p.timeouts.filter((t) => t.ms === 3000).length, 1);
  assert.equal(p.created.filter((n) => n.id === "xrnrule-host").length, drawn);
});
