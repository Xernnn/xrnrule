// xrnrule status page: what a block in the shared state (docs/domain-contract.md §2.4) is doing
// now, by the engine's rules (BlockEngine.isBlocking and blockReason, §2.2). No DOM here, so
// server/status.test.mjs loads it as it is. The page isn't a device: what only a device knows (its
// own open run, a wait before opening, which device it is) isn't in the shared state, so a block
// is read as it holds on the devices it names (I42), and a per-device limit by the device that
// has used the most of it (I33).

import { limitOn } from "./ui.js";

const DAY_MS = 86400000;
const ISO_DAY = { Mon: 1, Tue: 2, Wed: 3, Thu: 4, Fri: 5, Sat: 6, Sun: 7 };

/** Times as the viewing browser reads them. */
export const timeFmt = new Intl.DateTimeFormat(undefined, { hour: "2-digit", minute: "2-digit", hourCycle: "h23" });

export const minutes = (ms) => Math.round(ms / 60000);

/**
 * The zone the devices' days and hours go by (I54): the one a phone set itself, the latest; the
 * laptop follows it. Undefined (this browser's own) until a phone has said.
 */
export function sharedZone(doc) {
  let best = null;
  for (const z of Object.values(doc?.zones ?? {})) if (z?.zone && (!best || z.atWall > best.atWall)) best = z;
  return best?.zone;
}

const fmtCache = new Map();
function partsIn(zone, ms) {
  let f = fmtCache.get(zone);
  if (!f) {
    const opts = { hourCycle: "h23", year: "numeric", month: "numeric", day: "numeric", hour: "numeric", minute: "numeric", second: "numeric", weekday: "short" };
    try {
      f = new Intl.DateTimeFormat("en-US", { ...opts, timeZone: zone });
    } catch {
      f = new Intl.DateTimeFormat("en-US", opts); // a zone this browser doesn't know: its own
    }
    fmtCache.set(zone, f);
  }
  const p = Object.fromEntries(f.formatToParts(new Date(ms)).map((x) => [x.type, x.value]));
  return { y: +p.year, m: +p.month, d: +p.day, hour: +p.hour % 24, minute: +p.minute, second: +p.second, iso: ISO_DAY[p.weekday] };
}

/** [now] where the devices are: its ISO weekday and minute of the day. */
function clockOf(doc, now) {
  const p = partsIn(sharedZone(doc), now.getTime());
  return { iso: p.iso, minute: p.hour * 60 + p.minute };
}

/** The devices' today (I54): its epoch day, and when it began (Clock.startOfLocalDayMs). */
export function today(doc, now) {
  const zone = sharedZone(doc);
  const p = partsIn(zone, now.getTime());
  const epochDay = Date.UTC(p.y, p.m - 1, p.d) / DAY_MS;
  // Midnight there: its wall time read as UTC, less the zone's offset then (twice, for a DST change).
  const wallAsUtc = (ms) => {
    const q = partsIn(zone, ms);
    return Date.UTC(q.y, q.m - 1, q.d, q.hour, q.minute, q.second);
  };
  let dayStart = epochDay * DAY_MS;
  for (let i = 0; i < 2; i++) dayStart = epochDay * DAY_MS - (wallAsUtc(dayStart) - dayStart);
  return { dayStart, epochDay };
}

/** The epoch day [ms] falls on where the devices are. */
function dayOf(doc, ms) {
  const p = partsIn(sharedZone(doc), ms);
  return Date.UTC(p.y, p.m - 1, p.d) / DAY_MS;
}

/** BlockEngine.scheduleActive (I20, I30): any of its windows; one past midnight belongs to the day it starts on. */
function scheduleActive(schedule, clock) {
  const days = schedule?.activeDays ?? [1, 2, 3, 4, 5, 6, 7];
  return windowActive(days, schedule?.activeWindow, clock) ||
    (schedule?.moreWindows ?? []).some((w) => windowActive(w.days, w.window, clock));
}

