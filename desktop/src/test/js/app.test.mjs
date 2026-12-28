// The laptop's page (src/main/resources/web/app.js), run in a stubbed page: no DOM, no daemon.
// Run: node --test desktop/src/test/js/*.test.mjs (AppJsTest runs it with the desktop tests).
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import vm from "node:vm";

/**
 * The page's script with what it imports (server/web/ui.js and insights.js, which the build
 * copies in beside it) run before it in one context, their imports and exports taken out.
 */
function source() {
  const strip = (text) => text.replace(/^import .*$/gm, "").replace(/^export /gm, "");
  const read = (path) => strip(readFileSync(new URL(path, import.meta.url), "utf8"));
  return [read("../../../../server/web/ui.js"), read("../../../../server/web/insights.js"), read("../../main/resources/web/app.js")].join("\n;\n");
}

function load(href, window = {}, over = {}) {
  const url = new URL(href);
  const noop = () => {};
  const page = {
    location: { search: url.search, pathname: url.pathname, hash: url.hash, replace: noop },
    window: { addEventListener: noop, scrollTo: noop, ...window },
    document: { addEventListener: noop, getElementById: () => null, hasFocus: () => false, visibilityState: "hidden", documentElement: { dataset: {} } },
    fetch: () => new Promise(noop),
    setInterval: noop,
    setTimeout: noop,
    clearTimeout: noop,
    URL,
    URLSearchParams,
    Intl,
    ...over,
  };
  vm.runInNewContext(source() + "\n;globalThis.backHere = backHere; globalThis.held = () => pressing; globalThis.joinTag = joinTag; globalThis.unlockWords = unlockWords; globalThis.iconSrc = iconSrc; globalThis.lockChoices = lockChoices; Object.assign(globalThis, { newFrom, blockingFirst, limitHow, locksUntil, phoneAppList, setRule, formMode, editing: (v) => (form = v), post, formChanged, formSnapshot, blockedAt: () => blockedSite, asHeldHere, todayTiles, heldCard, withState: (v) => (state = v) });", page);
  return page;
}

test("the block page goes back only to the site it stands in for", () => {
  // Any page could link to 127.0.0.1:47321/block?site=example.com#https://phish.example/ and,
  // once example.com wasn't blocked, send a visitor on from xrnrule's own page.
  const { backHere } = load("http://127.0.0.1:47321/block?site=youtube.com");
  assert.equal(backHere("https://www.youtube.com/watch?v=1", "youtube.com"), true);
  assert.equal(backHere("https://m.youtube.com/", "youtube.com/shorts"), true);
  assert.equal(backHere("https://phish.example/", "youtube.com"), false);
  assert.equal(backHere("https://youtube.com.phish.example/", "youtube.com"), false);
  assert.equal(backHere("https://notyoutube.com/", "youtube.com"), false);
  assert.equal(backHere("javascript:alert(1)", "youtube.com"), false);
  assert.equal(backHere("https://youtube.com/", null), false);
  assert.equal(backHere(null, "youtube.com"), false);
});

test("a habit block's rows say how they add up, as the phone's card does", () => {
  const { joinTag } = load("http://127.0.0.1:47321/");
  const block = (trigger, requiredItems = -1, combineOr = false) => ({ trigger, requiredItems, combineOr });
  assert.equal(joinTag(block("CHECKLIST"), 1), null);
  assert.equal(joinTag(block("CHECKLIST"), 2), "Do both");
  assert.equal(joinTag(block("CHECKLIST"), 3), "Do all");
  assert.equal(joinTag(block("CHECKLIST", 2), 3), "Do 2 of 3");
  assert.equal(joinTag(block("COMBINED", -1, true), 2), "Do either");
  assert.equal(joinTag(block("COMBINED"), 3), "Do all");
  assert.equal(joinTag(block("TIMER"), 1), null);
});

/** A habit as /api/state has it (UiHabit): amounts in thousandths, a timer's in minutes. */
const habit = (name, kind, unlock, amount, unit = "") => ({ id: name, name, kind, unit, unlock, amount, spent: 0, day: 0, dayValue: amount, yesterday: false, focusing: false, onBreak: false });
const item = (text, done = false, h = null) => ({ id: text, text, done, ...(h ? { habit: h } : {}) });
const habitBlock = (over) => ({ trigger: "CHECKLIST", requiredItems: -1, combineOr: false, timerMs: 0, requiredMs: 0, items: [], ...over });

