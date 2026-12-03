// options.js, the settings page, against stand-ins for its elements and the background.
// Run: node --test extension/test
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import vm from "node:vm";

const read = (name) => readFileSync(new URL(`../${name}`, import.meta.url), "utf8");
const settle = () => new Promise((resolve) => setImmediate(resolve));

/** options.js in Chromium (no `browser`), with "Check now" answered by [status], and whether xrnrule takes its calls ([paired]). */
async function optionsPage(status, paired = false) {
  const elements = {};
  const element = (id) => (elements[id] ??= {
    id, hidden: false, textContent: "", value: "", listeners: {}, addEventListener(type, fn) { this.listeners[type] = fn; },
    bad: false, classList: { toggle: (c, on) => { if (c === "bad") elements[id].bad = !!on; } },
  });
  const sandbox = {
    URL, console, setInterval: () => 0,
    document: { getElementById: element },
    chrome: {
      permissions: { contains: async () => true, request: async () => true },
      storage: { local: { get: async () => ({}) } },
      management: { getSelf: async () => ({ installType: "normal" }) },
      runtime: {
        getManifest: () => ({ version: "2.3.14" }),
        sendMessage: (msg, reply) => reply(msg.type === "checkUpdate" ? { status } : msg.type === "pairing" ? { paired } : {}),
        lastError: undefined,
      },
    },
  };
  sandbox.self = sandbox;
  vm.runInNewContext(read("shared.js"), sandbox);
  vm.runInNewContext(read("options.js"), sandbox);
  await settle();
  element("update-check").listeners.click();
  return elements;
}

test("an update check that finds no update address says so in a few words, no instructions", async () => {
  // "No update address · install the .crx" told the reader what to do, against the family's
  // rule of figures and short labels only.
  const page = await optionsPage("no_update_url");
  assert.equal(page["update-result"].textContent, "No update address");
  assert.equal((await optionsPage("no_update"))["update-result"].textContent, "Up to date");
});

test("the settings page says whether xrnrule takes this extension's calls (I56)", async () => {
  const unpaired = await optionsPage("no_update");
  assert.equal(unpaired.pairing.textContent, "Not paired");
  assert.equal(unpaired.pairing.bad, true);
  const paired = await optionsPage("no_update", true);
  assert.equal(paired.pairing.textContent, "Paired");
  assert.equal(paired.pairing.bad, false);
});
