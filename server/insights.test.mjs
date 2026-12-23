// The Insights page's reading of both devices' event log (server/web/insights.js): the blocks it
// reads and their tones, which block a try counts for, one of each shared event, ranges and days
// where the devices are (I54), the period before, the busiest hour, each block's tries over the
// range and its day so far, clean-day streaks, a limit's use day by day and a history day's figures,
// and which icon each try, each thing tried most and each block shows.
//
//     node --test server        (from the repo root)
import { test } from "node:test";
import assert from "node:assert/strict";

// Viewed from a browser in another zone than the devices': their days are the ones counted.
process.env.TZ = "America/Los_Angeles";
const {
  normalizeBlocks, blockOf, isSite, coversApp, coversSite, mergeShared, compute, limitUse, dayOf, dayStart,
  timeline, dayByBlock, dayLine, tryKey, screenTime, ruleCovered, beforeAfterRule, pickupsOf,
} = await import("./web/insights.js");

const MIN = 60_000;
const HOUR = 60 * MIN;
const DAY = 24 * HOUR;
const ZONE = "Asia/Tokyo";
/** 12:00 on Wednesday 18 Nov 2026 in Tokyo. */
const NOW = Date.UTC(2026, 10, 18, 3, 0);
/** Midnight in Tokyo, the devices' day start. */
const TODAY = Date.UTC(2026, 10, 17, 15, 0);

const blocks = normalizeBlocks([
  { id: "social", name: "Social", targetPackages: ["com.instagram.android"], targetSites: ["reddit.com", "x.com"] },
  { id: "yt", name: "YouTube", targetPackages: ["com.google.android.youtube"], targetSites: ["youtube.com"], exceptSites: ["music.youtube.com"], dailyAllowanceMs: 30 * MIN },
  { id: "games", name: "Games", targetDesktopApps: ["steam"] },
  ...["a", "b", "c", "d", "e", "f"].map((id) => ({ id, name: id })),
]);
const tried = (d, target, at, name = target) => ({ d, t: "blocked", target, name, at });

test("blocks keep their list order, and take their tone by it, round again past the eighth", () => {
  assert.deepEqual(blocks.map((b) => b.id), ["social", "yt", "games", "a", "b", "c", "d", "e", "f"]);
  assert.deepEqual(blocks.map((b) => b.tone), ["#D27A4A", "#5B8FD6", "#4E9E68", "#8F7AD8", "#CE6488", "#3E9E92", "#AE8834", "#4C98C4", "#D27A4A"]);
  // The laptop's /api/history shape reads the same.
  const laptop = normalizeBlocks([{ id: "x", name: "X", apps: ["steam"], sites: ["youtube.com/shorts"], except: [], dailyMs: 5, perDevice: true }]);
  assert.deepEqual([...laptop[0].apps], ["steam"]);
  assert.deepEqual(laptop[0].sites, ["youtube.com"]);
  assert.equal(laptop[0].dailyMs, 5);
});

test("a try counts for the first block that covers it, sites and their subdomains included", () => {
  assert.equal(blockOf(blocks, "com.instagram.android").id, "social");
  assert.equal(blockOf(blocks, "www.youtube.com").id, "yt");
  assert.equal(blockOf(blocks, "m.youtube.com").id, "yt");
  assert.equal(blockOf(blocks, "steam").id, "games");
  assert.equal(blockOf(blocks, "music.youtube.com"), null, "left alone by its block");
  assert.equal(blockOf(blocks, "notreddit.com"), null);
  assert.equal(isSite(tried("phone", "reddit.com", 0), blocks), true);
  assert.equal(isSite(tried("phone", "com.instagram.android", 0, "Instagram"), blocks), false);
  assert.equal(isSite(tried("phone", "com.gone.app", 0), blocks), false, "a package no block names any more");
});

test("a habit done or an unlock, logged by both devices, counts once", () => {
  const merged = mergeShared([
    { d: "laptop", t: "habit", block: "social", at: NOW - 60 * MIN },
    { d: "phone", t: "habit", block: "social", at: NOW - 58 * MIN }, // the same, heard by sync
    { d: "phone", t: "habit", block: "social", at: NOW - 10 * MIN }, // done again later
    { d: "laptop", t: "unlock", block: "social", ms: 5 * MIN, start: NOW - 40 * MIN, at: NOW - 35 * MIN },
    { d: "phone", t: "unlock", block: "social", ms: 6 * MIN, start: NOW - 40 * MIN, at: NOW - 34 * MIN },
    tried("phone", "reddit.com", NOW - 5 * MIN),
    tried("laptop", "reddit.com", NOW - 5 * MIN),
  ]);
  assert.deepEqual(merged.filter((e) => e.t === "habit").map((e) => e.dev), ["laptop", "phone"], "each on the device that logged it first");
  const unlocks = merged.filter((e) => e.t === "unlock");
  assert.deepEqual(unlocks.map((e) => [e.ms, e.dev]), [[5 * MIN, "laptop"]], "the first to log it");
  assert.deepEqual(merged.filter((e) => e.t === "blocked").map((e) => e.dev), ["phone", "laptop"], "a try is one device's");
  // An unlock from before sessions were named: the same one on both devices within two minutes.
  const old = mergeShared([
    { d: "phone", t: "unlock", block: "social", ms: 5 * MIN, at: NOW - 10 * MIN },
    { d: "laptop", t: "unlock", block: "social", ms: 5 * MIN, at: NOW - 9 * MIN },
    { d: "laptop", t: "unlock", block: "social", ms: 5 * MIN, at: NOW - 2 * MIN },
  ]);
  assert.deepEqual(old.map((e) => e.dev), ["phone", "laptop"]);
});