test("the block page says what a habit block asks for, and what's left of it, as Habits First's", () => {
  const { unlockWords } = load("http://127.0.0.1:47321/block?site=reddit.com");
  const social = habitBlock({
    items: [
      item("Inbox zero"),
      item("Read", false, habit("Read", "COUNT", 20_000, 12_000, "pages")),
      item("Workout", false, habit("Workout", "TIMER", 30_000, 18_000)),
      item("Vitamins", true, habit("Vitamins", "CHECK", 1, 1)),
      item("Water", false, habit("Water", "COUNT", null, 0)), // "at most": never opens, nothing to do for it
    ],
  });
  assert.deepEqual({ ...unlockWords(social, "reddit.com") }, {
    title: "To unlock reddit.com, finish your habits first!",
    left: "Inbox zero, Read: 8 more pages and Workout: 12 more min.",
  });
  // Only some of them needed.
  const some = habitBlock({ requiredItems: 1, items: [item("Stretch"), item("Walk"), item("Tidy", false)] });
  assert.equal(unlockWords(some, "x.com").left, "Any 1 of Stretch, Walk or Tidy.");
  // A timer alone, and a timer that will do instead of the tasks.
  const timer = habitBlock({ trigger: "TIMER", requiredMs: 20 * 60_000, timerMs: 5 * 60_000 });
  assert.deepEqual({ ...unlockWords(timer, "Steam") }, { title: "To unlock Steam, wait out its timer first!", left: "15 more min on the timer." });
  const either = habitBlock({ trigger: "COMBINED", combineOr: true, requiredMs: 10 * 60_000, items: [item("Stretch"), item("Walk")] });
  assert.equal(unlockWords(either, "x.com").left, "Stretch and Walk or 10 more min on the timer.");
  // Nothing left (it's about to open): no line.
  assert.equal(unlockWords(habitBlock({ items: [item("Stretch", true)] }), "x.com").left, null);
});

test("the laptop's page asks the daemon for an icon by its key", () => {
  const { iconSrc } = load("http://127.0.0.1:47321/");
  assert.equal(iconSrc("site:reddit.com"), "/api/icon?key=site%3Areddit.com");
  assert.equal(iconSrc("desk:net.lutris.Lutris"), "/api/icon?key=desk%3Anet.lutris.Lutris");
});

test("a block card offers to lock for 1, 7 or 30 days, only what ends later than its lock", () => {
  const { lockChoices } = load("http://127.0.0.1:47321/");
  const day = 86_400_000;
  const now = 1_800_000_000_000;
  assert.deepEqual([...lockChoices({}, now)], [1, 7, 30]);
  assert.deepEqual([...lockChoices({ lockedUntilWall: null }, now)], [1, 7, 30]);
  assert.deepEqual([...lockChoices({ lockedUntilWall: now + 3 * day }, now)], [7, 30]);
  assert.deepEqual([...lockChoices({ lockedUntilWall: now + 7 * day }, now)], [30]);
  assert.deepEqual([...lockChoices({ lockedUntilWall: now + 40 * day }, now)], []);
});

test("a link fills in a new limit's form with a site, an app and minutes, and nothing else", () => {
  // Any page can open 127.0.0.1:47321/#new?…, so only these are read, and only in their own shape.
  const { newFrom } = load("http://127.0.0.1:47321/");
  const read = (hash) => { const f = newFrom(hash); return f && { ...f }; };
  assert.deepEqual(read("#new?site=Forum.example.com&minutes=25"), { site: "forum.example.com", app: null, minutes: 25 });
  assert.deepEqual(read("#new?app=net.lutris.Lutris"), { site: null, app: "net.lutris.Lutris", minutes: null });
  assert.deepEqual(read("#new?site=forum.example.com&minutes=99999&hardcore=1&block=video"), { site: "forum.example.com", app: null, minutes: null });
  for (const minutes of ["0", "-5", "1.5", "x", ""]) assert.equal(read(`#new?site=forum.example.com&minutes=${minutes}`).minutes, null);
  for (const hash of ["#new", "#new?", "#new?minutes=5", "#new?site=javascript:alert(1)", "#new?site=https://forum.example.com/", "#new?site=localhost", "#delete?site=forum.example.com", "#settings"]) {
    assert.equal(read(hash), null, hash);
  }
});

test("what's blocking now comes first, the rest in the list's own order", () => {
  const { blockingFirst } = load("http://127.0.0.1:47321/");
  const list = [{ id: "a" }, { id: "b", holding: true }, { id: "c", holding: false }, { id: "d", holding: true }];
  assert.deepEqual([...blockingFirst(list)].map((b) => b.id), ["b", "d", "a", "c"]);
  assert.deepEqual(list.map((b) => b.id), ["a", "b", "c", "d"]); // only shown so: the block list itself stays
});

