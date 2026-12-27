// The status page's reading of the shared state (server/web/blocks.js) against the engine's rules
// (docs/domain-contract.md §2.2, I39, I44, I50, I52, I54).
//
//     node --test server        (from the repo root)
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

// Viewed from a browser in another zone than the devices': its day and hours are not theirs.
process.env.TZ = "America/Los_Angeles";
const { blockStatus, chips, today, limitToday, limitNotes, capsToday, windDownLeft, inForce, dayTime, outsideOn, bankLeft } = await import("./web/blocks.js");
const { limitOn } = await import("./web/ui.js");

const MIN = 60_000;
const DAY = 86_400_000;
/** 12:00 on a Wednesday in Tokyo, where the phone set its zone; 19:00 on the Tuesday here. */
const NOW = new Date(Date.UTC(2026, 10, 18, 3, 0));
/** Midnight in Tokyo: the devices' day start. */
const DAY_START = Date.UTC(2026, 10, 17, 15, 0);
const EVERY_DAY = { activeDays: [1, 2, 3, 4, 5, 6, 7], activeWindow: null, moreWindows: [] };
const hours = (from, to, days = EVERY_DAY.activeDays) => ({ activeDays: days, activeWindow: { startMinuteOfDay: from * 60, endMinuteOfDay: to * 60 }, moreWindows: [] });

/** A block as the devices write it: every field there (encodeDefaults). */
const block = (over = {}) => ({
  id: "b", name: "Feeds", enabled: true, mode: "HABIT", schedule: EVERY_DAY, enforcementTier: "SOFT",
  trigger: { type: "CHECKLIST", requiredAmount: -1, unit: "ITEMS" }, reward: { unlockDurationMs: 5 * MIN, creditTtlMs: 2 * 3600_000 },
  dailyAllowanceMs: 0, sessionMs: 0, sessionBreakMs: 0, perDevice: false, lockdownMs: 0, selfPaced: false,
  devices: "BOTH", blockedHours: null, habitFirst: false, lock: null, opensPerDay: 0, openWaitS: 0, ...over,
});
const doc = (over = {}) => ({ zones: { phone: { zone: "Asia/Tokyo", atWall: NOW.getTime() - DAY } }, ...over });
/** The phone's use of block "b" today. */
const used = (ms, opens = 0) => ({ allowance: { b: { phone: { dayStartWall: DAY_START, ms, atWall: NOW.getTime() - MIN, opens } } } });
const pause = { startedAtMonotonic: 0, startedAtWall: NOW.getTime() - MIN, durationMs: 15 * MIN };
const session = { b: { blockId: "b", startedAtMonotonic: 0, startedAtWall: NOW.getTime() - MIN, durationMs: 5 * MIN } };
const locked = { untilWall: NOW.getTime() + DAY, setAtWall: NOW.getTime() - DAY };

const status = (d, b) => blockStatus(d, b, NOW);

test("a habit block with a daily limit gives its free minutes first, then asks for the habit (I44)", () => {
  const b = block({ dailyAllowanceMs: 30 * MIN });
  assert.deepEqual(status(doc(used(10 * MIN)), b), ["open", "20 of 30 min left today"]);
  assert.equal(status(doc(used(30 * MIN)), b)[0], "blocked");
  assert.match(status(doc(used(30 * MIN)), b)[1], /habit/);
  assert.equal(status(doc({ ...used(30 * MIN), sessions: session }), b)[0], "open", "the habit opens it again");
});

test("habit first: blocked until the habit, and a used-up limit holds through an unlock (I44)", () => {
  const b = block({ dailyAllowanceMs: 30 * MIN, habitFirst: true });
  assert.match(status(doc(used(5 * MIN)), b).join(" "), /^blocked .*habit/);
  assert.equal(status(doc({ ...used(5 * MIN), sessions: session }), b)[0], "open");
  assert.match(status(doc({ ...used(30 * MIN), sessions: session }), b).join(" "), /^blocked Used up/);
});

test("blocked hours block a limit outright, and only inside them (I44)", () => {
  const inside = block({ mode: "ALLOWANCE", dailyAllowanceMs: 30 * MIN, blockedHours: hours(11, 13) });
  assert.equal(status(doc(used(0)), inside)[0], "blocked");
  const outside = block({ mode: "ALLOWANCE", dailyAllowanceMs: 30 * MIN, blockedHours: hours(13, 14) });
  assert.deepEqual(status(doc(used(0)), outside), ["open", "30 of 30 min left today"]);
  // A habit can't open blocked hours.
  assert.equal(status(doc({ sessions: session }), block({ blockedHours: hours(11, 13) }))[0], "blocked");
});