test("an emergency unlock belongs to every device, and shows under each", () => {
  const events = mergeShared([tried("phone", "reddit.com", TODAY + HOUR)], { [`social@${TODAY + 2 * HOUR}`]: TODAY + 2 * HOUR });
  const e = events.find((x) => x.t === "emergency");
  assert.deepEqual([e.block, e.dev, e.at], ["social", "", TODAY + 2 * HOUR]);
  for (const device of ["all", "phone", "laptop"]) {
    const days = compute({ events, blocks, limits: {}, now: NOW, zone: ZONE }, { range: "today", device }).timeline;
    assert.ok(days[0].rows.some((r) => r.t === "emergency"), device);
  }
});

test("ranges are the devices' days, and the device filter keeps shared events", () => {
  const events = mergeShared([
    tried("phone", "reddit.com", TODAY + 1 * MIN), // 00:01 Wednesday in Tokyo
    tried("phone", "reddit.com", TODAY - 1 * MIN), // 23:59 Tuesday: yesterday there
    tried("laptop", "steam", TODAY - 6 * DAY + HOUR), // six days back: in the week
    tried("laptop", "steam", TODAY - 7 * DAY + HOUR), // seven: not
    { d: "laptop", t: "unlock", block: "social", ms: 10 * MIN, start: TODAY + HOUR, at: TODAY + HOUR + 10 * MIN },
    { d: "phone", t: "bought", block: "yt,games", ms: 5 * MIN, at: TODAY + 2 * HOUR },
    { d: "laptop", t: "break", ms: 15 * MIN, at: TODAY + 3 * HOUR },
  ]);
  const input = { events, blocks, limits: {}, now: NOW, zone: ZONE };
  assert.equal(compute(input, { range: "today" }).figures.tries, 1);
  assert.equal(compute(input, { range: "week" }).figures.tries, 3);
  assert.equal(compute(input, { range: "month" }).figures.tries, 4);
  const phone = compute(input, { range: "today", device: "phone" }).figures;
  assert.deepEqual([phone.tries, phone.unlockedMs, phone.boughtMs, phone.breaks], [1, 0, 5 * MIN, 0]);
  const laptop = compute(input, { range: "today", device: "laptop" }).figures;
  assert.deepEqual([laptop.tries, laptop.unlockedMs, laptop.boughtMs, laptop.breaks], [0, 10 * MIN, 0, 1], "the unlock is the laptop's, which logged it");
  // One block alone: a purchase past several counts for the first of them still there.
  const yt = compute(input, { range: "today", block: "yt" }).figures;
  assert.deepEqual([yt.tries, yt.boughtMs, yt.unlockedMs], [0, 5 * MIN, 0]);
  assert.equal(compute(input, { range: "today", block: "games" }).figures.boughtMs, 0);
  // Today goes by the hour, in the devices' zone; the heatmap by their weekday.
  const today = compute(input, { range: "today" });
  assert.equal(today.bars.length, 24);
  assert.deepEqual(today.bars[0].parts, [{ block: "social", n: 1 }]);
  assert.equal(today.heat[2][0], 1, "Wednesday, 00:00");
  const week = compute(input, { range: "week" });
  assert.equal(week.bars.length, 7);
  assert.deepEqual(week.bars.map((b) => b.total), [1, 0, 0, 0, 0, 1, 1]);
});

test("a stacked bar has a part per block in list order, and one for what no block covers", () => {
  const events = mergeShared([
    tried("laptop", "steam", TODAY + HOUR),
    tried("phone", "unknown.example", TODAY + HOUR),
    tried("phone", "com.instagram.android", TODAY + HOUR, "Instagram"),
    tried("phone", "com.instagram.android", TODAY + HOUR, "Instagram"),
  ]);
  const bar = compute({ events, blocks, limits: {}, now: NOW, zone: ZONE }, { range: "today" }).bars[1];
  assert.deepEqual(bar.parts, [{ block: "social", n: 2 }, { block: "games", n: 1 }, { block: null, n: 1 }]);
  assert.equal(bar.total, 4);
});

