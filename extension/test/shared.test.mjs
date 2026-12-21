// The extension's shared helpers (shared.js), loaded as the browser loads it: a classic script
// that sets self.Xrn. Run: node --test extension/test
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import vm from "node:vm";

const sandbox = { URL, TextEncoder, crypto: globalThis.crypto };
sandbox.self = sandbox;
vm.runInNewContext(readFileSync(new URL("../shared.js", import.meta.url), "utf8"), sandbox);
const X = sandbox.Xrn;

test("hostOf keeps web pages only, without www", () => {
  assert.equal(X.hostOf("https://www.YouTube.com/watch?v=1"), "youtube.com");
  assert.equal(X.hostOf("http://m.youtube.com."), "m.youtube.com");
  assert.equal(X.hostOf("chrome://extensions"), null);
  assert.equal(X.hostOf("not a url"), null);
});

test("blockedBy honours exceptions and subdomains", () => {
  const rules = { blocked: [{ domain: "youtube.com", except: ["music.youtube.com"] }, { domain: "reddit.com" }] };
  assert.equal(X.blockedBy(rules, "m.youtube.com").domain, "youtube.com");
  assert.equal(X.blockedBy(rules, "music.youtube.com"), null);
  assert.equal(X.blockedBy(rules, "old.reddit.com").domain, "reddit.com");
  assert.equal(X.blockedBy(rules, "notreddit.com"), null);
  assert.equal(X.blockedBy(null, "reddit.com"), null);
});

test("a minute without xrnrule blocks every rule's site and still what it said was blocked", () => {
  const rules = {
    v: "1",
    // A running lockdown on reddit.com, which an xrnrule before the fix left out of watched.
    blocked: [{ domain: "reddit.com", except: [] }, { domain: "youtube.com", except: [] }],
    watched: [{ domain: "youtube.com", except: ["music.youtube.com"] }, { domain: "x.com", except: [] }],
  };
  const closed = X.failClosed(rules);
  assert.deepEqual([...closed.blocked].map((r) => r.domain), ["reddit.com", "youtube.com", "x.com"]);
  assert.ok(X.blockedBy(closed, "old.reddit.com"));
  assert.ok(X.blockedBy(closed, "x.com"));
  // An exception holds only where both lists give it.
  assert.ok(X.blockedBy(closed, "music.youtube.com"));
  assert.equal(closed.v, "1");
  // An xrnrule that sends no watched list: what it said was blocked.
  assert.deepEqual(JSON.parse(JSON.stringify(X.failClosed({ blocked: [{ domain: "a.com" }] }).blocked)), [{ domain: "a.com", except: [] }]);
  assert.equal(X.failClosed(null), null);
});

test("I70: every site but allExcept, and watchedAll while xrnrule is gone", () => {
  const rules = { v: "2", blocked: [], all: true, allExcept: ["docs.example.org"], watchedAll: { domain: "*", except: ["docs.example.org"] } };
  assert.ok(X.blockedBy(rules, "news.example.com"));
  assert.equal(X.blockedBy(rules, "docs.example.org"), null);
  assert.equal(X.blockedBy(rules, "127.0.0.1"), null);
  const closed = X.failClosed({ v: "2", blocked: [], watched: [], watchedAll: { domain: "*", except: ["maps.example.org"] } });
  assert.equal(closed.all, true);
  assert.deepEqual(closed.allExcept, ["maps.example.org"]);
  assert.ok(X.blockedBy(closed, "news.example.com"));
  assert.equal(X.blockedBy(closed, "maps.example.org"), null);
  const out = X.redirectRules(rules, null, "own.html", 1000);
  assert.equal(out[0].condition.regexFilter, "^https?://.*");
  assert.deepEqual([...out[0].condition.excludedRequestDomains], ["docs.example.org"]);
});

test("pageChannels and pageVideo honour the heartbeat caps", () => {
  assert.equal(JSON.stringify(X.pageChannels("@calm UCabcdefghijklmnopqrstuv")), JSON.stringify(["@calm", "UCabcdefghijklmnopqrstuv"]));
  assert.equal(JSON.stringify(X.pageChannels("")), "[]");
  assert.equal(JSON.stringify(X.pageChannels(["a", "b", "c", "d", "e", "f", "g", "h", "i"].join(" "))), "[]");
  const playing = { paused: false, ended: false, duration: 100, currentTime: 40, playbackRate: 2 };
  assert.equal(JSON.stringify(X.pageVideo([playing], "abcdefghijk")), JSON.stringify({ key: "abcdefghijk", leftMs: 30_000 }));
  assert.equal(X.pageVideo([playing], null), null);
  assert.equal(X.pageVideo([{ ...playing, paused: true }], "abcdefghijk"), null);
  assert.equal(X.GREY_MS, 60_000);
  assert.equal(X.BLOCK_PAUSE_MS, 3_000);
});