test("a locked block isn't lifted by a break, nor by minutes bought before (I50)", () => {
  const b = block({ mode: "ALLOWANCE", dailyAllowanceMs: 30 * MIN });
  const grant = { overrides: { b: { blockId: "b", startedAtMonotonic: 0, startedAtWall: NOW.getTime() - MIN, durationMs: 10 * MIN, deviceId: "phone" } } };
  assert.match(status(doc({ ...used(30 * MIN), pause }), b).join(" "), /^open On a break/);
  assert.match(status(doc({ ...used(30 * MIN), pause }), { ...b, lock: locked }).join(" "), /^blocked Used up/);
  assert.equal(status(doc({ ...used(30 * MIN), ...grant }), b)[0], "open");
  assert.equal(status(doc({ ...used(30 * MIN), ...grant }), { ...b, lock: locked })[0], "blocked");
  // I33: a per-device block's bought minutes are kept by device.
  const own = { deviceOverrides: { "b@laptop": { ...grant.overrides.b, deviceId: "laptop" }, "c@phone": { ...grant.overrides.b, blockId: "c" } } };
  assert.equal(status(doc({ ...used(30 * MIN), ...own }), { ...b, perDevice: true })[0], "open");
  delete own.deviceOverrides["b@laptop"];
  assert.equal(status(doc({ ...used(30 * MIN), ...own }), { ...b, perDevice: true })[0], "blocked", "not another block's");
  // A lock that ran out holds nothing.
  assert.equal(status(doc({ ...used(30 * MIN), pause }), { ...b, lock: { untilWall: NOW.getTime() - 1, setAtWall: 0 } })[0], "open");
});

test("opens a day count like minutes (I52)", () => {
  const b = block({ mode: "ALLOWANCE", opensPerDay: 3 });
  assert.deepEqual(status(doc(used(0, 1)), b), ["open", "2 of 3 opens left today"]);
  assert.equal(status(doc(used(0, 3)), b)[0], "blocked");
  // On a habit block, the limit first: the opens, then the habit.
  assert.equal(status(doc(used(0, 1)), block({ opensPerDay: 3 }))[0], "open");
  assert.equal(status(doc(used(0, 3)), block({ opensPerDay: 3 }))[0], "blocked");
});

test("each device its own limit: one device's use isn't the other's (I33)", () => {
  const b = block({ mode: "ALLOWANCE", dailyAllowanceMs: 30 * MIN, perDevice: true });
  const both = { allowance: { b: {
    phone: { dayStartWall: DAY_START, ms: 20 * MIN, atWall: 0, opens: 0 },
    laptop: { dayStartWall: DAY_START, ms: 20 * MIN, atWall: 0, opens: 0 },
  } } };
  assert.deepEqual(status(doc(both), b), ["open", "10 of 30 min left today"]);
  assert.equal(status(doc(both), { ...b, perDevice: false })[0], "blocked");
});

test("the day and the hours are the devices', not the viewing browser's (I54)", () => {
  // Here it is still Tuesday evening; on the devices it is Wednesday noon.
  assert.deepEqual(status(doc(used(25 * MIN)), block({ mode: "ALLOWANCE", dailyAllowanceMs: 30 * MIN })), ["open", "5 of 30 min left today"]);
  assert.equal(status(doc(), block({ mode: "SCHEDULE", schedule: hours(11, 13, [3]) }))[0], "blocked");
  assert.equal(status(doc(), block({ mode: "SCHEDULE", schedule: hours(18, 20, [2]) }))[0], "idle");
  assert.deepEqual(today(doc(), NOW), { dayStart: DAY_START, epochDay: Date.UTC(2026, 10, 18) / DAY });
});

test("the card says where a block holds and while it's locked (I39, I42)", () => {
  assert.deepEqual(chips(block(), NOW), ["habit"]);
  assert.deepEqual(chips(block({ devices: "LAPTOP", lock: locked, enforcementTier: "HARDCORE" }), NOW), ["habit", "hardcore", "laptop", "locked"]);
  assert.deepEqual(chips(block({ mode: "SCHEDULE", devices: "PHONE", lock: { untilWall: 1, setAtWall: 0 } }), NOW), ["schedule", "phone"]);
});

// ---- rules that stay (I58-I69) ----------------------------------------------------------------