test("clean days: none tried, bought past or unlocked in an emergency, back to the log's first day", () => {
  const streaks = (events, view = {}) => Object.fromEntries(compute({ events, blocks, limits: {}, now: NOW, zone: ZONE }, { range: "month", ...view }).perBlock.map((p) => [p.id, p.streak]));
  const events = mergeShared([
    { d: "phone", t: "break", ms: 1, at: TODAY - 10 * DAY }, // the log begins ten days ago
    { d: "laptop", t: "break", ms: 1, at: TODAY - 10 * DAY },
    tried("phone", "reddit.com", TODAY - 3 * DAY + HOUR),
    tried("laptop", "steam", TODAY + HOUR),
    { d: "phone", t: "bought", block: "yt", ms: 5 * MIN, at: TODAY - DAY + HOUR },
  ], { [`a@${TODAY - 2 * DAY}`]: TODAY - 2 * DAY });
  const all = streaks(events);
  assert.equal(all.social, 3, "today, yesterday and the day before");
  assert.equal(all.games, 0, "tried today");
  assert.equal(all.yt, 1, "bought past yesterday");
  assert.equal(all.a, 2, "unlocked in an emergency two days ago");
  assert.equal(all.b, 11, "nothing since the log began");
  // On the laptop alone, the phone's try doesn't count against it.
  assert.equal(streaks(events, { device: "laptop" }).social, 11);
  // An empty log has no clean days to show.
  assert.deepEqual(Object.values(streaks([])).filter((n) => n !== 0), []);
});

test("a limit's use day by day: devices add up, or the one that used most when each has its own", () => {
  const record = {
    "phone-1": { [TODAY]: 20 * MIN, [TODAY - DAY]: 35 * MIN },
    "laptop-1": { [TODAY]: 5 * MIN },
  };
  const shared = limitUse(record, blocks[1], { zone: ZONE, first: dayOf(ZONE, NOW) - 6, today: dayOf(ZONE, NOW) });
  assert.deepEqual([shared.used, shared.tracked, shared.over, shared.allowance], [60 * MIN, 2, 1, 60 * MIN]);
  assert.equal(shared.days.at(-1).used, 25 * MIN);
  assert.equal(shared.days[0].used, null, "a day nobody reported");
  const own = limitUse(record, { ...blocks[1], perDevice: true }, { zone: ZONE, first: dayOf(ZONE, NOW), today: dayOf(ZONE, NOW) });
  assert.equal(own.used, 20 * MIN);
  const laptop = limitUse(record, blocks[1], { zone: ZONE, first: dayOf(ZONE, NOW), today: dayOf(ZONE, NOW), device: "laptop" });
  assert.equal(laptop.used, 5 * MIN);
});

test("a limit the server has kept no day of shows today's use, as the shared state has it", () => {
  const input = { events: [], blocks, now: NOW, zone: ZONE, usedToday: { yt: 12 * MIN } };
  const yt = (limits, device = "all") => compute({ ...input, limits }, { range: "week", device }).perBlock.find((p) => p.id === "yt").limit;
  assert.equal(yt({}).today, 12 * MIN);
  assert.equal(yt({ yt: { "phone-1": { [TODAY]: 20 * MIN } } }).today, undefined, "the server's record when it has one");
  assert.equal(yt({}, "phone").today, undefined, "the state's figure is every device's");
});

test("the history runs newest first, a run of tries at one thing on one device as one row", () => {
  const events = mergeShared([
    tried("phone", "reddit.com", TODAY + HOUR),
    tried("phone", "reddit.com", TODAY + HOUR + 5 * MIN),
    tried("phone", "reddit.com", TODAY + HOUR + 20 * MIN),
    tried("laptop", "reddit.com", TODAY + HOUR + 21 * MIN),
    tried("phone", "reddit.com", TODAY + 3 * HOUR),
    tried("phone", "reddit.com", TODAY - HOUR),
  ]);
  const days = timeline(events, blocks, ZONE);
  assert.deepEqual(days.map((d) => d.tries), [5, 1]);
  assert.deepEqual(days[0].rows.map((r) => [r.dev, r.n]), [["phone", 1], ["laptop", 1], ["phone", 3]]);
  assert.equal(days[0].rows[2].from, TODAY + HOUR);
  assert.deepEqual(days[0].rows[0].blocks, ["social"]);
});

test("a try shows what was tried by its own icon: a site the block names, an app by the device it was tried on", () => {
  const key = (d, target, name) => tryKey({ ...tried(d, target, 0, name), dev: d }, blocks);
  assert.equal(key("phone", "com.instagram.android", "Instagram"), "app:com.instagram.android");
  assert.equal(key("laptop", "steam", "Steam"), "desk:steam");
  assert.equal(key("phone", "m.youtube.com"), "site:youtube.com", "the block's site, whose icon there is");
  assert.equal(key("laptop", "www.reddit.com"), "site:reddit.com");
  assert.equal(key("laptop", "example.org"), "site:example.org", "a site no block names any more: its own host");
  // The history's rows and the most tried carry them; other events have none.
  const events = mergeShared([
    tried("phone", "com.instagram.android", NOW - 3 * HOUR, "Instagram"),
    tried("laptop", "m.youtube.com", NOW - 2 * HOUR),
    { d: "laptop", t: "unlock", block: "social", ms: 5 * MIN, at: NOW - HOUR },
  ]);
  assert.deepEqual(timeline(events, blocks, ZONE)[0].rows.map((r) => r.icon), [null, "site:youtube.com", "app:com.instagram.android"]);
  const data = compute({ events, blocks, limits: {}, now: NOW, zone: ZONE }, { range: "today" });
  assert.deepEqual(data.top.map((t) => [t.name, t.icon]), [["Instagram", "app:com.instagram.android"], ["m.youtube.com", "site:youtube.com"]]);
});