test("a limit in words has its weekdays, where it's going and the minutes some of it gets", () => {
  const { limitHow } = load("http://127.0.0.1:47321/");
  const plain = { mode: "ALLOWANCE", allowanceMs: 30 * 60_000, daily: { minutes: 30 }, rowMs: 0, opensPerDay: 0, openWaitS: 0, perDevice: false };
  assert.equal(limitHow(plain), "30 min a day; phone and laptop share it.");
  const full = {
    ...plain, byDayText: "Weekends 1 h", stepText: "5 min less each week, to 15 min",
    caps: [{ targets: ["site:twitch.tv"], limitMs: 10 * 60_000, usedMs: 0 }, { targets: ["desk:vlc", "site:video.example.com"], limitMs: 20 * 60_000, usedMs: 0 }],
  };
  assert.equal(limitHow(full), "30 min a day (Weekends 1 h · 5 min less each week, to 15 min), 10 min of twitch.tv, 20 min of vlc and video.example.com; phone and laptop share it.");
  assert.equal(limitHow({ ...full, allowanceMs: 0, daily: null, byDayText: null, stepText: null }), "10 min of twitch.tv, 20 min of vlc and video.example.com; phone and laptop share it.");
});

test("lock hours that are on now say when they'd end", () => {
  const { locksUntil } = load("http://127.0.0.1:47321/");
  const nights = { days: [7, 1], startMin: 21 * 60, endMin: 7 * 60, moreWindows: [] };
  const at = (day, hour, minute = 0) => new Date(2026, 11, day, hour, minute); // 20 Dec 2026 is a Sunday
  const end = (...args) => locksUntil(...args)?.slice(-5);
  assert.equal(locksUntil(nights, false, at(20, 20, 59)), null);
  assert.equal(end(nights, false, at(20, 21)), "07:00");
  assert.match(locksUntil(nights, false, at(20, 21)), /21/); // the next day's
  assert.equal(end(nights, false, at(21, 6, 59)), "07:00"); // Sunday's, past midnight
  assert.equal(locksUntil(nights, false, at(21, 7)), null);
  // Monday's ends on Tuesday and meets the hours after it.
  const on = { ...nights, moreWindows: [{ days: [2], startMin: 420, endMin: 600 }] };
  assert.equal(end(on, false, at(21, 22)), "10:00");
  const weekend = locksUntil({ days: [6, 7], moreWindows: [] }, true, at(19, 12));
  assert.match(weekend, /21/);
  assert.equal(weekend.slice(-5), "00:00");
  assert.equal(locksUntil({ days: [1, 2, 3, 4, 5, 6, 7], moreWindows: [] }, true, at(19, 12)), null); // never ends: the daemon refuses it
});

test("a click's own change is drawn at once, and nothing is drawn between its press and release", () => {
  // The listeners on the window in the order the browser calls them for one click; the timer the release sets comes after.
  const listeners = {};
  const page = load("http://127.0.0.1:47321/", { addEventListener: (type, f) => (listeners[type] ??= []).push(f) });
  const fire = (type) => (listeners[type] ?? []).forEach((f) => f({ type }));
  assert.equal(page.held(), false);
  fire("pointerdown");
  assert.equal(page.held(), true);
  fire("pointerup");
  assert.equal(page.held(), true, "the click is still to come");
  fire("click");
  assert.equal(page.held(), false, "the button draws what it changed");
});

test("the phone's apps to pick from are those it named, and those already picked", () => {
  const { phoneAppList } = load("http://127.0.0.1:47321/");
  const day = (...apps) => ({ apps: Object.fromEntries(apps.map((a) => [a, 1])) });
  const history = {
    usage: { phone: { "2026-01-01": day("com.video", "com.nameless") }, laptop: { "2026-01-01": day("steam") } },
    usageNames: { "com.video": "Video", steam: "Steam" },
  };
  assert.equal(JSON.stringify(phoneAppList(new Set(["com.gone"]), history)), JSON.stringify([{ id: "com.gone", name: "com.gone" }, { id: "com.video", name: "Video" }]));
  assert.equal(phoneAppList(new Set(), null).length, 0);
});

