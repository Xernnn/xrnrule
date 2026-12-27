// The status page (server/web/status.js) with Insights open and the server gone: it asks again after
// a minute, not at once.
//
//     node --test server        (from the repo root)
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import vm from "node:vm";

test("with the server away, Insights asks for its history once a minute", async () => {
  const code = readFileSync(new URL("web/status.js", import.meta.url), "utf8");
  const start = code.indexOf("async function loadHistory()");
  const load = code.slice(start, code.indexOf("\nfunction setInsights", start));
  const at = code.indexOf("function insightsView()");
  const view = code.slice(at, code.indexOf("\n}", at) + 2);
  let now = 1_800_000_000_000;
  let asked = 0;
  const box = {
    Promise, URL, location: { href: "https://example.test/" }, HEADERS: {}, DAY: 86_400_000,
    Date: class extends Date { static now() { return now; } },
    fetch: async () => { asked++; if (asked > 60) return new Promise(() => {}); throw new Error("offline"); },
    AuthError: class extends Error {}, check() {}, drawInsights() {},
  };
  vm.runInNewContext(`let hist = { events: [], limits: {}, at: 0 }; let historyLoading = false; let historyTriedAt = 0;
    ${load}\n${view}\nfunction render() { insightsView(); }\nglobalThis.render = render;`, box);
  box.render();
  for (let i = 0; i < 50; i++) await new Promise((resolve) => setImmediate(resolve));
  assert.equal(asked, 3, "one try is three requests");
  now += 61_000;
  box.render();
  for (let i = 0; i < 50; i++) await new Promise((resolve) => setImmediate(resolve));
  assert.equal(asked, 6);
});