test("the most tried is all of it, the page showing the first eight until asked for more", () => {
  const events = mergeShared(Array.from({ length: 11 }, (_, i) => tried("laptop", `site${i}.example.com`, NOW - (i + 1) * MIN)));
  assert.equal(compute({ events, blocks, limits: {}, now: NOW, zone: ZONE }, { range: "today" }).top.length, 11);
});

test("each block brings its icons, or the ones its page worked out", () => {
  assert.deepEqual(blocks[0].logos.items.map((x) => x.key), ["app:com.instagram.android", "site:reddit.com", "site:x.com"]);
  const given = { items: [{ key: "desk:steam", name: "Steam" }], extra: 1 };
  assert.equal(normalizeBlocks([{ id: "g", name: "G", apps: ["steam"], sites: [], logos: given }])[0].logos, given);
  const perBlock = compute({ events: [], blocks, limits: {}, now: NOW, zone: ZONE }, {}).perBlock;
  assert.equal(perBlock[0].logos, blocks[0].logos, "By block draws them");
});

test("a day starts at midnight where the devices are, across a change of the clocks", () => {
  assert.equal(dayStart(ZONE, dayOf(ZONE, NOW)), TODAY);
  // Europe/Berlin went to summer time on 29 Mar 2026: that day had 23 hours.
  const day = dayOf("Europe/Berlin", Date.UTC(2026, 2, 29, 12));
  assert.equal(dayStart("Europe/Berlin", day + 1) - dayStart("Europe/Berlin", day), 23 * HOUR);
});

test("each figure has the period before's: yesterday, or the 7 or 30 days before, once the log reaches back", () => {
  const events = mergeShared([
    tried("phone", "reddit.com", TODAY + HOUR),
    tried("phone", "reddit.com", TODAY - HOUR), // yesterday
    tried("phone", "reddit.com", TODAY - 2 * HOUR),
    { d: "laptop", t: "unlock", block: "social", ms: 10 * MIN, start: TODAY - 3 * HOUR, at: TODAY - 3 * HOUR },
    tried("laptop", "steam", TODAY - 8 * DAY), // the 7 days before this week
    tried("laptop", "steam", TODAY - 13 * DAY + HOUR), // their first
    tried("laptop", "steam", TODAY - 14 * DAY + HOUR), // the log's first day, before them
  ]);
  const input = { events, blocks, limits: {}, now: NOW, zone: ZONE };
  const today = compute(input, { range: "today" });
  assert.deepEqual([today.figures.tries, today.before.tries, today.before.unlockedMs], [1, 2, 10 * MIN]);
  const week = compute(input, { range: "week" });
  assert.deepEqual([week.figures.tries, week.before.tries], [3, 2]);
  assert.equal(compute(input, { range: "week", device: "phone" }).before.tries, 0, "the device filter holds for it too");
  // The log begins within these 30 days: "0 before" would be about days it never saw.
  assert.equal(compute(input, { range: "month" }).before, null);
  assert.equal(compute({ ...input, events: [] }, { range: "today" }).before, null, "nothing logged at all");
  // Begun in the middle of the 7 days before: not all of them seen, so nothing to set beside.
  const late = mergeShared([tried("phone", "reddit.com", TODAY - 10 * DAY), tried("phone", "reddit.com", TODAY + HOUR)]);
  assert.equal(compute({ ...input, events: late }, { range: "week" }).before, null);
});

test("90 days show the 90 and nothing beside them: only 120 are kept", () => {
  const log = Array.from({ length: 120 }, (_, i) => tried("phone", "reddit.com", TODAY - i * DAY + HOUR));
  const usage = { phone: Object.fromEntries(Array.from({ length: 120 }, (_, i) => [new Date((dayOf(ZONE, NOW) - i) * DAY).toISOString().slice(0, 10), { apps: { "com.game": MIN } }])) };
  // An emergency unlock is kept for good, so the log seems to begin long before it does.
  const input = { events: mergeShared(log, { [`yt@${TODAY - 300 * DAY}`]: TODAY - 300 * DAY }), blocks, limits: {}, now: NOW, zone: ZONE, usage };
  const quarter = compute(input, { range: "quarter" });
  assert.deepEqual([quarter.days, quarter.bars.length, quarter.figures.tries], [90, 90, 90]);
  assert.equal(quarter.before, null, "30 days of tries aren't the 90 days before");
  assert.equal(quarter.screen.total, 90 * MIN);
  assert.equal(quarter.screen.apps[0].before, undefined);
  const month = compute(input, { range: "month" });
  assert.deepEqual([month.before.tries, month.screen.apps[0].before], [30, 30 * MIN]);
});

test("the busiest hour of the week is the first of the busiest, Monday 00:00 onwards, as the phone has it", () => {
  // Wednesday 18 Nov in Tokyo: two at 05:00 and two at 09:00; Tuesday: one at 23:00.
  const events = mergeShared([
    tried("phone", "reddit.com", TODAY + 9 * HOUR + MIN), tried("phone", "x.com", TODAY + 9 * HOUR + 2 * MIN),
    tried("phone", "reddit.com", TODAY + 5 * HOUR), tried("laptop", "steam", TODAY + 5 * HOUR + MIN),
    tried("phone", "reddit.com", TODAY - HOUR),
  ]);
  const data = compute({ events, blocks, limits: {}, now: NOW, zone: ZONE }, { range: "week" });
  assert.deepEqual(data.peak, { day: 2, hour: 5, n: 2 });
  assert.equal(compute({ events: [], blocks, limits: {}, now: NOW, zone: ZONE }, { range: "week" }).peak, null);
});