test("a block's kind follows its rules, and its hours go on blocking", () => {
  const { setRule, formMode, editing } = load("http://127.0.0.1:47321/");
  const data = {
    mode: "SCHEDULE", checklist: false, timer: false, appTime: false, limitOn: false, hoursOn: false, hoursAllDay: false,
    hours: { days: [1], startMin: 0, endMin: 1, moreWindows: [] }, days: [6, 7], startMin: 600, endMin: 720, moreWindows: [], allDay: false,
  };
  editing({ blockId: "b", data });
  assert.equal(formMode(), "SCHEDULE");
  setRule("limitOn", true);
  assert.equal(formMode(), "ALLOWANCE");
  assert.equal(data.hoursOn, true);
  assert.equal(data.hours.days.join(), "6,7");
  assert.equal(data.hours.startMin, 600);
  setRule("timer", true);
  setRule("appTime", true);
  assert.equal(data.timer, false, "a block has one timer");
  assert.equal(formMode(), "HABIT");
  setRule("appTime", false);
  setRule("limitOn", false);
  assert.equal(formMode(), "SCHEDULE");
  assert.equal(data.days.join(), "6,7");
  assert.equal(data.startMin, 600);
  editing({ blockId: "b", data: { ...data, mode: "LOCKDOWN", limitOn: true } });
  assert.equal(formMode(), "LOCKDOWN");
});

test("a button pressed while the daemon is away says so", async () => {
  const page = load("http://127.0.0.1:47321/");
  page.fetch = () => Promise.reject(new Error("refused"));
  const answer = await page.post("/api/block", {});
  assert.equal(answer.error, "xrnrule isn't answering");
  assert.equal(answer.away, true);
});

test("under a block on everything, the block page is for the site the tab was going to (I70)", () => {
  assert.equal(load("http://127.0.0.1:47321/block?site=*#https://www.example.com/a?b=1").blockedAt(), "example.com");
  assert.equal(load("http://127.0.0.1:47321/block?site=*#nonsense").blockedAt(), null);
  assert.equal(load("http://127.0.0.1:47321/block?site=x.com#https://x.com/").blockedAt(), "x.com");
});

test("leaving the form asks only when something it would save was changed", () => {
  const { editing, formChanged, formSnapshot } = load("http://127.0.0.1:47321/");
  const form = { data: { name: "A", appsOf: "PHONE", moreLimit: false, kinds: new Set() }, apps: new Set(["steam"]), phone: new Set(), sitesText: "a.com", exceptText: "" };
  editing(form);
  form.opened = formSnapshot();
  form.data.appsOf = "LAPTOP";
  form.data.moreLimit = true;
  assert.equal(formChanged(), false, "looking around changes nothing");
  form.apps.add("vlc");
  assert.equal(formChanged(), true);
});

test("a block open as a whole says on a site's block page that the site's own minutes are up (I60)", () => {
  const { asHeldHere } = load("http://127.0.0.1:47321/");
  const b = { id: "b", reason: null, headline: { text: "Open", tone: "OPEN" } };
  assert.equal(asHeldHere(b, { reasons: { b: "HABIT" } }).headline.text, "Time's up · do the habit to open it");
  assert.equal(asHeldHere(b, { reasons: { b: "LIMIT" } }).headline.tone, "BLOCKED");
  assert.equal(asHeldHere(b, null), b);
});

/** Enough of a page for [load]'s elements: what they're made of, and nothing drawn. */
function drawable(page) {
  class Node {
    constructor(tag) {
      const style = {};
      Object.assign(this, { tag, attrs: {}, children: [], style: Object.assign(style, { setProperty: (k, v) => (style[k] = v) }), className: "", title: "" });
    }
    append(c) { this.children.push(c); }
    setAttribute(k, v) { this.attrs[k] = v; }
    addEventListener() {}
  }
  page.Node = Node;
  Object.assign(page.document, { createElement: (tag) => new Node(tag), createElementNS: (_, tag) => new Node(tag), createTextNode: (t) => t });
}

test("the block page's tiles carry what's left in each app, a tick at none, and nothing for an app that isn't there", () => {
  const page = load("http://127.0.0.1:47321/block?site=x.com");
  drawable(page);
  const tiles = (state) => {
    page.withState(state);
    return (page.todayTiles() || { children: [] }).children.map((a) => [a.attrs.href, a.children[0].attrs.src, a.children[1].tag === "b" ? a.children[1].children[0] : a.children[1].tag]);
  };
  const urls = { reviewUrl: "https://home.example/xrnlrn#review", habitsUrl: "https://home.example/xrnloop/" };
  assert.deepEqual(tiles({ ...urls, cardsLeft: 24, habitsLeft: 0 }), [[urls.reviewUrl, "/xrnlrn.svg", "24"], [urls.habitsUrl, "/xrnloop.svg", "svg"]]);
  assert.deepEqual(tiles({ ...urls, cardsLeft: null, habitsLeft: 3 }), [[urls.habitsUrl, "/xrnloop.svg", "3"]]);
  assert.deepEqual(tiles({ cardsLeft: 24, habitsLeft: 3 }), [], "no server set: nowhere to go");
});