test("locationOf keeps the path, without query, case or trailing slash", () => {
  assert.equal(X.locationOf("https://www.YouTube.com/Shorts/?x=1#y"), "youtube.com/shorts");
  assert.equal(X.locationOf("https://m.youtube.com/watch?v=1"), "m.youtube.com/watch");
  assert.equal(X.locationOf("https://reddit.com/"), "reddit.com");
  assert.equal(X.locationOf("chrome://extensions"), null);
});

test("locationOf reads a path as the site does, so another spelling isn't a way past a path rule", () => {
  // youtube.com/%73horts is youtube.com/shorts to the server, and a doubled slash often is too.
  assert.equal(X.locationOf("https://www.youtube.com/%73horts/abc"), "youtube.com/shorts/abc");
  assert.equal(X.locationOf("https://www.youtube.com//shorts//abc/"), "youtube.com/shorts/abc");
  assert.ok(X.blockedBy({ blocked: [{ domain: "youtube.com/shorts" }] }, X.locationOf("https://youtube.com/%53Horts")));
  // Only the letters, digits and -._~ an escape may stand for: a space or a slash stays escaped.
  assert.equal(X.locationOf("https://a.com/a%20b%2Fc/%zz"), "a.com/a%20b%2fc/%zz");
  // xrnrule takes what follows "://" for the host: a path must never carry one.
  assert.equal(X.locationOf("https://limited.com/x/https://other.com/"), "limited.com/x/https:/other.com");
});

test("a target with a path covers that part of the site and nothing else", () => {
  assert.equal(X.matches("youtube.com/shorts", "youtube.com/shorts"), true);
  assert.equal(X.matches("m.youtube.com/shorts/abc", "youtube.com/shorts"), true);
  assert.equal(X.matches("youtube.com/shortsfoo", "youtube.com/shorts"), false);
  assert.equal(X.matches("youtube.com/watch", "youtube.com/shorts"), false);
  assert.equal(X.matches("youtube.com", "youtube.com/shorts"), false);
  assert.equal(X.matches("youtube.com/watch", "youtube.com"), true, "a host covers its paths");
  const rules = { blocked: [{ domain: "youtube.com", except: ["youtube.com/watch"] }] };
  assert.equal(X.blockedBy(rules, "youtube.com/watch/x"), null);
  assert.equal(X.blockedBy(rules, "youtube.com/feed").domain, "youtube.com");
});

test("redirectRules: a plain host, a path, and exceptions of both kinds", () => {
  const rules = { blocked: [
    { domain: "reddit.com", except: ["old.reddit.com"] },
    { domain: "youtube.com/shorts" },
    { domain: "x.com", except: ["x.com/messages"] },
  ] };
  const out = X.redirectRules(rules, null, "own.html", 1000);
  assert.deepEqual([...out].map((r) => r.id), [1000, 1001, 1002, 1003, 1004, 1005, 1006]); // then the embeds
  assert.equal(out[0].condition.regexFilter, "^https?://.*");
  assert.deepEqual([...out[0].condition.excludedRequestDomains], ["old.reddit.com"]);
  const path = new RegExp(out[1].condition.regexFilter);
  assert.deepEqual([...out[1].condition.requestDomains], ["youtube.com"]);
  assert.equal(path.test("https://www.youtube.com/shorts/abc?x=1"), true);
  assert.equal(path.test("https://youtube.com/shorts"), true);
  assert.equal(path.test("https://youtube.com/shortsfoo"), false);
  assert.equal(path.test("https://notyoutube.com/shorts"), false);
  assert.equal(out[1].action.redirect.regexSubstitution, "own.html?site=youtube.com%2Fshorts#\\0");
  assert.equal(out[2].condition.excludedRequestDomains, undefined, "a path can't go in that list");
  assert.equal(out[3].action.type, "allow");
  assert.ok(out[3].priority > out[2].priority);
});