test("each block's tries over the range, by day, or by hour today up to now", () => {
  const events = mergeShared([
    tried("phone", "reddit.com", TODAY + HOUR),
    tried("phone", "reddit.com", TODAY + 2 * HOUR),
    tried("laptop", "steam", TODAY - 2 * DAY + HOUR),
  ]);
  const input = { events, blocks, limits: {}, now: NOW, zone: ZONE };
  const week = Object.fromEntries(compute(input, { range: "week" }).perBlock.map((p) => [p.id, p.spark]));
  assert.deepEqual(week.social, [0, 0, 0, 0, 0, 0, 2]);
  assert.deepEqual(week.games, [0, 0, 0, 0, 1, 0, 0]);
  const today = compute(input, { range: "today" });
  assert.equal(today.nowHour, 12);
  const social = today.perBlock.find((p) => p.id === "social").spark;
  assert.equal(social.length, 13, "00:00 to 12:00, nothing drawn for hours still to come");
  assert.deepEqual([social[1], social[2]], [1, 1]);
});

test("a block's day so far, for its card: its tries, unlocks and their time, minutes bought", () => {
  const events = mergeShared([
    tried("phone", "reddit.com", TODAY + HOUR),
    tried("laptop", "com.instagram.android", TODAY + 2 * HOUR, "Instagram"),
    tried("phone", "reddit.com", TODAY - HOUR), // yesterday
    { d: "laptop", t: "unlock", block: "social", ms: 12 * MIN, start: TODAY + 3 * HOUR, at: TODAY + 3 * HOUR },
    { d: "phone", t: "unlock", block: "social", ms: 12 * MIN, start: TODAY + 3 * HOUR, at: TODAY + 3 * HOUR + MIN }, // the same one
    { d: "phone", t: "bought", block: "yt", ms: 5 * MIN, at: TODAY + 4 * HOUR },
  ]);
  const days = dayByBlock({ events, blocks, now: NOW, zone: ZONE });
  assert.deepEqual(days.get("social"), { tries: 2, unlocks: 1, unlockedMs: 12 * MIN, boughtMs: 0, would: 0 });
  assert.deepEqual(days.get("yt"), { tries: 0, unlocks: 0, unlockedMs: 0, boughtMs: 5 * MIN, would: 0 });
  assert.equal(dayLine(days.get("social")), "2 tries · 12 min open");
  assert.equal(dayLine(days.get("yt")), "0 tries · 5 min bought");
  assert.equal(dayLine({ tries: 1, unlocks: 0, unlockedMs: 0, boughtMs: 0 }), "1 try");
});

test("what a block that only watches let through is no blocked try, and is said apart (I63)", () => {
  const would = (d, target, at, block = "social") => ({ d, t: "would", block, target, at });
  const events = mergeShared([
    tried("phone", "com.instagram.android", TODAY - DAY, "Instagram"),
    would("phone", "com.instagram.android", TODAY + HOUR),
    would("phone", "com.instagram.android", TODAY + HOUR + 5 * MIN),
    would("phone", "reddit.com", TODAY + 2 * HOUR),
    would("laptop", "steam", TODAY + 3 * HOUR, "games"),
  ]);
  const input = { events, blocks, now: NOW, zone: ZONE, usageNames: { steam: "Steam" } };
  assert.equal(compute(input, { range: "today" }).figures.tries, 0);
  assert.equal(compute(input, { range: "today" }).perBlock.find((p) => p.id === "social").streak, 1, "nor does it end its clean days");
  const days = dayByBlock({ events, blocks, now: NOW, zone: ZONE });
  assert.equal(dayLine(days.get("social")), "3 let through");
  assert.equal(dayLine({ ...days.get("social"), tries: 2 }), "2 tries · 3 let through");
  // In the history, a run of them is a row, with the app's name though the event has only its id.
  const [day] = compute(input, { range: "week" }).timeline;
  assert.deepEqual(day.rows.map((r) => [r.t, r.name ?? r.target, r.n, r.site, r.icon, r.blocks]), [
    ["would", "Steam", 1, false, "desk:steam", ["games"]],
    ["would", "reddit.com", 1, true, "site:reddit.com", ["social"]],
    ["would", "Instagram", 2, false, "app:com.instagram.android", ["social"]],
  ]);
  assert.equal(day.tries, 0);
});