test("a day's limit is the engine's, case by case (I65, docs/limit-cases.json)", () => {
  const { cases } = JSON.parse(readFileSync(new URL("../docs/limit-cases.json", import.meta.url)));
  assert.ok(cases.length >= 16);
  for (const c of cases) assert.equal(limitOn(c.block, c.day), c.limitMs, c.name);
});

const TODAY_DAY = Date.UTC(2026, 10, 18) / DAY; // a Wednesday
const limit = (over = {}) => block({ mode: "ALLOWANCE", dailyAllowanceMs: 30 * MIN, ...over });

test("the day's own limit, with what yesterday left, is what a block runs on (I65)", () => {
  const wednesday = limit({ limitByDay: { 3: 45 * MIN } });
  assert.deepEqual(status(doc(used(40 * MIN)), wednesday), ["open", "5 of 45 min left today"]);
  const carry = (day, ms = 10 * MIN) => ({ carry: { b: { day, ms } } });
  const keeps = limit({ carryHalf: true });
  assert.deepEqual(status(doc({ ...used(35 * MIN), ...carry(TODAY_DAY) }), keeps), ["open", "5 of 40 min left today"]);
  assert.match(status(doc({ ...used(40 * MIN), ...carry(TODAY_DAY) }), keeps).join(" "), /^blocked Used up: 40 of 40/);
  assert.equal(limitToday(doc(carry(TODAY_DAY - 1)), keeps, NOW), 30 * MIN, "yesterday's is over");
  assert.equal(limitToday(doc(carry(TODAY_DAY)), limit(), NOW), 30 * MIN, "not one that carries nothing over");
  assert.equal(limitToday(doc(carry(TODAY_DAY)), { ...keeps, perDevice: true }, NOW), 30 * MIN, "nor with a limit each");
  assert.deepEqual(limitNotes(doc(carry(TODAY_DAY, 12.5 * MIN)), limit({
    carryHalf: true, limitByDay: { 7: 60 * MIN, 6: 60 * MIN, 5: 90 * MIN, 1: 0 }, stepDown: { toMs: 15 * MIN, stepMs: 5 * MIN, fromDay: TODAY_DAY },
  }), NOW), ["Fri 1 h 30 min", "Weekends 1 h", "5 min less each week, to 15 min", "13 min left over"]);
  assert.deepEqual(limitNotes(doc(), limit(), NOW), []);
});

test("a cap shuts its own targets, and the block stays open (I64)", () => {
  const cap = { ms: 10 * MIN, apps: ["com.example.feed"], desktopApps: ["feed"], sites: ["example.org"] };
  const b = limit({ caps: [cap, { ms: 5 * MIN, sites: ["x.com"] }, { ms: 0, sites: ["none.example"] }] });
  const rows = (d, of = b) => capsToday(d, of, NOW).map((c) => [c.usedMs / MIN, c.shut]);
  const use = (phone, laptop) => ({ allowance: { b: {
    phone: { dayStartWall: DAY_START, ms: 12 * MIN, targets: phone }, laptop: { dayStartWall: DAY_START, ms: MIN, targets: laptop },
    old: { dayStartWall: DAY_START - DAY, ms: MIN, targets: { "site:x.com": 60 * MIN } },
  } } });
  const d = doc(use({ "app:com.example.feed": 4 * MIN, "site:example.org": 3 * MIN }, { "desk:feed": 3 * MIN, "site:x.com": MIN }));
  assert.deepEqual(rows(d), [[10, true], [1, false]], "every device's use of any of its targets");
  assert.deepEqual(status(d, b), ["open", "17 of 30 min left today"]);
  assert.deepEqual(rows(d, { ...b, perDevice: true }), [[7, false], [1, false]], "each device its own: the one that used most");
  // What opens a daily limit opens it: a break, bought minutes, a habit with its limit first.
  assert.deepEqual(rows({ ...d, pause })[0], [10, false]);
  assert.deepEqual(rows({ ...d, overrides: { b: { startedAtWall: NOW.getTime() - MIN, durationMs: 10 * MIN } } })[0], [10, false]);
  const habit = { ...b, mode: "HABIT" };
  assert.equal(rows(d, habit)[0][1], true);
  assert.equal(status(d, { ...habit, dailyAllowanceMs: 0 })[1], "Open", "only caps: the habit isn't asked for yet");
  assert.equal(rows({ ...d, sessions: session }, habit)[0][1], false);
  assert.equal(rows({ ...d, sessions: session }, { ...habit, habitFirst: true })[0][1], true, "a limit on top of the habit holds");
  assert.equal(rows(d, { ...b, watchSinceWall: 1 })[0][1], false);
  assert.deepEqual(rows(d, { ...b, mode: "SCHEDULE" }), [], "a block that goes by its hours has no limit to cap");
  assert.equal(rows(d, { ...b, schedule: hours(13, 14) })[0][1], false, "outside its schedule");
});