test("redirectRules: a blocked site embedded in another page is refused, an exception still holding", () => {
  const rules = { blocked: [{ domain: "youtube.com", except: ["music.youtube.com", "youtube.com/watch"] }] };
  const out = X.redirectRules(rules, "http://127.0.0.1:47321/block", "own.html", 1000);
  const embeds = out.filter((r) => r.condition.resourceTypes.includes("sub_frame"));
  const refused = embeds.find((r) => r.action.type === "block");
  assert.ok(refused, "a YouTube player inside another page doesn't play");
  assert.deepEqual([...refused.condition.requestDomains], ["youtube.com"]);
  assert.deepEqual([...refused.condition.excludedRequestDomains], ["music.youtube.com"]);
  assert.equal(new RegExp(refused.condition.regexFilter).test("https://www.youtube.com/embed/abc"), true);
  const allowed = embeds.find((r) => r.action.type === "allow");
  assert.ok(allowed && allowed.priority > refused.priority, "an exception with a path holds for an embed too");
  // Only a page of its own goes to the block page, which stands in for the site (I4): never a frame.
  for (const r of out.filter((x) => x.action.type === "redirect")) assert.deepEqual([...r.condition.resourceTypes], ["main_frame"]);
  // Embeds come last, so with too many rules it's they that are left out.
  assert.equal(out.at(-1), refused);
});

test("blockUrl prefers the engine's page and carries the way back in the hash", () => {
  assert.equal(X.blockUrl("http://127.0.0.1:47321/block", "chrome-extension://x/block.html", "reddit.com", "https://reddit.com/r/a?b=1"),
    "http://127.0.0.1:47321/block?site=reddit.com#https://reddit.com/r/a?b=1");
  assert.equal(X.blockUrl(null, "chrome-extension://x/block.html", "reddit.com"), "chrome-extension://x/block.html?site=reddit.com");
});

test("enginePage only follows a block page on xrnrule's own address", () => {
  const engine = "http://127.0.0.1:47321";
  assert.equal(X.enginePage("http://127.0.0.1:47321/block", engine), "http://127.0.0.1:47321/block");
  assert.equal(X.enginePage(null, engine), null);
  assert.equal(X.enginePage("https://evil.example/login", engine), null);
  assert.equal(X.enginePage("http://127.0.0.1:47322/block", engine), null);
  assert.equal(X.enginePage("http://127.0.0.1.evil.example:47321/block", engine), null);
  assert.equal(X.enginePage("javascript:alert(1)", engine), null);
  assert.equal(X.enginePage("not a url", engine), null);
});

test("mmss and warnings read well", () => {
  assert.equal(X.mmss(65_000), "1:05");
  assert.equal(X.mmss(3_720_000), "1:02");
  assert.equal(X.mmss(-5), "0:00");
  assert.equal(X.warning("LIMIT", 1, "YouTube"), "1 minute left on YouTube today");
  assert.equal(X.warning("ROW", 5, "YouTube"), "5 minutes until a break from YouTube");
});

test("blocked hours coming up have a label and a warning of their own, and run down by the clock", () => {
  // Blocked hours used to be no kind at all: the clock and the warnings counted to the limit instead.
  assert.equal(X.CLOCK_LABEL.HOURS, "until blocked");
  assert.equal(X.warning("HOURS", 10, "Videos"), "10 minutes until Videos is blocked");
  assert.equal(X.warning("HOURS", 1), "1 minute until this site is blocked");
  assert.ok(!X.USE_KINDS.includes("HOURS"));
});

test("the manifest loads shared.js before content.js and exposes the block page", () => {
  const manifest = JSON.parse(readFileSync(new URL("../manifest.json", import.meta.url), "utf8"));
  assert.deepEqual(manifest.content_scripts[0].js, ["shared.js", "content.js"]);
  assert.ok(manifest.web_accessible_resources[0].resources.includes("block.html"));
  for (const page of ["block.html", "popup.html", "options.html"]) {
    const html = readFileSync(new URL(`../${page}`, import.meta.url), "utf8");
    assert.ok(html.indexOf("shared.js") < html.indexOf(page.replace(".html", ".js")), `${page}: shared.js first`);
  }
});