test("a rule changed is a row of the history, under its block, on the device it was changed on (I59)", () => {
  const rule = (what, block, at, more = {}) => ({ d: "phone", t: "rule", what, block, name: "Feeds", at, ...more });
  const events = mergeShared([
    rule("off", "social", TODAY + HOUR, { ms: DAY }),
    rule("off", "social", TODAY + HOUR + MIN, { ms: DAY, d: "laptop" }), // the other device's is another change
    rule("delete", "gone", TODAY + 2 * HOUR),
    tried("phone", "reddit.com", TODAY + 3 * HOUR),
  ]);
  const data = compute({ events, blocks, now: NOW, zone: ZONE }, { range: "today" });
  assert.deepEqual(data.timeline[0].rows.map((r) => [r.t, r.what, r.dev, r.blocks, r.name]), [
    ["blocked", undefined, "phone", ["social"], "reddit.com"],
    ["rule", "delete", "phone", [], "Feeds"], // its block is gone: the name it had
    ["rule", "off", "laptop", ["social"], "Feeds"],
    ["rule", "off", "phone", ["social"], "Feeds"],
  ]);
  assert.equal(data.figures.tries, 1);
  const one = compute({ events, blocks, now: NOW, zone: ZONE }, { range: "today", block: "social", device: "laptop" });
  assert.deepEqual(one.timeline[0].rows.map((r) => [r.t, r.dev]), [["rule", "laptop"]]);
});

test("each day's use goes against that day's own limit (I65)", () => {
  const TODAY_DAY = dayOf(ZONE, NOW); // a Wednesday
  const of = (b) => normalizeBlocks([{ id: "yt", name: "YouTube", dailyAllowanceMs: 30 * MIN, ...b }])[0];
  const record = { "phone-1": { [TODAY]: 25 * MIN, [TODAY - DAY]: 35 * MIN } };
  const range = { zone: ZONE, first: TODAY_DAY - 6, today: TODAY_DAY };
  const tuesday = limitUse(record, of({ limitByDay: { 2: 60 * MIN } }), range);
  assert.deepEqual([tuesday.allowance, tuesday.daily, tuesday.over], [90 * MIN, 45 * MIN, 0]);
  const down = limitUse(record, of({ stepDown: { toMs: 10 * MIN, stepMs: 10 * MIN, fromDay: TODAY_DAY - 7 } }), range);
  assert.deepEqual([down.allowance, down.over], [50 * MIN, 2], "20 min from today, 30 before");
  assert.equal(limitUse({}, of({ limitByDay: { 3: 20 * MIN } }), range).daily, 20 * MIN, "today's, with no day of it kept");
  // The laptop's /api/history says the everyday minutes as dailyMs too.
  assert.equal(normalizeBlocks([{ id: "x", dailyMs: 5 * MIN, limitByDay: { 3: 9 * MIN } }])[0].limitOn(TODAY_DAY), 9 * MIN);
  // What yesterday left is today's alone.
  const input = { events: [], blocks: [of({})], limits: { yt: record }, now: NOW, zone: ZONE, limitToday: { yt: 40 * MIN } };
  assert.equal(compute(input, { range: "today" }).perBlock[0].limit.daily, 40 * MIN);
  assert.equal(compute(input, { range: "week" }).perBlock[0].limit.daily, 35 * MIN);
});

test("a history day's head: its tries by block, unlocks and their time, minutes bought", () => {
  const events = mergeShared([
    tried("phone", "reddit.com", TODAY + HOUR),
    tried("phone", "reddit.com", TODAY + HOUR + MIN),
    tried("laptop", "steam", TODAY + 2 * HOUR),
    tried("phone", "unknown.example", TODAY + 2 * HOUR),
    { d: "laptop", t: "unlock", block: "social", ms: 10 * MIN, start: TODAY + 3 * HOUR, at: TODAY + 3 * HOUR },
    { d: "phone", t: "bought", block: "yt", ms: 5 * MIN, at: TODAY + 4 * HOUR },
  ]);
  const [day] = timeline(events, blocks, ZONE);
  assert.deepEqual([day.tries, day.unlocks, day.unlockedMs, day.boughtMs], [4, 1, 10 * MIN, 5 * MIN]);
  assert.deepEqual(day.parts, new Map([["social", 2], ["games", 1], [null, 1]]), "what no block covers too");
});

// ---- screen time ----------------------------------------------------------------------------

/** The days around NOW as the server names them. */
const named = (back) => new Date((dayOf(ZONE, NOW) - back) * DAY).toISOString().slice(0, 10);
const usage = {
  laptop: {
    [named(0)]: { apps: { zen: 90 * MIN, steam: 30 * MIN, "org.example.Tiny": 20_000 }, sites: { "youtube.com": 40 * MIN, "example.org": 10 * MIN } },
    [named(1)]: { apps: { zen: 60 * MIN }, sites: { "youtube.com": 5 * MIN } },
    [named(9)]: { apps: { zen: 600 * MIN }, sites: {} }, // before the week
  },
  phone: { [named(0)]: { apps: { "com.google.android.youtube": 15 * MIN }, sites: { "youtube.com": 6 * MIN } } },
};
const today = dayOf(ZONE, NOW);