function windowActive(days, w, { iso, minute }) {
  if (!w) return days.includes(iso);
  if (w.startMinuteOfDay <= w.endMinuteOfDay) return days.includes(iso) && minute >= w.startMinuteOfDay && minute < w.endMinuteOfDay;
  if (minute >= w.startMinuteOfDay) return days.includes(iso);
  if (minute < w.endMinuteOfDay) return days.includes(iso === 1 ? 7 : iso - 1);
  return false;
}

function hhmm(minuteOfDay) {
  return `${String(Math.floor(minuteOfDay / 60)).padStart(2, "0")}:${String(minuteOfDay % 60).padStart(2, "0")}`;
}

/** The moment local day [epochDay] is [minute] minutes old where the devices are, as java.time's atZone has it. */
function wallAt(zone, epochDay, minute) {
  const local = epochDay * DAY_MS + minute * 60_000;
  const offset = (ms) => {
    const q = partsIn(zone, ms);
    return Date.UTC(q.y, q.m - 1, q.d, q.hour, q.minute, q.second) - ms;
  };
  // The clocks' offset before and after a change near it: a time that comes twice is the first of
  // the two, one that never comes is as far past the change.
  const before = offset(local - DAY_MS);
  const after = offset(local + DAY_MS);
  return before !== after && offset(local - before) !== before && offset(local - after) === after ? local - after : local - before;
}

/**
 * Hours.around (I60, I66): when the stretch of [schedule]'s hours that is on now began (wall ms),
 * or null outside them. Windows that overlap or follow one another are one stretch.
 */
function hoursBegan(doc, schedule, now) {
  const wall = now.getTime();
  const zone = sharedZone(doc);
  const { epochDay } = today(doc, now);
  const all = [{ days: schedule.activeDays ?? [1, 2, 3, 4, 5, 6, 7], window: schedule.activeWindow }, ...(schedule.moreWindows ?? [])];
  const stretches = [];
  for (let day = epochDay - 8; day <= epochDay + 8; day++) {
    const iso = ((((day + 3) % 7) + 7) % 7) + 1; // day 0 was a Thursday
    for (const { days, window } of all) {
      const from = window?.startMinuteOfDay ?? 0;
      const to = window?.endMinuteOfDay ?? 1440;
      if (from !== to && days.includes(iso)) stretches.push([wallAt(zone, day, from), wallAt(zone, day, from < to ? to : to + 1440)]);
    }
  }
  stretches.sort((a, b) => a[0] - b[0]);
  let [began, ends] = [0, -Infinity];
  for (const [from, to] of stretches) {
    if (from > ends) {
      if (began <= wall && wall < ends) break;
      [began, ends] = [from, to];
    } else if (to > ends) {
      ends = to;
    }
  }
  return began <= wall && wall < ends ? began : null;
}

const DAY_NAMES = ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"];
const MONTH_NAMES = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];

/** BlockTexts.dayTime: "14:00" today; a later midnight as the day it begins, "tomorrow", "Mon", "Mon 4 Jan" a week or more away. */
export function dayTime(doc, ms, now) {
  const p = partsIn(sharedZone(doc), ms);
  const ahead = dayOf(doc, ms) - today(doc, now).epochDay;
  const time = hhmm(p.hour * 60 + p.minute);
  if (ahead === 0) return time;
  const name = DAY_NAMES[p.iso - 1];
  const day = ahead === 1 ? "tomorrow" : ahead < 7 ? name : `${name} ${p.d} ${MONTH_NAMES[p.m - 1]}`;
  return time === "00:00" ? day : `${day} ${time}`;
}

/** "14:00", "Mon 14:00" on another day: when something running now ends. */
function until(doc, ms, now) {
  return dayOf(doc, ms) === today(doc, now).epochDay ? timeFmt.format(ms) : `${DAY_NAMES[partsIn(sharedZone(doc), ms).iso - 1]} ${timeFmt.format(ms)}`;
}