test("every element block.js asks for is on the page", () => {
  const html = readFileSync(new URL("../block.html", import.meta.url), "utf8");
  const script = readFileSync(new URL("../block.js", import.meta.url), "utf8");
  const ids = [...script.matchAll(/getElementById\("([^"]+)"\)/g)].map((m) => m[1]);
  assert.ok(ids.length > 0);
  for (const id of ids) assert.ok(html.includes(`id="${id}"`), `block.html has no #${id}`);
});

test("the clock stands out as CornerClock does on the phone", () => {
  for (const min of [10, 5, 3, 1]) {
    assert.equal(X.strongClock(min * 60_000 + 1), false);
    assert.equal(X.strongClock(min * 60_000), true);
    assert.equal(X.strongClock(min * 60_000 - 5000), true);
    assert.equal(X.strongClock(min * 60_000 - 6000), false);
  }
  assert.equal(X.strongClock(31_000), false);
  assert.equal(X.strongClock(30_000), true);
  assert.equal(X.strongClock(0), true);
});

test("onEngine is xrnrule's own address, as 127.0.0.1 or localhost, and no other port or host", () => {
  const engine = "http://127.0.0.1:47321";
  assert.equal(X.onEngine("http://127.0.0.1:47321/", engine), true);
  assert.equal(X.onEngine("http://localhost:47321/block?site=x", engine), true);
  assert.equal(X.onEngine("http://127.0.0.1:8096/", engine), false);
  assert.equal(X.onEngine("http://localhost:3000/", engine), false);
  assert.equal(X.onEngine("https://127.0.0.1:47321/", engine), false);
  assert.equal(X.onEngine("http://127.0.0.1.evil.example:47321/", engine), false);
  assert.equal(X.onEngine("not a url", engine), false);
  assert.equal(X.onEngine(undefined, engine), false);
});

test("redirectRules: blocking 127.0.0.1 or localhost never sends xrnrule's own pages away", () => {
  // Its block page is on 127.0.0.1 too: redirected to itself, it would never load.
  const rules = { blocked: [{ domain: "127.0.0.1" }, { domain: "localhost" }] };
  const out = X.redirectRules(rules, "http://127.0.0.1:47321/block", "own.html", 1000, "http://127.0.0.1:47321");
  const own = out.find((r) => r.action.type === "allow");
  assert.ok(own, "an allow rule for xrnrule's address");
  assert.ok(out.filter((r) => r !== own).every((r) => own.priority > r.priority), "above every other rule");
  assert.deepEqual([...own.condition.resourceTypes].sort(), ["main_frame", "sub_frame"]);
  const re = new RegExp(own.condition.regexFilter);
  for (const url of ["http://127.0.0.1:47321/block?site=127.0.0.1#http://127.0.0.1:8096/", "http://localhost:47321/"]) assert.equal(re.test(url), true, url);
  for (const url of ["http://127.0.0.1:8096/", "http://localhost:3000/", "http://127.0.0.1:473210/", "http://127.0.0.1.evil.example:47321/"]) assert.equal(re.test(url), false, url);
  assert.equal(out.filter((r) => r.action.type === "redirect").length, 2, "the sites themselves are still sent away");
  assert.deepEqual(new Set(X.redirectRules(rules, null, "own.html", 1000).map((r) => r.action.type)), new Set(["redirect", "block"]), "without the address, as before");
  const usual = { blocked: [{ domain: "reddit.com" }] };
  assert.deepEqual(X.redirectRules(usual, null, "own.html", 1000, "http://127.0.0.1:47321"), X.redirectRules(usual, null, "own.html", 1000),
    "no local target, the same rules as ever");
});

test("I56: a call's signature is an HMAC of what it asks, under the key's secret, the same as xrnrule's", async () => {
  // The same figures as the engine's own test (ExtensionPairingTest.theExtensionAndTheEngineSignAlike).
  const key = `00112233aabbccdd.${"0123456789abcdef".repeat(4)}`;
  assert.equal(
    await X.signature(key, 1798761600000, "POST", "/ext/heartbeat", '{"host":"example.com","focused":true}'),
    "00112233aabbccdd.1798761600000.c92bec30488581072b72aafb08db412a142cb38accb51d41fe59cbbc4b760375",
  );
  assert.equal(
    await X.signature(key, 1798761600000, "GET", "/ext/rules?focused=1", ""),
    "00112233aabbccdd.1798761600000.373bfa234e6c32ed1ca7a0bad01788216911fa22742da3388bc0b346e36f19c0",
  );
});

test("I56: a key is taken only from xrnrule's own pairing page", () => {
  const engine = "http://127.0.0.1:47321";
  const key = `00112233aabbccdd.${"0123456789abcdef".repeat(4)}`;
  assert.equal(X.pairKeyIn(`${engine}/pair#${key}`, engine), key);
  assert.equal(X.pairKeyIn(`http://localhost:47321/pair#${key}`, engine), key);
  for (const elsewhere of [
    `https://phish.example/pair#${key}`, // a site's own page
    `http://127.0.0.1:8080/pair#${key}`, // another program's port
    `${engine}/block#${key}`, // another of xrnrule's pages
    `${engine}/pair#${key}x`, `${engine}/pair#nothex.${"0".repeat(64)}`, `${engine}/pair`,
  ]) assert.equal(X.pairKeyIn(elsewhere, engine), null, elsewhere);
});