test("a day's screen time on a device is its apps' time, a site's being part of its browser's", () => {
  const st = screenTime(usage, { zen: "Zen Browser" }, { first: today - 6, today });
  assert.equal(st.days.length, 7);
  // The app under a minute counts toward the day, though it isn't a row.
  assert.deepEqual(st.days[6], { day: today, total: 135 * MIN + 20_000, phone: 15 * MIN, laptop: 120 * MIN + 20_000 });
  assert.deepEqual(st.days[5], { day: today - 1, total: 60 * MIN, phone: 0, laptop: 60 * MIN });
  assert.equal(st.total, 195 * MIN + 20_000);
  assert.equal(st.laptop, 180 * MIN + 20_000);
  // Apps by device, most first, named where a name came; under a minute left out.
  assert.deepEqual(st.apps.map((a) => [a.dev, a.name, a.ms]), [
    ["laptop", "Zen Browser", 150 * MIN], ["laptop", "steam", 30 * MIN], ["phone", "com.google.android.youtube", 15 * MIN],
  ]);
  // A site is one row, each device's part beside it.
  const yt = st.sites.find((x) => x.key === "youtube.com");
  assert.deepEqual([yt.ms, yt.laptop, yt.phone], [51 * MIN, 45 * MIN, 6 * MIN]);
});

test("screen time on one device, and for one block", () => {
  const laptopOnly = screenTime(usage, {}, { first: today, today, device: "laptop" });
  assert.equal(laptopOnly.total, 120 * MIN + 20_000);
  assert.equal(laptopOnly.phone, 0);
  // The YouTube block covers its app on the phone and its site everywhere: their time, nothing else.
  const yt = screenTime(usage, {}, { first: today, today, block: "yt", blocks });
  assert.deepEqual(yt.apps.map((a) => a.key), ["com.google.android.youtube"]);
  assert.deepEqual(yt.sites.map((x) => x.key), ["youtube.com"]);
  assert.equal(yt.total, 15 * MIN + 46 * MIN);
});

test("the phone's screen time shows beside the laptop's, its apps by the names the phone sent", () => {
  // As the server keeps them: the phone sends its packages and their names, as the laptop does.
  const both = {
    laptop: { [named(0)]: { apps: { zen: 60 * MIN }, sites: { "example.org": 20 * MIN } } },
    phone: {
      [named(0)]: { apps: { "com.example.reader": 45 * MIN, "com.example.chat": 5 * MIN }, sites: { "example.org": 10 * MIN } },
      [named(1)]: { apps: { "com.example.reader": 30 * MIN }, sites: {} },
    },
  };
  const names = { zen: "Zen Browser", "com.example.reader": "Reader", "com.example.chat": "Chat" };
  const st = screenTime(both, names, { first: today - 1, today });
  assert.deepEqual([st.phone, st.laptop, st.total], [80 * MIN, 60 * MIN, 140 * MIN]);
  assert.deepEqual(st.days.map((d) => [d.phone, d.laptop]), [[30 * MIN, 0], [50 * MIN, 60 * MIN]]);
  assert.deepEqual(st.apps.map((a) => [a.dev, a.name, a.ms]), [
    ["phone", "Reader", 75 * MIN], ["laptop", "Zen Browser", 60 * MIN], ["phone", "Chat", 5 * MIN],
  ]);
  const site = st.sites.find((x) => x.key === "example.org");
  assert.deepEqual([site.ms, site.phone, site.laptop], [30 * MIN, 10 * MIN, 20 * MIN]);
  // Phone picked: the phone's alone.
  const phone = screenTime(both, names, { first: today - 1, today, device: "phone" });
  assert.deepEqual([phone.total, phone.laptop], [80 * MIN, 0]);
  assert.deepEqual(phone.apps.map((a) => a.name), ["Reader", "Chat"]);
  // And the page's card has both, as the status page and the laptop's page draw it.
  const page = compute({ events: [], blocks, now: NOW, zone: ZONE, usage: both, usageNames: names }, { range: "week" });
  assert.deepEqual([page.screen.phone, page.screen.laptop], [80 * MIN, 60 * MIN]);
});

test("the page has screen time only when there is a count to show", () => {
  const input = { events: [], blocks, now: NOW, zone: ZONE };
  assert.equal(compute(input, { range: "week" }).screen, null);
  const withUse = compute({ ...input, usage, usageNames: {} }, { range: "today" });
  assert.equal(withUse.screen.total, 135 * MIN + 20_000);
});

test("I70: everything covers every app and site but its exceptions", () => {
  const all = normalizeBlocks([{
    id: "all", name: "All", everything: true,
    exceptApps: ["com.maps"], exceptSites: ["docs.example.org"],
  }])[0];
  assert.equal(coversApp(all, "com.game"), true);
  assert.equal(coversApp(all, "com.maps"), false);
  assert.equal(coversSite(all, "reddit.com"), true);
  assert.equal(coversSite(all, "docs.example.org"), false);
  assert.equal(blockOf([all], "com.game").id, "all");
  assert.equal(blockOf([all], "com.maps"), null);
  assert.equal(blockOf([all], "docs.example.org"), null);
  assert.equal(blockOf([all], "news.example.org").id, "all");
  const use = { phone: { [named(0)]: { apps: { "com.game": 40 * MIN, "com.maps": 20 * MIN }, sites: { "reddit.com": 15 * MIN, "docs.example.org": 10 * MIN } } } };
  const st = screenTime(use, {}, { first: today, today, block: "all", blocks: [all] });
  assert.deepEqual(st.apps.map((a) => a.key), ["com.game"]);
  assert.deepEqual(st.sites.map((x) => x.key), ["reddit.com"]);
  assert.equal(st.total, 55 * MIN);
});