test("a block off until a day says which, and is on once it has come (I58)", () => {
  const at = (days, hour = 0) => DAY_START + days * DAY + hour * 60 * MIN;
  const off = (until) => status(doc(used(0)), limit({ enabled: false, offUntilWall: until }));
  assert.deepEqual(off(0), ["idle", "Turned off"]);
  assert.deepEqual(off(at(1)), ["idle", "Off until tomorrow"]);
  assert.deepEqual(off(at(5)), ["idle", "Off until Mon"]);
  assert.deepEqual(off(at(5, 14)), ["idle", "Off until Mon 14:00"]);
  assert.deepEqual(off(at(0, 18)), ["idle", "Off until 18:00"], "the devices' hours, not this browser's");
  assert.deepEqual(off(at(47)), ["idle", "Off until Mon 4 Jan"]);
  assert.equal(dayTime(doc(), at(1, 9), NOW), "tomorrow 09:00");
  assert.deepEqual(off(NOW.getTime()), ["open", "30 of 30 min left today"]);
});

test("a block that only watches blocks nothing, whatever it would (I63)", () => {
  const b = limit({ watchSinceWall: NOW.getTime() - DAY, blockedHours: hours(11, 13) });
  const d = doc({ ...used(60 * MIN), lockdowns: { b: { startedAtWall: NOW.getTime() - MIN, durationMs: DAY } } });
  assert.deepEqual(status(d, b), ["idle", "Watching"]);
  assert.equal(inForce(b, NOW), false);
  assert.deepEqual(status(doc(), { ...b, enabled: false }), ["idle", "Turned off"]);
});

test("the first minutes of blocked hours can be free ones (I66)", () => {
  const wind = (began, ms) => ({ allowance: { b: { phone: { dayStartWall: DAY_START, ms: 0, windStartWall: began, windMs: ms } } } });
  const noon = NOW.getTime();
  const b = limit({ dailyAllowanceMs: 0, sessionMs: 10 * MIN, sessionBreakMs: 5 * MIN, blockedHours: hours(12, 14), windDownMs: 20 * MIN });
  assert.deepEqual(status(doc(), b), ["open", "Open · 20 min to wind down"]);
  assert.deepEqual(status(doc(wind(noon, 90_000)), b), ["open", "Open · 19 min to wind down"]);
  assert.equal(windDownLeft(doc(wind(noon - DAY, 20 * MIN)), b, NOW), 20 * MIN, "yesterday's hours had their own");
  const earlier = { ...b, blockedHours: hours(12, 14) };
  earlier.blockedHours.activeWindow = { ...earlier.blockedHours.activeWindow, startMinuteOfDay: 11 * 60 + 50 };
  assert.equal(windDownLeft(doc(wind(noon, 12 * MIN)), earlier, NOW), 8 * MIN, "hours moved to begin earlier give no new minutes");
  assert.deepEqual(status(doc(wind(noon, 20 * MIN)), b), ["blocked", "Blocked by its hours"]);
  // Only in their first hour; windows that follow one another are one stretch.
  assert.equal(status(doc(), { ...b, blockedHours: hours(11, 14) })[0], "blocked");
  const joined = { ...hours(9, 12), moreWindows: [{ days: [3], window: { startMinuteOfDay: 720, endMinuteOfDay: 840 } }] };
  assert.equal(status(doc(), { ...b, blockedHours: joined })[0], "blocked");
  assert.equal(status(doc(), { ...b, blockedHours: { ...joined, activeDays: [1] } })[0], "open", "that one is another day's");
  // A used-up limit holds through them, and a SCHEDULE block's hours have them too.
  assert.match(status(doc(used(30 * MIN)), { ...b, dailyAllowanceMs: 30 * MIN })[1], /Used up/);
  assert.deepEqual(status(doc(), block({ mode: "SCHEDULE", schedule: hours(12, 14), windDownMs: 5 * MIN })), ["open", "Open · 5 min to wind down"]);
  // Where devices keep the use of a block with no limit of its own (§2.4).
  const free = block({ mode: "SCHEDULE", schedule: hours(12, 14), windDownMs: 5 * MIN });
  const { allowance: moreUse } = wind(DAY_START + 12 * 60 * MIN, 3 * MIN);
  assert.equal(windDownLeft(doc({ moreUse }), free, NOW), 2 * MIN);
  // Hours past midnight began the evening before.
  const late = new Date(DAY_START + 30 * MIN);
  const night = { ...b, blockedHours: { ...EVERY_DAY, activeWindow: { startMinuteOfDay: 23 * 60 + 45, endMinuteOfDay: 6 * 60 } } };
  assert.equal(windDownLeft(doc(wind(DAY_START - 15 * MIN, 5 * MIN)), night, late), 15 * MIN);
});