/** "Every day", "Weekdays", "Mon–Thu", "Mon, Wed" (BlockTexts.days). */
function dayNames(days) {
  const key = [...days].sort().join("");
  if (key === "1234567") return "Every day";
  if (key === "12345") return "Weekdays";
  if (key === "67") return "Weekends";
  const runs = [];
  for (const d of [...days].sort()) {
    if (runs.length && runs.at(-1).at(-1) === d - 1) runs.at(-1).push(d);
    else runs.push([d]);
  }
  return runs.map((r) => (r.length >= 3 ? `${DAY_NAMES[r[0] - 1]}–${DAY_NAMES[r.at(-1) - 1]}` : r.map((d) => DAY_NAMES[d - 1]).join(", "))).join(", ");
}

/** "45 min", "1 h", "1 h 30 min" (BlockTexts.duration). */
function length(ms) {
  const m = Math.ceil(ms / 60_000);
  return m < 60 ? `${m} min` : m % 60 === 0 ? `${m / 60} h` : `${Math.floor(m / 60)} h ${m % 60} min`;
}

/** I39: locked until its lock's time. A block's lock hours (I60) come as an ordinary lock, which the devices set. */
export const isLocked = (block, wall) => !!block.lock && wall < block.lock.untilWall;

/** I58: on, or off until a time that has come: a device turns it on again as soon as it looks. */
export const isOn = (block, wall) => block.enabled !== false || (block.offUntilWall > 0 && block.offUntilWall <= wall);

/** Block.inForce (I58, I63): on, and not only watching. One that isn't blocks nothing. */
export const inForce = (block, now) => isOn(block, now.getTime()) && !(block.watchSinceWall > 0);

/** Model.Block's derived rules (I32, I44, I64). What its minutes are today is limitToday's to say. */
export function rulesOf(block) {
  const mode = block.mode ?? "HABIT";
  const daily = (block.dailyAllowanceMs ?? 0) > 0;
  const opens = block.opensPerDay ?? 0;
  const caps = mode === "ALLOWANCE" || mode === "HABIT" ? (block.caps ?? []).filter((c) => c.ms > 0) : [];
  const row = (mode === "ALLOWANCE" || mode === "HABIT") && (block.sessionMs ?? 0) > 0 && (block.sessionBreakMs ?? 0) > 0;
  const hasLimit = mode === "ALLOWANCE" || (mode === "HABIT" && (daily || row || opens > 0 || caps.length > 0));
  const limitFirst = mode === "HABIT" && (daily || opens > 0 || caps.length > 0) && !block.habitFirst;
  return { mode, daily, opens, caps, row, hasLimit, limitFirst };
}

/** I65: what yesterday left of [block]'s limit, added to today's: not once its day is over, and never with a limit each. */
function carried(doc, block, now) {
  const c = doc.carry?.[block.id];
  const { daily, hasLimit } = rulesOf(block);
  return c && block.carryHalf && !block.perDevice && hasLimit && daily && c.day === today(doc, now).epochDay ? c.ms : 0;
}

/** BlockEngine.limitTodayMs (I65): today's daily limit, with what yesterday left; 0 when it has none. */
export function limitToday(doc, block, now) {
  const base = limitOn(block, today(doc, now).epochDay);
  return base > 0 ? base + carried(doc, block, now) : 0;
}

/** What makes the limit other than the same minutes every day: "Weekends 1 h", "5 min less each week, to 15 min", "5 min left over". */
export function limitNotes(doc, block, now) {
  if (!rulesOf(block).daily) return [];
  const byMs = new Map();
  for (const [day, ms] of Object.entries(block.limitByDay ?? {})) if (ms > 0) byMs.set(ms, [...(byMs.get(ms) ?? []), Number(day)]);
  const days = [...byMs].sort(([, a], [, b]) => Math.min(...a) - Math.min(...b)).map(([ms, on]) => `${dayNames(on)} ${length(ms)}`);
  const step = block.stepDown?.stepMs > 0 && `${length(block.stepDown.stepMs)} less each week, to ${length(Math.max(block.stepDown.toMs, 60_000))}`;
  const left = carried(doc, block, now);
  return [...days, step, left >= 60_000 && `${minutes(left)} min left over`].filter(Boolean);
}

/** The devices' records of [block]'s use: apart for a block with caps or a wind-down alone (§2.4). */
const recordsOf = (doc, block) => Object.values(doc.allowance?.[block.id] ?? doc.moreUse?.[block.id] ?? {});