test("#31: time with a rule vs without", () => {
  const all = normalizeBlocks([{ id: "all", everything: true, exceptApps: ["com.maps"] }])[0];
  const use = { phone: { [named(0)]: { apps: { "com.game": 40 * MIN, "com.maps": 20 * MIN, "com.notes": 10 * MIN } } } };
  const top = [
    { key: "com.game", site: false, n: 3 },
    { key: "com.maps", site: false, n: 2 },
  ];
  const split = ruleCovered(use, { first: today, today, blocks: [all], top });
  assert.deepEqual([split.withMs, split.withoutMs, split.withTries, split.withoutTries], [50 * MIN, 20 * MIN, 3, 2]);
  const watching = normalizeBlocks([{ id: "all", everything: true, watchSinceWall: 1 }])[0];
  const none = ruleCovered(use, { first: today, today, blocks: [watching], top: [] });
  assert.deepEqual([none.withMs, none.withoutMs], [0, 70 * MIN]);
});

test("#32: before and after a rule change", () => {
  const events = mergeShared([
    { d: "phone", t: "rule", what: "lock", block: "yt", name: "YouTube", at: TODAY - 2 * DAY + 12 * HOUR, ms: DAY },
  ]);
  const use = {
    phone: {
      [named(0)]: { apps: { "com.google.android.youtube": 10 * MIN }, sites: {} },
      [named(1)]: { apps: { "com.google.android.youtube": 5 * MIN }, sites: {} },
      [named(2)]: { apps: { "com.google.android.youtube": 30 * MIN }, sites: {} },
      [named(3)]: { apps: { "com.google.android.youtube": 40 * MIN }, sites: {} },
      [named(4)]: { apps: { "com.google.android.youtube": 20 * MIN }, sites: {} },
    },
  };
  const got = beforeAfterRule(events, blocks, use, { now: NOW, zone: ZONE });
  assert.equal(got.block, "yt");
  assert.equal(got.what, "lock");
  // Change at Monday noon; now is Wednesday noon: Monday+Tuesday after (today's noon is not yet), Sat+Sun before.
  assert.equal(got.afterMs, 35 * MIN);
  assert.equal(got.beforeMs, 60 * MIN);
  assert.equal(beforeAfterRule([], blocks, use, { now: NOW, zone: ZONE }), null);
});

test("#32: a change long ago is compared over what is kept before it", () => {
  const events = mergeShared([{ d: "phone", t: "rule", what: "lock", block: "yt", name: "YouTube", at: TODAY - 80 * DAY + 12 * HOUR }]);
  const use = { phone: Object.fromEntries(Array.from({ length: 121 }, (_, i) => [named(i), { apps: { "com.google.android.youtube": 10 * MIN } }])) };
  const got = beforeAfterRule(events, blocks, use, { now: NOW, zone: ZONE });
  assert.equal(got.beforeMs, 40 * 10 * MIN);
  assert.equal(got.afterMs, got.beforeMs, "the same every day: 80 days against 40 would say it doubled");
});

test("#33: pickups a day from day.pickups", () => {
  const use = {
    phone: {
      [named(0)]: { apps: {}, sites: {}, day: { pickups: 40, first: TODAY + 7 * HOUR, last: TODAY + 22 * HOUR } },
      [named(1)]: { apps: {}, sites: {}, day: { pickups: 25 } },
      [named(2)]: { apps: {}, sites: {}, day: { pickups: 0 } },
    },
  };
  const got = pickupsOf(use, { first: today - 6, today });
  assert.equal(got.total, 65);
  assert.deepEqual(got.days.map((d) => d.pickups), [25, 40]);
  const page = compute({ events: [], blocks, now: NOW, zone: ZONE, usage: use }, { range: "week" });
  assert.equal(page.pickups.total, 65);
});

test("each app's and site's time comes with the stretch before's, on the devices shown", () => {
  const input = { events: [], blocks, limits: {}, now: NOW, zone: ZONE, usage, usageNames: { zen: "Zen Browser" } };
  // Today against yesterday: Zen 90 min, an hour the day before; Steam none then.
  const day = compute(input, { range: "today" }).screen;
  assert.deepEqual(day.apps.map((a) => [a.key, a.ms, a.before]), [
    ["zen", 90 * MIN, 60 * MIN], ["steam", 30 * MIN, 0], ["com.google.android.youtube", 15 * MIN, 0],
  ]);
  assert.deepEqual(day.sites.find((x) => x.key === "youtube.com").before, 5 * MIN);
  // This week against the 7 days before: day 9 had 10 h of Zen.
  const week = compute(input, { range: "week" }).screen;
  assert.equal(week.apps.find((a) => a.key === "zen").before, 600 * MIN);
  assert.equal(week.sites.find((x) => x.key === "youtube.com").before, 0);
  // Nothing counted in the 30 days before: no figure, rather than "0" for days nobody counted.
  const month = compute(input, { range: "month" }).screen;
  assert.equal(month.apps[0].before, undefined);
  // On the phone alone, the laptop's day before is left out, as its rows are.
  const phone = compute(input, { range: "today", device: "phone" }).screen;
  assert.equal(phone.apps[0].before, undefined, "the phone had nothing yesterday");
});