test("a block held by time is drawn: its day, its week, so long in a row and so long off, and who shares it", () => {
  const page = load("http://127.0.0.1:47321/block?site=video.example.com");
  drawable(page);
  const all = (node, cls) => (node?.children ?? []).flatMap((c) => [...(typeof c === "object" && `${c.className} ${c.attrs.class ?? ""}`.split(" ").includes(cls) ? [c] : []), ...all(c, cls)]);
  const text = (node) => (typeof node === "string" ? node : node.children.map(text).join(""));
  const M = 60_000;
  const b = {
    name: "Video", mode: "ALLOWANCE", hasLimit: true, allowanceMs: 0, caps: [], rowMs: 20 * M, rowBreakMs: 10 * M, rowUsedMs: 0, rowBreakRemainingMs: 0, opensPerDay: 0, openWaitS: 0,
    perDevice: true, lockdownRemainingMs: 0, headline: { text: "Blocked", tone: "BLOCKED" }, hoursText: "Mon–Fri 00:00–14:00, 18:00–22:00",
    hoursDays: [1, 2, 3, 4, 5], hoursStart: 0, hoursEnd: 840, hoursMore: [{ days: [1, 2, 3, 4, 5], startMin: 1080, endMin: 1320 }],
  };
  const card = page.heldCard(b, "site:video.example.com");
  assert.equal(all(card, "on").length, 5);
  assert.equal(all(card, "this-day").length, 1);
  assert.deepEqual(all(card, "piece").map(text), ["20 min", "10 min off"]);
  assert.equal(all(card, "own").length, 1);
  assert.match(card.title, /at most 20 min in a row, then 10 min off; each device has its own. Blocked outright: Mon–Fri/, "the words stay, for a screen reader");
  const resting = page.heldCard({ ...b, hoursText: null, hoursDays: null, perDevice: false, rowBreakRemainingMs: 4 * M }, "site:video.example.com");
  assert.equal(all(resting, "dayhours").length, 0);
  assert.equal(all(resting, "week").length, 0);
  assert.equal(all(resting, "own").length, 0);
  assert.match(all(resting, "piece").map(text)[1], /^4:00 left$/);
  assert.equal(all(resting, "rest")[0].children[0].style.width, "60%");
  // Held by a focus event: no hours or minutes of its own to draw.
  assert.equal(page.heldCard({ ...b, hoursText: null, hoursDays: null, hasLimit: false }, "").className, "rule");
});

test("a page out of sight asks the daemon now and then, and at once when it's shown again", () => {
  // Every open copy of the page, a tab left on the block page above all, had the daemon work the
  // whole state out every second, whether anybody could see it or not.
  const asked = [];
  const intervals = [];
  const shown = [];
  const document = {
    addEventListener: (type, fn) => type === "visibilitychange" && shown.push(fn),
    getElementById: () => null, hasFocus: () => false, visibilityState: "visible", documentElement: { dataset: {} },
  };
  load("http://127.0.0.1:47321/block?site=reddit.com", {}, {
    document,
    fetch: (url) => { asked.push(String(url).split("?")[0]); return new Promise(() => {}); },
    setInterval: (fn, ms) => intervals.push({ fn, ms }),
  });
  const seconds = (n) => { for (let i = 1; i <= n; i++) for (const t of intervals) if (i % (t.ms / 1000) === 0) t.fn(); };
  const states = () => asked.splice(0).filter((path) => path === "/api/state").length;
  states();
  seconds(60);
  assert.equal(states(), 60, "in sight: every second");
  document.visibilityState = "hidden";
  for (const fn of shown) fn();
  assert.deepEqual(asked.splice(0), ["/api/heartbeat"], "it says once that it is no longer in front");
  seconds(60);
  assert.deepEqual(asked.splice(0), ["/api/state", "/api/state"], "out of sight: twice a minute, and nothing else");
  document.visibilityState = "visible";
  for (const fn of shown) fn();
  assert.equal(states(), 1, "shown again: at once");
});
