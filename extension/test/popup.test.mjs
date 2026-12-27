// popup.js, the toolbar popup, against stand-ins for its elements, the tab in front and the background.
// Run: node --test extension/test
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import vm from "node:vm";

const read = (name) => readFileSync(new URL(`../${name}`, import.meta.url), "utf8");
const settle = () => new Promise((resolve) => setImmediate(resolve));

const LAPTOP = "Mozilla/5.0 (X11; Linux x86_64; rv:140.0) Gecko/20100101 Firefox/140.0";
const PHONE = "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/140.0 Mobile Safari/537.36";

/** The popup over a tab at [url], with the background answering [verdict]; "Limit this site" starts hidden, as in popup.html. */
async function popup(url, verdict, userAgent = LAPTOP) {
  const elements = { limit: { hidden: true } };
  const element = (id) => {
    const el = (elements[id] ??= {});
    return Object.assign(el, { addEventListener() {}, classList: { toggle() {} } });
  };
  const sandbox = {
    URL, console, navigator: { userAgent },
    document: { getElementById: element },
    chrome: {
      permissions: { contains: async () => true },
      tabs: { query: async () => [{ url }] },
      runtime: { sendMessage: (msg, reply) => reply(msg.type === "engine" ? "http://127.0.0.1:47321" : verdict), lastError: undefined },
    },
  };
  sandbox.self = sandbox;
  vm.runInNewContext(read("shared.js"), sandbox);
  vm.runInNewContext(read("popup.js"), sandbox);
  await settle();
  await settle();
  return elements;
}

const NO_RULE = { reachable: true };

test("a site with no rule can be given one: the laptop's form with it filled in", async () => {
  const p = await popup("https://www.Forum.example.com/a?b=c#d", NO_RULE);
  assert.equal(p.state.textContent, "No rule");
  assert.equal(p.limit.hidden, false);
  assert.equal(p.limit.href, "http://127.0.0.1:47321/#new?site=forum.example.com"); // the site alone, not the page
  assert.equal(p.open.href, "http://127.0.0.1:47321/");
});

test("on the phone it opens the phone app's form", async () => {
  const p = await popup("https://forum.example.com/", NO_RULE, PHONE);
  assert.equal(p.limit.href, "intent://new?site=forum.example.com#Intent;scheme=xrnrule;package=com.xern.xrnrule;end");
});

test("nothing to limit: a site with a rule, no answer, xrnrule's own page, a page that is no site", async () => {
  const limited = { reachable: true, label: "Video", left: { ms: 600_000, kind: "DAY" } };
  for (const [url, verdict] of [
    ["https://forum.example.com/", { reachable: true, blocked: true }],
    ["https://forum.example.com/", limited],
    ["https://forum.example.com/", { reachable: false }],
    ["https://forum.example.com/", { access: false }],
    ["http://127.0.0.1:47321/", NO_RULE],
    ["http://printer/", NO_RULE],
    ["about:config", NO_RULE],
  ]) assert.equal((await popup(url, verdict)).limit.hidden, true, url);
});

test("a site whose rule has nothing running down now isn't called one with no rule", async () => {
  const p = await popup("https://forum.example.com/", { reachable: true, label: "Forums" });
  assert.equal(p.state.textContent, "Open now · Forums");
  assert.equal(p.limit.hidden, true);
});