/** The devices' records of [block]'s use on their today. */
function usesToday(doc, block, now) {
  const day = today(doc, now).epochDay;
  return recordsOf(doc, block).filter((u) => dayOf(doc, u.dayStartWall) === day);
}

/** [figures] of the devices together, or, each device its own (I33), the one that has used the most. */
const together = (block, figures) => figures.reduce((a, b) => (block.perDevice ? Math.max(a, b) : a + b), 0);

/** Today's use of [block] by the devices (I19, I52): minutes and opens. */
export function useToday(doc, block, now) {
  const uses = usesToday(doc, block, now);
  return { ms: together(block, uses.map((u) => u.ms ?? 0)), opens: together(block, uses.map((u) => u.opens ?? 0)) };
}

/** TargetCap.keys (I64): its targets as the devices' records name them. */
const capKeys = (cap) => [...(cap.apps ?? []).map((x) => `app:${x}`), ...(cap.desktopApps ?? []).map((x) => `desk:${x}`), ...(cap.sites ?? []).map((x) => `site:${x}`)];

/**
 * I64: each of [block]'s caps with today's use of its targets, and whether that shuts them now:
 * [{cap, ms, usedMs, shut}]. As the daily limit, but for those targets alone: a habit with its limit
 * first opens them again, and so do bought minutes.
 */
export function capsToday(doc, block, now) {
  const { mode, caps, limitFirst } = rulesOf(block);
  const uses = usesToday(doc, block, now);
  const wall = now.getTime();
  const lifted = paused(doc, block, wall) || (mode === "ALLOWANCE" && bought(doc, block, wall) > 0) || (limitFirst && openSession(doc, block, now) != null);
  const holds = inForce(block, now) && !lifted && scheduleActive(block.schedule, clockOf(doc, now));
  return caps.map((cap) => {
    const usedMs = together(block, uses.map((u) => capKeys(cap).reduce((a, key) => a + (u.targets?.[key] ?? 0), 0)));
    return { cap, ms: cap.ms, usedMs, shut: holds && usedMs >= cap.ms };
  });
}

/** I66: how long a block's blocked hours can be eased into, from when they begin. */
const WIND_DOWN_SPAN_MS = 60 * 60_000;

/** BlockEngine.windDownLeftMs (I66): the free minutes left in the first hour of the blocked hours on now. */
export function windDownLeft(doc, block, now) {
  const hours = (block.mode ?? "HABIT") === "SCHEDULE" ? block.schedule : block.blockedHours;
  if (!(block.windDownMs > 0) || !hours || !scheduleActive(hours, clockOf(doc, now))) return 0;
  const began = hoursBegan(doc, hours, now);
  if (began == null || now.getTime() - began >= WIND_DOWN_SPAN_MS) return 0;
  const rows = recordsOf(doc, block).filter((u) => u.windStartWall >= began && u.windStartWall <= now.getTime());
  return Math.max(0, block.windDownMs - together(block, rows.map((u) => u.windMs ?? 0)));
}

/** When what holds [block] until a time (I21, I69) ends, or 0: a lockdown, on a block of any kind. */
function heldUntil(doc, block, wall) {
  const l = doc.lockdowns?.[block.id] ?? doc.holds?.[block.id];
  return l && wall < l.startedAtWall + l.durationMs ? l.startedAtWall + l.durationMs : 0;
}

/** When the daily break that lifts [block] ends, or 0 (I25, I50, I69): only a SOFT block, neither a lockdown, nor locked, nor held. */
function paused(doc, block, wall) {
  const ends = doc.pause ? doc.pause.startedAtWall + doc.pause.durationMs : 0;
  const pausable = (block.enforcementTier ?? "SOFT") === "SOFT" && block.mode !== "LOCKDOWN" && !isLocked(block, wall);
  return wall < ends && pausable && !heldUntil(doc, block, wall) ? ends : 0;
}

/** I32: the end of a forced break on any device, or 0. */
function rowBreakUntil(doc, block) {
  return Math.max(0, ...recordsOf(doc, block).map((u) => u.run?.breakUntilWall ?? 0));
}