test("held until a time, a block of any kind is shut, whatever it allows (I69)", () => {
  const held = (ms) => ({ lockdowns: { b: { blockId: "b", startedAtWall: NOW.getTime() - MIN, durationMs: ms } } });
  for (const b of [limit(), block(), block({ mode: "SCHEDULE", schedule: hours(18, 20) })]) {
    const d = doc({ ...used(0), ...held(60 * MIN), pause, sessions: session, overrides: { b: { startedAtWall: NOW.getTime() - MIN, durationMs: 10 * MIN } } });
    assert.match(status(d, b).join(" "), /^blocked Locked down until \d\d:\d\d$/);
    assert.notEqual(status({ ...d, ...held(MIN) }, b)[0], "blocked", "and not once it's over");
  }
  assert.match(status(doc(held(20 * 60 * MIN)), limit())[1], /^Locked down until Thu \d\d:\d\d$/);
  assert.equal(status(doc({ holds: held(60 * MIN).lockdowns }), limit())[0], "blocked", "where devices keep it for a block of another kind");
  // A lockdown block that isn't running still has its blocked hours.
  assert.deepEqual(status(doc(), block({ mode: "LOCKDOWN" })), ["idle", "Not running"]);
  assert.deepEqual(status(doc(), block({ mode: "LOCKDOWN", blockedHours: hours(11, 13) })), ["blocked", "Blocked by its hours"]);
});

test("a focus event or bedtime blocks as its hours do, with no wind-down (I76)", () => {
  const focus = { "focus:1": { kind: "focus", startWall: NOW.getTime() - MIN, endWall: NOW.getTime() + 60 * MIN } };
  const b = block({ mode: "ALLOWANCE", dailyAllowanceMs: 30 * MIN, followFocus: true });
  assert.deepEqual(status(doc({ ...used(0), outside: focus }), b), ["blocked", "Focus time"]);
  assert.equal(status(doc(used(0)), b)[0], "open", "nothing outside: open");
  assert.equal(status(doc({ ...used(0), outside: focus }), block({ mode: "ALLOWANCE", dailyAllowanceMs: 30 * MIN }))[0], "open", "a block that does not follow");
  const bed = { "bed:1": { kind: "bed", startWall: NOW.getTime() - MIN, endWall: NOW.getTime() + 60 * MIN } };
  assert.deepEqual(status(doc({ ...used(0), outside: bed }), block({ mode: "ALLOWANCE", dailyAllowanceMs: 30 * MIN, followBed: true })), ["blocked", "Bedtime"]);
  // Wind-down of its own hours does not ease a focus event.
  const winding = block({ mode: "ALLOWANCE", dailyAllowanceMs: 30 * MIN, followFocus: true, blockedHours: hours(11, 13), windDownMs: 20 * MIN });
  assert.deepEqual(status(doc({ ...used(0), outside: focus }), winding), ["blocked", "Focus time"]);
  assert.equal(outsideOn(doc({ outside: focus }), b, NOW)?.kind, "focus");
});

test("saved minutes for the weekend are what is left of this week's bank (I74)", () => {
  const b = block({ bank: true });
  // NOW is Wednesday 12:00 Tokyo; this week's Saturday is 3 days ahead.
  const wed = NOW.getTime();
  const saved = { [`b@phone@${wed}`]: 20 * MIN, [`b@laptop@${wed - DAY}`]: 15 * MIN };
  const usedBank = { [`b@phone@${wed}`]: 10 * MIN };
  assert.equal(bankLeft(doc({ bank: saved, bankUsed: usedBank }), b, NOW), 25 * MIN);
  assert.equal(bankLeft(doc({ bank: saved }), block({}), NOW), 0, "bank off");
  // Cap at 60 min.
  assert.equal(bankLeft(doc({ bank: { [`b@phone@${wed}`]: 90 * MIN } }), b, NOW), 60 * MIN);
});