/** When minutes bought past this block (I34) run out, or 0; none count while it's locked (I50). */
function bought(doc, block, wall) {
  if (isLocked(block, wall)) return 0;
  // I33: a per-device block's are kept by device; open on one of them reads as open here.
  const own = Object.values(doc.deviceOverrides ?? {}).filter((g) => g?.blockId === block.id);
  const ends = [doc.overrides?.[block.id], ...own].map((g) => (g ? g.startedAtWall + g.durationMs : 0));
  const end = Math.max(...ends);
  return wall < end ? end : 0;
}

/**
 * I76: a focus event or a night that is on now for [block] (followFocus / followBed), or null.
 * Hours that have begun stay in the shared state even after the event is gone.
 */
export function outsideOn(doc, block, now) {
  if (!block.followFocus && !block.followBed) return null;
  const wall = now.getTime();
  let best = null;
  for (const h of Object.values(doc.outside ?? {})) {
    if (!h || typeof h !== "object") continue;
    if (h.kind === "focus" ? !block.followFocus : h.kind === "bed" ? !block.followBed : true) continue;
    const start = h.startWall ?? 0, end = h.endWall ?? 0;
    if (start <= wall && wall < end && (!best || end > best.endWall)) best = h;
  }
  return best;
}

/** I74: the Saturday (epoch day) of the week Monday–Sunday that [wall] is in, in [doc]'s zone. */
function weekendOf(doc, wall) {
  const p = partsIn(sharedZone(doc), wall);
  // Monday=1 … Sunday=7; Saturday of that week is day 6 (java.time DAY_OF_WEEK).
  return Date.UTC(p.y, p.m - 1, p.d) / DAY_MS + (6 - p.iso);
}

/**
 * I74: ms saved for this weekend for [block] and not yet opened. The status page has no device of
 * its own, so it counts every device's savings (as the laptop does).
 */
export function bankLeft(doc, block, now) {
  if (!block.bank) return 0;
  const weekend = weekendOf(doc, now.getTime());
  const of = (entries) => Object.entries(entries ?? {}).reduce((n, [key, ms]) => {
    const wall = Number(key.slice(key.lastIndexOf("@") + 1));
    return key.startsWith(`${block.id}@`) && Number.isFinite(wall) && weekendOf(doc, wall) === weekend ? n + Math.max(0, ms) : n;
  }, 0);
  return Math.max(0, Math.min(60 * 60_000, of(doc.bank)) - of(doc.bankUsed));
}

/** A HABIT block's unlock still running, or null (I41: a self-paced one by its use, within its day). */
function openSession(doc, block, now) {
  const s = doc.sessions?.[block.id];
  if (!s) return null;
  if (!s.selfPaced) return now.getTime() < s.startedAtWall + s.durationMs ? s : null;
  const use = Object.values(s.usedMs ?? {}).reduce((a, b) => a + b, 0);
  return use < s.durationMs && s.startedAtWall >= today(doc, now).dayStart ? s : null;
}

/** [class, text]: what [block] is doing now, the firmest reason first (BlockEngine.blockReason). */
export function blockStatus(doc, block, now) {
  const wall = now.getTime();
  const clock = clockOf(doc, now);
  const { mode, opens, row, hasLimit, limitFirst } = rulesOf(block);
  if (!isOn(block, wall)) return ["idle", block.offUntilWall > 0 ? `Off until ${dayTime(doc, block.offUntilWall, now)}` : "Turned off"];
  if (!inForce(block, now)) return ["idle", "Watching"]; // I63: it counts, and blocks nothing

  // I21, I69: held until a time, whatever else it allows.
  const held = heldUntil(doc, block, wall);
  if (held) return ["blocked", `Locked down until ${until(doc, held, now)}`];
  const pauseEnds = paused(doc, block, wall);
  if (pauseEnds) return ["open", `On a break until ${timeFmt.format(pauseEnds)}`];

  const scheduleOn = scheduleActive(block.schedule, clock);
  const boughtUntil = bought(doc, block, wall);
  const windDown = windDownLeft(doc, block, now);
  const winding = `Open · ${Math.ceil(windDown / 60_000)} min to wind down`;
  // I76: a focus event or bedtime, as blocked hours, with no wind-down; bought minutes lift them.
  const outside = outsideOn(doc, block, now);
  if (outside && !boughtUntil) return ["blocked", outside.kind === "bed" ? "Bedtime" : "Focus time"];
  // I44, I66: blocked hours, or a SCHEDULE block's schedule; only bought minutes lift them, or
  // the free ones at their start.
  const inHours = mode === "SCHEDULE" ? scheduleOn : !!block.blockedHours && scheduleActive(block.blockedHours, clock);
  if (inHours && !boughtUntil && !windDown) return ["blocked", mode === "SCHEDULE" ? "Blocked by its schedule" : "Blocked by its hours"];
  if (mode === "LOCKDOWN") return ["idle", "Not running"];
  if (mode === "SCHEDULE") {
    return boughtUntil ? ["open", `Bought time until ${timeFmt.format(boughtUntil)}`] : windDown ? ["open", winding] : ["idle", "Outside its hours"];
  }

  // I32: a forced break holds through bought minutes and an unlock alike.
  const breakUntil = row ? rowBreakUntil(doc, block) : 0;
  if (hasLimit && scheduleOn && breakUntil > wall) return ["blocked", `On a break until ${timeFmt.format(breakUntil)}`];

  // I19, I52: the day's minutes or opens gone. A habit gets past that only with its limit first.
  const use = useToday(doc, block, now);
  const daily = limitToday(doc, block, now);
  const minutesGone = daily > 0 && use.ms >= daily;
  const opensGone = opens > 0 && use.opens >= opens;
  const spent = minutesGone || opensGone;
  const usedUp = minutesGone
    ? `Used up: ${minutes(use.ms)} of ${minutes(daily)} min today`
    : `Used up: ${use.opens} of ${opens} opens today`;
  if (hasLimit && !limitFirst && scheduleOn && spent && !(mode === "ALLOWANCE" && boughtUntil)) return ["blocked", usedUp];

  if (mode === "HABIT" && scheduleOn && (!limitFirst || spent)) {
    const session = openSession(doc, block, now);
    if (session) {
      if (windDown) return ["open", winding]; // what runs out first
      return session.selfPaced
        ? ["open", `Open · ${minutes(session.durationMs - Object.values(session.usedMs ?? {}).reduce((a, b) => a + b, 0))} min of use left`]
        : ["open", `Open until ${timeFmt.format(session.startedAtWall + session.durationMs)}`];
    }
    const credit = doc.credits?.[block.id];
    if (credit && wall < credit.expiresAtWall) {
      return ["earned", `Earned · ${minutes(credit.amountMs)} min ready, until ${timeFmt.format(credit.expiresAtWall)}`];
    }
    return ["blocked", "Blocked until you do the habit"];
  }

  if (boughtUntil && scheduleOn) return ["open", `Bought time until ${timeFmt.format(boughtUntil)}`];
  if (windDown) return ["open", winding];
  if (!scheduleOn) return ["idle", "Outside its hours"];
  if (daily > 0) return ["open", `${minutes(daily - use.ms)} of ${minutes(daily)} min left today`];
  if (opens > 0) return ["open", `${opens - use.opens} of ${opens} opens left today`];
  return ["open", row ? `At most ${minutes(block.sessionMs)} min in a row` : "Open"]; // only caps: each says its own
}

/** The card's chips: its mode, and what else holds it (I39, I42). */
export function chips(block, now) {
  const out = [(block.mode ?? "HABIT").toLowerCase()];
  if ((block.enforcementTier ?? "SOFT") === "HARDCORE") out.push("hardcore");
  if (block.devices === "PHONE" || block.devices === "LAPTOP") out.push(block.devices.toLowerCase());
  if (isLocked(block, now.getTime())) out.push("locked");
  return out;
}

export const windows = (s) => [s?.activeWindow, ...(s?.moreWindows ?? []).map((x) => x.window)]
  .filter(Boolean).map((w) => `${hhmm(w.startMinuteOfDay)}–${hhmm(w.endMinuteOfDay)}`);
