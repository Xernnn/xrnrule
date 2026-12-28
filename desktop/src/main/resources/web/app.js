// xrnrule on the laptop: the local page ("/": Blocks, Insights, Settings, as the phone's tabs)
// and the block page ("/block?app=…" or "/block?site=…&back=…") that blocked apps and sites land
// on. Everything comes from the daemon's /api/state, polled every second; the engine behind it
// is the phone's. Insights reads /api/history (both devices' log, History.kt). The look, the
// icons and Insights are shared with the sync server's status page (server/web, copied in). The
// real icons of blocked apps and sites come from the daemon's /api/icon (its own site icons,
// laptop apps' own icons, and the server's copies of the phone's).
//
// The page redraws every second, but only what has no text field in it: the block form and the
// settings you edit are built once and kept, so typing never loses its place.

import { h, s, icon, duration, checkIn, daySpans, dayStrip, limitTone, savedTheme, saveTheme, applyTheme, row, tag, joinTag, statePill, cluster, blockLogos, coverText, kindNames, KINDS, habitHue, logo, siteKey, deskKey, iconSource, pooled } from "./ui.js";
import { normalizeBlocks, mergeShared, renderInsights, dayByBlock, dayLine, clockAt } from "./insights.js";

iconSource({ url: (key) => `/api/icon?key=${encodeURIComponent(key)}` });

const params = new URLSearchParams(location.search);
const onBlockPage = location.pathname === "/block";
const blockedApp = params.get("app");
// The page a blocked tab left: the extension puts it in the hash (raw), older links in ?back=.
const backUrl = location.hash.length > 1 ? location.hash.slice(1) : params.get("back");
// A block on everything (I70) names no site: it's the one the tab was going to.
const blockedSite = params.get("site") === "*" ? hostIn(backUrl) : params.get("site");

function hostIn(url) {
  try {
    return new URL(url).hostname.replace(/^www\./, "") || null;
  } catch {
    return null;
  }
}

const THEME_KEY = "xrnrule.theme";
const INSIGHTS_KEY = "xrnrule.insights";
applyTheme(savedTheme(THEME_KEY));

let state = null;
let apps = null; // installed desktop apps, loaded when the form opens
let habits = null; // [{uuid, name}] to link tasks to, or {error}; loaded when the form opens
let form = null; // the block form: { blockId (null: a new block), data, apps: Set, sitesText, filter, error }
let formNode = null; // the form's page, kept while it is open, so typing survives the once-a-second refresh
let guard = null; // { token, until, waitMs, label, close }: a loosening waiting out its minute, or minutes (I62)
let picking = null; // the ids picked to become one block (I64), while picking
let message = "";
let failed = false;
let phrase = ""; // the override sentence as typed so far, kept across redraws
let clockOffset = 0; // the daemon's wall clock less this browser's
let tab = onBlockPage ? "blocks" : tabOf(location.hash);
let linked = onBlockPage ? null : newFrom(location.hash); // a new block's form to open on the first answer

function tabOf(hash) {
  return hash === "#insights" ? "insights" : hash === "#settings" ? "settings" : "blocks";
}

/**
 * "#new?site=youtube.com&minutes=15" (or app=<laptop app>): a new limit's form, filled in, as the
 * extension's popup opens it. Any page can open this address, so nothing else in it counts, and
 * what it says only fills the form: saving stays a press on Create.
 */
function newFrom(hash) {
  if (!hash.startsWith("#new?")) return null;
  const asked = new URLSearchParams(hash.slice(5));
  const site = asked.get("site")?.trim().toLowerCase() ?? "";
  const app = asked.get("app")?.trim() ?? "";
  const minutes = Number(asked.get("minutes"));
  const fill = {
    site: site.length <= 253 && /^[a-z0-9-]+(\.[a-z0-9-]+)+$/.test(site) ? site : null,
    app: app.length <= 200 && /^[\w.+-]+$/.test(app) ? app : null,
    minutes: Number.isInteger(minutes) && minutes > 0 && minutes <= 1440 ? minutes : null,
  };
  return fill.site || fill.app ? fill : null;
}

/** Opens the form [linked] asks for, once, and takes it out of the address: a reload isn't another one. */
function openLinked() {
  const fill = linked;
  linked = null;
  history.replaceState(null, "", location.pathname + location.search);
  openForm(null, fill);
}

// ---- data ----------------------------------------------------------------------------------

/** The daemon's answer, or {error, away} when there was none: whatever was pressed says so. */
async function post(path, body) {
  try {
    const res = await fetch(path, {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-Xrnrule": "1" },
      body: JSON.stringify(body),
      keepalive: true,
    });
    const answer = await res.json().catch(() => ({}));
    return res.ok || answer.error ? answer : { error: `xrnrule answered ${res.status}` };
  } catch {
    return { error: "xrnrule isn't answering", away: true };
  }
}

/**
 * The page redraws every second, and a button redrawn under a held press never gets its click: the
 * browser sees the press and the release land on two different elements. So no redraw during a press.
 */
let pressing = false;
window.addEventListener("pointerdown", () => (pressing = true), true);
for (const end of ["pointerup", "pointercancel"]) {
  window.addEventListener(end, () => setTimeout(() => (pressing = false)), true); // after the click it causes
}
// The click ends the press before its button acts on it: what the button changes is drawn at once, not with the next second.
window.addEventListener("click", () => (pressing = false), true);

async function refresh() {
  try {
    const subject = onBlockPage ? `?${new URLSearchParams(blockedApp ? { app: blockedApp } : { site: blockedSite ?? "" })}` : "";
    const res = await fetch(`/api/state${subject}`, { cache: "no-store" });
    if (!res.ok) throw new Error(`${res.status}`); // its error isn't a state to draw
    state = await res.json();
    clockOffset = state.nowWall - Date.now();
    failed = false;
  } catch {
    failed = true;
  }
  if (linked && state) return openLinked();
  render();
}

async function act(body) {
  const result = await post("/api/event", body);
  if (result.token) startGuard(result.token, result.waitMs, "Starting the break");
  else message = result.error ?? "";
  refresh();
}

function startGuard(token, waitMs, label, close = true) {
  guard = { token, until: Date.now() + waitMs, waitMs, label, close };
  render();
}

async function tickGuard() {
  if (!guard || Date.now() < guard.until) return;
  const waited = guard;
  const { token, label, close } = waited;
  guard = null;
  showWait();
  const result = await post("/api/confirm", { token });
  // Not heard: the wait is served, so it's asked again with the next second, until Cancel.
  if (result.away) {
    guard = waited;
    message = result.error;
    return render();
  }
  // Something else loosened it meanwhile: this one waits its longer turn out (I62).
  if (result.waitMs) return startGuard(token, result.waitMs, label, close);
  message = result.error ?? "";
  if (!result.error && close) closeForm();
  refresh();
}

// Leaving the page cancels a wait, as leaving the screen does on the phone (contract §2.3).
function cancelGuard() {
  if (!guard) return;
  post("/api/confirm", { token: guard.token, cancel: true });
  guard = null;
  message = "Wait cancelled";
  showWait();
}
document.addEventListener("visibilitychange", () => document.visibilityState === "hidden" && cancelGuard());
window.addEventListener("pagehide", cancelGuard);

// The block page stands in for the blocked app or site while you wait on it (I4).
function heartbeat() {
  if (!onBlockPage) return;
  post("/api/heartbeat", { app: blockedApp, host: blockedSite, focused: document.hasFocus() && document.visibilityState === "visible" }).catch(() => {});
}

// ---- helpers -------------------------------------------------------------------------------

const time = new Intl.DateTimeFormat(undefined, { hour: "2-digit", minute: "2-digit", hourCycle: "h23" });
const lockEnd = new Intl.DateTimeFormat(undefined, { day: "numeric", month: "short" });
const min = (ms) => Math.max(0, Math.round(ms / 60000));
const clock = (ms) => {
  const s = Math.max(0, Math.round(ms / 1000));
  return s >= 3600 ? `${Math.floor(s / 3600)}:${String(Math.floor((s % 3600) / 60)).padStart(2, "0")}:${String(s % 60).padStart(2, "0")}` : `${Math.floor(s / 60)}:${String(s % 60).padStart(2, "0")}`;
};
const siteMatches = (location, target) => {
  const host = location.split("/")[0];
  const targetHost = target.split("/")[0];
  if (host !== targetHost && !host.endsWith("." + targetHost)) return false;
  const want = target.slice(targetHost.length);
  const path = location.slice(host.length);
  return !want || path === want || path.startsWith(want + "/");
};
/**
 * Whether [back], the address a blocked tab left, is on [site]'s own host or one under it: only
 * then does the page go back to it once the site opens. Any page can open /block with an address
 * after the "#", and would otherwise send a visitor through xrnrule's own page wherever it liked.
 */
const backHere = (back, site) => {
  if (!back || !site || !/^https?:/i.test(back)) return false;
  let host;
  try {
    host = new URL(back).hostname.toLowerCase().replace(/^www\./, "");
  } catch {
    return false;
  }
  return siteMatches(host, site.split("/")[0].toLowerCase());
};
/**
 * Whether the page may go back to [url] now. The browser may not have heard yet that the site is
 * open, and sends it right back here: then a try every two seconds, not one with every load.
 */
function mayReturn(url) {
  try {
    const last = JSON.parse(sessionStorage.getItem("returned") ?? "null");
    const since = Date.now() - (last?.at ?? 0);
    if (last?.url === url && since >= 0 && since < 2000) return false;
    sessionStorage.setItem("returned", JSON.stringify({ url, at: Date.now() }));
  } catch {} // no storage here: go
  return true;
}
const siteBlocked = (host) => state.blockedSites.some((d) => siteMatches(host, d) && !(state.siteExceptions[d] ?? []).some((e) => siteMatches(host, e)));
const appName = (id) => state?.appNames?.[id] ?? apps?.find((a) => a.id === id)?.name ?? id;

/** A block's icons (ui.js blockLogos), its laptop apps by their names; what it covers in words, for their title. */
const logosOf = (b) => blockLogos(b, appName);
const coverOf = (b) => coverText({ sites: b.shownSites, phoneApps: b.phoneApps, laptopApps: b.desktopApps.map(appName), kinds: b.kinds, except: b.exceptSites });

/** What a cap names ("site:youtube.com", "desk:steam", "app:<package>"), in words: a phone app by the name the phone gave it. */
function targetName(key) {
  const name = key.slice(key.indexOf(":") + 1);
  if (key.startsWith("desk:")) return appName(name);
  return key.startsWith("app:") ? historyData?.usageNames?.[name] ?? (historyData ? name : "an app") : name; // the names come with the history
}

/** The engine's words for how a block stands: the same sentence as the phone's card. */
const TONE = { BLOCKED: "blocked", READY: "earned", OPEN: "open", OFF: "idle" };

/** Loop's entry values (contract §1). */
const YES_MANUAL = 2, YES_AUTO = 1, NO = 0;

/** What makes a daily limit other than the same minutes every day: "Weekends 1 h · 5 min less each week, to 15 min". */
const limitNote = (b) => [b.byDayText, b.stepText].filter(Boolean).join(" · ") || null;

function limitHow(b) {
  const parts = [];
  if (b.allowanceMs > 0) parts.push(`${b.daily?.minutes ?? min(b.allowanceMs)} min a day${limitNote(b) ? ` (${limitNote(b)})` : ""}`);
  for (const c of b.caps ?? []) parts.push(`${min(c.limitMs)} min of ${listed(c.targets.map(targetName))}`);
  if (b.rowMs > 0) parts.push(`at most ${min(b.rowMs)} min in a row, then ${min(b.rowBreakMs)} min off`);
  if (b.opensPerDay > 0) parts.push(`${b.opensUsed} of ${b.opensPerDay} opens used today`);
  if (b.openWaitS > 0) parts.push(`a ${b.openWaitS} s pause before each open`);
  const limit = `${parts.join(", ")}${parts.length ? "; " : ""}${b.perDevice ? "each device has its own" : "phone and laptop share it"}.`;
  if (b.mode !== "HABIT") return limit;
  return `${limit} ${b.limitFirst ? "Limit first." : "Habit first."}`;
}

function habitHow(b) {
  const unlock = b.selfPaced ? `opens for ${min(b.unlockMs)} min of use over the day` : `opens for ${min(b.unlockMs)} min`;
  const items = b.items.length;
  const time = b.habitApps?.length ? `Spend ${min(b.requiredMs)} min in ${listed(b.habitApps, "or")} on the phone` : `Wait ${min(b.requiredMs)} min on the block page`;
  if (b.trigger === "TIMER") return `${time}, then it ${unlock}.`;
  const need = b.requiredItems === -1 ? (items === 1 ? "the item" : `all ${items} items`) : `${b.requiredItems} of ${items} items`;
  if (b.trigger === "CHECKLIST") return `Do ${need}, then it ${unlock}.`;
  return `${time} ${b.combineOr ? "or" : "and"} do every item, then it ${unlock}.`;
}

/** A block's rules in words; it can have several (I44). */
function how(b) {
  const rules = [
    b.mode === "HABIT" && habitHow(b),
    b.hasLimit && limitHow(b),
    b.mode !== "SCHEDULE" && b.hoursText && `Blocked outright: ${b.hoursText}.`,
  ].filter(Boolean);
  return rules.length ? rules.join(" ") : null;
}

/** "a", "a and b", "a, b and c". */
const listed = (parts, word = "and") => (parts.length < 2 ? parts[0] ?? "" : `${parts.slice(0, -1).join(", ")} ${word} ${parts[parts.length - 1]}`);
const units = (milli) => +(milli / 1000).toFixed(3);

/** What's left of one thing a habit block asks for, in a few words, or null once it's done (or it can't open anything). */
function itemLeft(i) {
  if (i.done) return null;
  const x = i.habit;
  if (!x) return i.text;
  if (x.unlock == null) return null; // an "at most" habit never opens a block
  const left = Math.max(0, x.unlock - x.amount);
  if (x.kind === "TIMER") return `${x.name}: ${Math.ceil(left / 1000)} more min`;
  if (x.kind === "COUNT") return `${x.name}: ${units(left)} more${x.unit ? ` ${x.unit}` : ""}`;
  return x.name;
}

/**
 * The block page's words for a habit block that holds it, as Habits First's: "To unlock
 * reddit.com, finish your habits first!" (or its timer, for a block that has only that), and
 * one line of what's left: each thing not done yet, "Any 2 of …" when it needs only some, "… or
 * 12 more min on the timer" when either will do. [what]: the app's or site's name.
 */
function unlockWords(b, what) {
  const timerOnly = b.trigger === "TIMER";
  const tasks = timerOnly ? [] : b.items.map(itemLeft).filter(Boolean);
  const hasTimer = (timerOnly || b.trigger === "COMBINED") && b.timerMs < b.requiredMs;
  const timer = hasTimer ? `${Math.ceil((b.requiredMs - b.timerMs) / 60_000)} more min on the timer` : null;
  const need = b.trigger === "CHECKLIST" && b.requiredItems !== -1 ? b.requiredItems - b.items.filter((i) => i.done).length : tasks.length;
  const todo = need > 0 && need < tasks.length ? [`Any ${need} of ${listed(tasks, "or")}`] : tasks;
  const left = b.combineOr && timer && todo.length ? `${listed(todo)} or ${timer}` : listed([...todo, timer].filter(Boolean));
  return {
    title: `To unlock ${what}, ${timerOnly ? "wait out its timer" : "finish your habits"} first!`,
    left: left ? `${left[0].toUpperCase()}${left.slice(1)}.` : null,
  };
}

// ---- the wait (contract §2.3): a ring counting down over the dimmed page ---------------------
// Its length and its rules are the daemon's: 60 s, confirmed once over, cancelled by leaving.

const RING_R = 80;
const RING_C = 2 * Math.PI * RING_R;

/** The ring and the seconds in it. */
function ring() {
  const arc = s("circle", { class: "arc", cx: 92, cy: 92, r: RING_R, "stroke-dasharray": RING_C, "stroke-dashoffset": 0 });
  const num = h("b", {}, "");
  const unit = h("span", {}, "s");
  const node = h("div", { class: "ring" },
    s("svg", { viewBox: "0 0 184 184", "aria-hidden": "true" }, s("circle", { class: "track", cx: 92, cy: 92, r: RING_R }), arc),
    h("div", { class: "ring-num" }, num, unit));
  return {
    node,
    set(left, total) {
      const frac = total > 0 ? Math.max(0, Math.min(1, left / total)) : 0;
      arc.setAttribute("stroke-dashoffset", String(RING_C * (1 - frac)));
      const seconds = Math.ceil(Math.max(0, left) / 1000);
      const long = total > 60_000; // "4:59" for a wait of minutes, seconds alone for one of a minute
      const text = long ? clock(seconds * 1000) : String(seconds);
      if (num.textContent !== text) num.textContent = text;
      unit.hidden = long;
      node.classList.toggle("long", long);
      node.classList.toggle("done", left <= 0);
    },
  };
}

let waitView = null; // { node, update, key }
let waitFrame = 0;

/** Shows, updates or takes down the wait: a loosening's (guard), or minutes being bought. */
function showWait() {
  const sub = state?.subject;
  const buying = onBlockPage && sub?.overrideReadyAtWall && !sub.overrideRejection;
  const want = guard ? `guard:${guard.token}` : buying ? `buy:${sub.overrideReadyAtWall}` : null;
  if (!want) {
    waitView?.node.remove();
    waitView = null;
    cancelAnimationFrame(waitFrame);
    return;
  }
  if (waitView?.key !== want) {
    waitView?.node.remove();
    waitView = guard ? guardModal() : buyModal();
    waitView.key = want;
    document.body.append(waitView.node);
    waitView.node.querySelector("input, .btn")?.focus();
  }
  cancelAnimationFrame(waitFrame);
  const step = () => {
    if (!waitView) return;
    waitView.update();
    waitFrame = requestAnimationFrame(step);
  };
  step();
}

function guardModal() {
  const r = ring();
  const cancel = () => { cancelGuard(); render(); };
  const node = h("div", { class: "scrim", role: "dialog", "aria-modal": "true", "aria-label": guard.label, onkeydown: (e) => e.key === "Escape" && cancel() },
    h("div", { class: "modal" },
      r.node,
      h("p", { class: "what" }, guard.label),
      h("button", { class: "btn outline", type: "button", onclick: cancel }, "Cancel")));
  return { node, update: () => guard && r.set(guard.until - Date.now(), guard.waitMs) };
}

// ---- buying minutes (contract I34) ---------------------------------------------------------
// The daemon owns the wait and checks the sentence; this page only shows them.

function subjectBody() {
  return blockedApp ? { app: blockedApp } : { site: blockedSite };
}

async function buy(op, extra = {}) {
  const result = await post("/api/override", { op, ...subjectBody(), ...extra });
  message = result.error ?? "";
  if (op === "claim" && !result.error) phrase = "";
  refresh();
}

function buyModal() {
  const r = ring();
  const minutes = min(state.settings.grantMs);
  const claim = () => buy("claim", { phrase });
  const button = h("button", { class: "btn primary", type: "button", onclick: claim }, `Open for ${minutes} min`);
  const error = h("p", { class: "phrase-line bad" });
  const node = h("div", { class: "scrim", role: "dialog", "aria-modal": "true", "aria-label": `${minutes} more minutes`, onkeydown: (e) => e.key === "Escape" && buy("cancel") },
    h("div", { class: "modal" },
      r.node,
      h("p", { class: "what" }, `${blockedApp ? appName(blockedApp) : blockedSite} · ${minutes} min`),
      h("p", { class: "phrase-line" }, "Type ", h("b", {}, `“${state.settings.phrase}”`)),
      h("input", {
        type: "text", class: "phrase", value: phrase, placeholder: state.settings.phrase, autocomplete: "off", spellcheck: false,
        oninput: (e) => (phrase = e.target.value), onkeydown: (e) => e.key === "Enter" && claim(),
      }),
      error,
      h("div", { class: "actions" },
        button,
        h("button", { class: "btn outline", type: "button", onclick: () => buy("cancel") }, "Cancel"))));
  return {
    node,
    update: () => {
      const sub = state?.subject;
      if (!sub?.overrideReadyAtWall) return;
      const left = sub.overrideReadyAtWall - (Date.now() + clockOffset);
      r.set(left, state.settings.waitMs);
      button.disabled = left > 0;
      if (error.textContent !== message) error.textContent = message;
    },
  };
}

// ---- Blocks --------------------------------------------------------------------------------

/** Off the block page: back where you came from; with nowhere to go, the tab closes or, failing that, all blocks. */
let leaving = null;
const LEFT_KEY = "xrnrule.left";
/**
 * Back from the block page can land on an earlier page of the same site, which comes straight here
 * again: one press for each page read there. Within [LEFT_MS] of the press it goes on back by itself.
 */
const LEFT_MS = 6000;
function stillLeaving() {
  try {
    const left = JSON.parse(sessionStorage.getItem(LEFT_KEY) ?? "null");
    const since = Date.now() - (left?.at ?? 0);
    return left?.site === (blockedApp ?? blockedSite) && since >= 0 && since < LEFT_MS;
  } catch {
    return false;
  }
}
function leaveBlockPage() {
  try {
    sessionStorage.setItem(LEFT_KEY, JSON.stringify({ site: blockedApp ?? blockedSite, at: Date.now() }));
  } catch {} // no storage here: one press a page
  if (history.length > 1) history.back();
  else window.close();
  leaving = setTimeout(() => location.replace("/"), 1200);
}
window.addEventListener("pagehide", () => clearTimeout(leaving));

/** The daemon's windows ({days, startMin, endMin}) as the shared state writes a schedule, for daySpans. */
const windowOf = (start, end) => (start == null ? null : { startMinuteOfDay: start, endMinuteOfDay: end });
const moreOf = (list) => (list ?? []).map((w) => ({ days: w.days, window: windowOf(w.startMin, w.endMin) }));
const scheduleOf = (b) => ({ activeDays: b.scheduleDays, activeWindow: windowOf(b.scheduleStart, b.scheduleEnd), moreWindows: moreOf(b.moreWindows) });
const hoursOf = (b) => (b.hoursDays == null ? null : { activeDays: b.hoursDays, activeWindow: windowOf(b.hoursStart, b.hoursEnd), moreWindows: moreOf(b.hoursMore) });

/** Today's 24 hours under a schedule, with now marked, where the devices are (I54). */
function hoursStrip(schedule, blockedNow) {
  const at = clockAt(historyData?.zone, Date.now() + clockOffset);
  return dayStrip(daySpans(schedule, at.iso), at.minute, blockedNow);
}

/** A piece of a bar: filled as far as it has gone, its glyph and its figure on it. */
const piece = (ic, label, fraction, cls = "", share = 1) =>
  h("div", { class: `piece ${cls}`.trim(), style: { "flex-grow": String(share) } },
    fraction > 0 && h("i", { style: { width: `${Math.min(100, fraction * 100)}%` } }), icon(ic), h("span", {}, label));

/** Today's 24 hours: open green, blocked grey, the stretch that holds it now red, now marked, and the times it changes under it. */
function dayBar(spans, now) {
  const pct = (m) => `${(m / 1440) * 100}%`;
  const edges = [...new Set([0, 1440, ...spans.flat()])].sort((a, b) => a - b);
  const at = (m) => `${String(Math.floor(m / 60) % 24).padStart(2, "0")}:${String(m % 60).padStart(2, "0")}`;
  // The next change first, and none so near another that the two would touch (the phone's HeldPicture.marks).
  const marks = [];
  for (const m of edges.slice(1, -1).sort((a, b) => ((a - now + 1439) % 1440) - ((b - now + 1439) % 1440))) if (marks.every((x) => Math.abs(x - m) >= 150)) marks.push(m);
  return h("div", { class: "dayhours" },
    h("div", { class: "bar" },
      edges.slice(1).map((to, i) => {
        const from = edges[i];
        const held = spans.some(([a, b]) => from >= a && to <= b);
        return h("i", { class: !held ? "" : now >= from && now < to ? "now" : "shut", style: { left: pct(from), width: pct(to - from) } });
      }),
      h("b", { style: { left: pct(now) } })),
    marks.length > 0 && h("div", { class: "at" }, marks.map((m, i) => h("span", { class: i ? "" : "next", style: { left: pct(m) } }, at(m)))));
}

/**
 * A block held by time, on the block page: nothing to do here, so its rules, drawn (the phone's
 * HeldCard): the day with its blocked hours, the week's days when some are free, so much in a row
 * and then the break, the day's limit, and whether the phone counts with it. In words in its title.
 */
function heldCard(b, key) {
  const schedule = b.mode === "SCHEDULE" ? scheduleOf(b) : hoursOf(b);
  const at = clockAt(historyData?.zone, Date.now() + clockOffset);
  const days = schedule ? new Set([...schedule.activeDays, ...schedule.moreWindows.flatMap((w) => w.days)]) : new Set();
  const amount = (used, of) => `${min(Math.min(used, of))} / ${min(of)} min`;
  const bars = [];
  if (b.lockdownRemainingMs > 0) bars.push(piece("lock", `${duration(b.lockdownRemainingMs)} left`, 1 - b.lockdownRemainingMs / Math.max(1, b.lockdownMs), "over"));
  if (b.hasLimit) {
    if (b.allowanceMs > 0) bars.push(piece("hourglass", amount(b.allowanceUsedMs, b.allowanceMs), b.allowanceUsedMs / b.allowanceMs, limitTone(b.allowanceUsedMs / b.allowanceMs)));
    const cap = b.caps?.find((c) => c.targets.some((t) => t === key));
    if (cap) bars.push(piece("hourglass", amount(cap.usedMs, cap.limitMs), cap.usedMs / cap.limitMs, limitTone(cap.usedMs / cap.limitMs)));
    if (b.rowMs > 0) {
      const resting = b.rowBreakRemainingMs > 0;
      const used = resting ? 1 : b.rowUsedMs / b.rowMs;
      const share = Math.min(0.58, Math.max(0.42, b.rowMs / (b.rowMs + b.rowBreakMs)));
      bars.push(h("div", { class: "pair" },
        piece("timer", resting || b.rowUsedMs < 60_000 ? `${min(b.rowMs)} min` : amount(b.rowUsedMs, b.rowMs), used, limitTone(used), share),
        piece("coffee", resting ? `${clock(b.rowBreakRemainingMs)} left` : `${min(b.rowBreakMs)} min off`, resting ? 1 - b.rowBreakRemainingMs / b.rowBreakMs : 0, "rest", 1 - share)));
    }
    if (b.opensPerDay > 10) bars.push(piece("lockOpen", `${b.opensUsed} / ${b.opensPerDay}`, b.opensUsed / b.opensPerDay, limitTone(b.opensUsed / b.opensPerDay)));
    else if (b.opensPerDay > 0) bars.push(h("div", { class: `opens ${limitTone(b.opensUsed / b.opensPerDay)}` }, Array.from({ length: b.opensPerDay }, (_, i) => h("i", { class: i < b.opensUsed ? "used" : "" }))));
  }
  const words = `${b.name}: ${how(b) ?? b.hoursText ?? b.scheduleText ?? b.headline.text}`;
  if (!schedule && !bars.length) return h("p", { class: "rule" }, h("b", {}, b.name), ` · ${b.headline.text}`); // a focus event or a night: no hours of its own
  const shares = b.hasLimit && bars.length > 0;
  return h("section", { class: "held", role: "img", title: words, "aria-label": words },
    h("div", { class: "top" }, h("b", {}, b.name),
      days.size > 0 && days.size < 7 && h("span", { class: "week" }, [..."MTWTFSS"].map((d, i) => h("i", { class: `${days.has(i + 1) ? "on" : ""}${i + 1 === at.iso ? " this-day" : ""}`.trim() }, d)))),
    schedule && dayBar(daySpans(schedule, at.iso), at.minute),
    bars,
    shares && h("div", { class: `shares${b.perDevice ? " own" : ""}` }, icon("phone"), h("i"), icon("laptop")));
}

/** A round tick, the phone's row action. */
const tick = (key, checked, disabled, onchange) =>
  h("input", { type: "checkbox", class: "tick", "data-key": key, checked, disabled, onchange, "aria-label": "Done" });

/** A round button at the end of a row: an icon (filled in the row's colour with "fill"), or a short text ("+1"). */
const ract = (key, content, title, onclick, cls = "") =>
  h("button", { type: "button", class: `ract ${cls}`.trim(), "data-key": key, title, "aria-label": title, onclick }, cls.includes("text") ? content : icon(content));

/**
 * A block's limit and its blocked hours, on any kind of block that has them (I44): a limit's row
 * in the data colour, amber from 80 % and red once used up; the hours in grey with today's strip.
 */
function ruleRows(b) {
  const rows = [];
  if (b.hasLimit) {
    if (b.allowanceMs > 0) {
      const f = b.allowanceUsedMs / b.allowanceMs;
      rows.push(row({ ic: "hourglass", label: b.perDevice ? "Daily limit, this laptop" : "Daily limit", value: `${min(b.allowanceUsedMs)} / ${min(b.allowanceMs)} min`, fraction: f, tone: limitTone(f), note: limitNote(b) }));
    }
    // I64: minutes of their own for some of it, under the whole's.
    for (const c of b.caps ?? []) {
      const f = c.usedMs / c.limitMs;
      rows.push(row({ ic: logo(c.targets[0], 24), label: c.targets.map(targetName).join(", "), value: `${min(c.usedMs)} / ${min(c.limitMs)} min`, fraction: f, tone: limitTone(f) }));
    }
    if (b.rowMs > 0) {
      const f = b.rowUsedMs / b.rowMs;
      rows.push(row({
        ic: "timer", label: "Time in a row", value: `${min(b.rowUsedMs)} / ${min(b.rowMs)} min`, fraction: f, tone: limitTone(f),
        note: b.rowBreakRemainingMs > 0 ? `Break · ${clock(b.rowBreakRemainingMs)}` : null,
      }));
    }
    if (b.opensPerDay > 0) {
      const f = b.opensUsed / b.opensPerDay;
      rows.push(row({ ic: "lockOpen", label: b.perDevice ? "Opens today, this laptop" : "Opens today", value: `${b.opensUsed} / ${b.opensPerDay}`, fraction: f, tone: limitTone(f) }));
    }
  }
  if (b.mode !== "SCHEDULE" && b.hoursText) {
    rows.push(row({ ic: "calendar", label: "Blocked hours", note: b.hoursText, tone: "plain", dim: b.reason !== "HOURS", strip: hoursStrip(hoursOf(b), b.reason === "HOURS") }));
  }
  return rows;
}

/** A habit's last days, oldest first, a square each: done in its colour, part of it faint, none grey. */
function daySquares(days) {
  if (!days?.length) return null;
  return h("div", { class: "squares", "aria-label": `${days.filter((d) => d === "DONE").length} of the last ${days.length} days` },
    days.map((d) => h("i", { class: d === "DONE" ? "done" : d === "PART" ? "part" : "" })));
}

/** A habit's glyph by its kind, as the phone's habitIcon falls back to. */
const HABIT_GLYPH = { TIMER: "timer", COUNT: "addCircle", CHECK: "task" };

/**
 * A habit (contract I23, I36), as Habits First's row: its glyph and its bar in its own colour
 * (Loop's palette, where the state says which; else the data colour), its name, "12 / 20 pages";
 * tick it (on the item's day), add to it, or run its focus timer from the round button. Amounts
 * are thousandths of the unit.
 */
function habitRow(x) {
  const unit = x.unit && x.kind !== "TIMER" ? ` ${x.unit}` : "";
  const label = x.name + (x.yesterday ? " (yesterday)" : "");
  const look = { ic: HABIT_GLYPH[x.kind] ?? "task", hue: habitHue(x.color), label };
  if (x.kind === "CHECK") {
    const ticked = x.dayValue === YES_MANUAL;
    const done = ticked || x.dayValue === YES_AUTO;
    return row({
      ...look, dim: done, strip: daySquares(x.days),
      value: x.unlock === null ? "Never opens" : x.spent > 0 && x.amount < 1 ? "Used" : null,
      action: tick(`habit:${x.id}`, done, false, () => act({ type: "set", habitId: x.id, day: x.day, value: ticked ? NO : YES_MANUAL })),
    });
  }
  const toward = x.unlock === null ? "Never opens"
    : x.kind === "TIMER" ? `${Math.floor(Math.min(x.amount, x.unlock) / 1000)} / ${units(x.unlock)} min` : `${units(Math.min(x.amount, x.unlock))} / ${units(x.unlock)}${unit}`;
  const actions = [];
  if (x.kind === "COUNT" && !x.yesterday) {
    if (x.dayValue > 0) actions.push(ract(`minus:${x.id}`, "−1", "Less one", () => act({ type: "log", habitId: x.id, amount: -1000 }), "text"));
    actions.push(ract(`plus:${x.id}`, "+1", "Add one", () => act({ type: "log", habitId: x.id, amount: 1000 }), "text"));
  }
  if (x.kind === "TIMER" && !x.yesterday) {
    actions.push(ract(`focus:${x.id}`, x.focusing ? "pause" : "play", x.focusing ? "Pause" : x.onBreak ? "Resume" : "Focus", () => act({ type: x.focusing ? "focusPause" : "focus", habitId: x.id }), "fill"));
  }
  if (x.kind === "TIMER" && (x.focusing || x.onBreak)) actions.push(ract(`end:${x.id}`, "check", "End", () => act({ type: "focusEnd" }), "ring"));
  const fraction = x.unlock ? Math.min(1, x.amount / Math.max(1, x.unlock)) : null;
  return row({ ...look, value: toward, fraction, done: fraction === 1, action: actions, strip: daySquares(x.days) });
}

/**
 * A habit block's body, as the phone's: why an earned unlock can't open now (Habits First's grey
 * "no unlocks available"), "DO ALL", then a row per thing it asks for. Opening an earned unlock
 * is the card's one action, at its right.
 */
function habitBody(b) {
  if (b.state === "UNLOCKED") return []; // the headline says how long
  const out = [];
  if (b.state === "EARNED") {
    if (b.redeemRejection === "CAP_REACHED") out.push(h("div", { class: "pill" }, `${min(state.unlockCommittedMs)} of ${state.eveningUsedMs ? "tonight" : "today"}'s ${min(state.dailyCapMs)} min of unlocks used · this one is ${min(b.earnedMs ?? b.unlockMs)}`));
    else if (b.redeemRejection === "HELD") out.push(h("div", { class: "pill" }, "Done · opens once it's no longer blocked")); // I44: opening now would open nothing
    else if (b.redeemRejection === "OPEN") out.push(h("div", { class: "pill" }, "Done · nothing to open yet")); // I44: likewise
  }
  const armed = b.state === "ARMED";
  const rows = b.items.map((i) => {
    if (i.habit) return habitRow(i.habit);
    // An NFC tag (I43): only the phone ticks it, by reading the tag; unticking is always fine.
    if (i.tag) {
      return row({
        ic: "nfc", tone: "plain", label: i.text, dim: i.done, value: i.done ? "Scanned" : "On the phone",
        action: tick(`item:${i.id}`, i.done, !(armed && i.done), (e) => act({ type: "toggle", itemId: i.id, done: e.target.checked })),
      });
    }
    return row({ ic: "task", tone: "plain", label: i.text, dim: i.done, action: tick(`item:${i.id}`, i.done, !armed, (e) => act({ type: "toggle", itemId: i.id, done: e.target.checked })) });
  });
  if (b.trigger === "TIMER" || b.trigger === "COMBINED") {
    rows.push(row({
      ic: "timer", label: b.habitApps?.length ? `Time in ${listed(b.habitApps, "or")}, on the phone` : "Timer", value: `${clock(Math.min(b.timerMs, b.requiredMs))} / ${clock(b.requiredMs)}`,
      fraction: b.timerMs / Math.max(1, b.requiredMs),
      // Time in another app counts by itself (I16): nothing to start.
      action: armed && !b.habitApps?.length && b.timerMs < b.requiredMs && ract(`timer:${b.id}`, b.timerRunning ? "pause" : "play", b.timerRunning ? "Pause" : "Start", () => act({ type: "timer", blockId: b.id, running: !b.timerRunning }), "fill"),
    }));
  }
  out.push(tag(joinTag(b, rows.length)));
  if (!rows.length) out.push(h("span", { class: "label" }, "Nothing unlocks it yet"));
  out.push(...rows);
  return out.filter(Boolean);
}

/** Daily limit, schedule, lockdown: no habit to do, so the card says where the rule stands. */
function strictBody(b) {
  if (b.mode === "ALLOWANCE") return ruleRows(b);
  if (b.mode === "SCHEDULE") {
    return b.scheduleText ? [row({ ic: "calendar", label: "Blocked hours", note: b.scheduleText, tone: "plain", dim: !b.blocking, strip: hoursStrip(scheduleOf(b), b.blocking) })] : [];
  }
  if (b.mode === "LOCKDOWN") {
    if (b.lockdownRemainingMs > 0) {
      return [row({ ic: "lock", label: "Locked down", value: `${clock(b.lockdownRemainingMs)} left`, fraction: 1 - b.lockdownRemainingMs / Math.max(1, b.lockdownMs) })];
    }
    // The headline says it is over; starting it again is the card's action, at its right.
    return [row({ ic: "lock", tone: "plain", dim: true, label: `${duration(b.lockdownMs)} lockdown` })];
  }
  return [];
}

/**
 * A block's one allowed action, where its state would be: open an earned unlock, or block it
 * again once a lockdown is over. Null for every other block: the state shows instead.
 */
function sideAction(b) {
  if (onBlockPage && state.subject?.ready === b.id && !(b.bank && b.bankSaveMs > 0)) return null; // the page's own button
  if (b.mode === "HABIT" && b.state === "EARNED" && !b.redeemRejection) {
    const open = h("button", { class: "btn primary act", type: "button", "data-key": `redeem:${b.id}`, title: `Open for ${min(b.earnedMs ?? b.unlockMs)} min`, onclick: () => act({ type: "redeem", blockId: b.id }) },
      icon("lockOpen"), `Open ${min(b.earnedMs ?? b.unlockMs)} min`);
    // I74: Save beside Open when the block banks for the weekend.
    return b.bank && b.bankSaveMs > 0 ? h("div", { class: "acts" }, open, saveButton(b)) : open;
  }
  // Nothing is shut for it to open (I44), but it can still be kept.
  if (b.mode === "HABIT" && b.redeemRejection === "OPEN" && b.bank && b.bankSaveMs > 0) return saveButton(b);
  // I74: Open what was saved, on Saturday or Sunday.
  if (b.mode === "HABIT" && b.bank && b.bankOpenMs > 0) {
    return h("button", { class: "btn primary act", type: "button", "data-key": `bank:${b.id}`, title: `Open ${min(b.bankOpenMs)} min from what you saved`, onclick: () => act({ type: "openBank", blockId: b.id }) },
      icon("lockOpen"), `Open saved ${min(b.bankOpenMs)} min`);
  }
  // I63: a week of only watching is enough to go by.
  if (b.watchSinceWall && Date.now() + clockOffset - b.watchSinceWall >= WATCH_DAYS * DAY_MS && !onBlockPage) {
    return h("button", { class: "btn outline act", type: "button", "data-key": `enforce:${b.id}`, onclick: () => enforce(b) }, "Turn on");
  }
  if (b.mode === "LOCKDOWN" && b.enabled && b.lockdownRemainingMs === 0) {
    return h("button", { class: "btn outline act", type: "button", "data-key": `lockdown:${b.id}`, title: `Block again for ${duration(b.lockdownMs)}`, onclick: () => act({ type: "lockdown", blockId: b.id }) },
      icon("lock"), "Block again");
  }
  return null;
}

/** I74: saves the block's earned unlock for the weekend. */
const saveButton = (b) =>
  h("button", { class: "btn outline act", type: "button", "data-key": `save:${b.id}`, title: `Save ${min(b.bankSaveMs)} min for the weekend`, onclick: () => act({ type: "saveCredit", blockId: b.id }) },
    icon("moreTime"), `Save ${min(b.bankSaveMs)} min`);

const WATCH_DAYS = 7;

/** What a block that only watches would have blocked since it began (I63), on both devices: "Would have blocked 23×". */
function wouldHave(b) {
  if (!b.watchSinceWall || !historyData) return null;
  const times = historyData.events.filter((e) => e.t === "would" && e.block === b.id && e.at >= b.watchSinceWall).length;
  return `Would have blocked ${times}×`;
}

async function enforce(b) {
  const result = await post("/api/enforce", { blockId: b.id });
  message = result.error ?? "";
  refresh();
}

/** I61: "Keep as it is": a block's change waiting for the morning is dropped, or the settings' (no [blockId]). */
async function keepAsItIs(blockId) {
  await post("/api/keep", blockId ? { blockId } : {});
  prefsKey = "";
  refresh();
}

/** What waits for the morning, and its one button. */
const pendingLine = (text, key, onclick, keep = "Keep as it is") => h("div", { class: "pending" }, icon("lockClock"), h("span", {}, text),
  h("button", { class: "quiet", type: "button", "data-key": key, onclick }, keep));

/** Each block's day so far, from the history Insights reads (both devices'), by block id; null until it's in. */
let daysFrom = null; // { data, minute, days }
function blockDays() {
  if (!historyData) return null;
  const now = Date.now() + clockOffset;
  const minute = Math.floor(now / 60_000);
  if (daysFrom?.data !== historyData || daysFrom.minute !== minute) {
    daysFrom = { data: historyData, minute, days: dayByBlock({ events: historyData.events, blocks: historyData.blocks, now, zone: historyData.zone }) };
  }
  return daysFrom.days;
}

/**
 * A block's card, as Habits First's and the phone's: the icons of what it covers and its name
 * (both open its edit page), how it stands in grey words after a coloured dot, its day so far;
 * at the right its state, or its one allowed action, with the edit button under it as Habits
 * First has its lock; then its rules, "DO ALL" and a row per thing it asks for.
 */
function blockCard(b) {
  const cls = TONE[b.headline.tone] ?? "idle";
  const editable = !onBlockPage;
  const day = !onBlockPage && blockDays()?.get(b.id);
  const sub = [
    wouldHave(b) ?? (day && dayLine(day)),
    b.kinds?.length > 0 && kindNames(b.kinds),
    b.devices === "PHONE" && "Phone only",
    b.devices === "LAPTOP" && "Laptop only",
    b.lockedUntilWall && `Locked until ${lockEnd.format(b.lockedUntilWall)}`,
    b.lockText && `Locks ${b.lockText.replace(/^(Every|Week)/, (w) => w.toLowerCase())}`,
    b.hardcore && "Hardcore",
    !onBlockPage && b.tomorrow,
  ].filter(Boolean);
  const body = !b.enabled ? [] : b.mode === "HABIT" ? [...ruleRows(b), ...habitBody(b)] : strictBody(b);
  const head = [
    cluster(logosOf(b), 46, coverOf(b)),
    h("div", { class: "name" }, h("h3", {}, h("span", {}, b.name)), h("div", { class: `headline ${cls}` }, b.headline.text), sub.length > 0 && h("div", { class: "sub" }, sub.join(" · "))),
  ];
  if (picking) {
    const on = picking.has(b.id);
    const pick = () => { on ? picking.delete(b.id) : picking.add(b.id); render(); };
    return h("section", { class: `card bcard${b.combinable ? "" : " off"}`, "data-block": b.id },
      h("div", { class: "head" },
        h("button", { class: "open", type: "button", "data-key": `pick:${b.id}`, disabled: !b.combinable, "aria-pressed": String(on), onclick: pick }, head),
        b.combinable && tick(`picked:${b.id}`, on, false, pick)));
  }
  return h("section", { class: `card bcard${b.enabled ? "" : " off"}`, "data-block": b.id },
    h("div", { class: "head" },
      editable ? h("button", { class: "open", type: "button", "data-key": `open:${b.id}`, title: "Edit", onclick: () => openForm(b) }, head) : h("div", { class: "open" }, head),
      h("div", { class: "side" },
        sideAction(b) ?? statePill(cls, b.headline.text),
        b.mode === "HABIT" && b.state === "EARNED" && !b.redeemRejection && !onBlockPage && b.unlockCost && h("span", { class: "cost" }, b.unlockCost),
        editable && h("div", { class: "tools" },
          lockChoices(b, Date.now() + clockOffset).length > 0 && h("button", { class: "round small edit", type: "button", "data-key": `lock:${b.id}`, title: "Lock", "aria-label": `Lock ${b.name}`, onclick: () => openLock(b) }, icon("lockClock")),
          h("button", { class: "round small edit", type: "button", "data-key": `edit:${b.id}`, title: "Edit", "aria-label": `Edit ${b.name}`, onclick: () => openForm(b) }, icon("edit")),
          onSwitch(b)))),
    body.length > 0 && h("div", { class: "rows" }, body),
    !onBlockPage && b.pending && pendingLine(`${b.pending.deletes ? "Deleted" : b.pending.turnsOff ? "Off" : "Changes"} ${b.pending.at}`, `keep:${b.id}`, () => keepAsItIs(b.id)));
}

// ---- on and off (contract I58) -----------------------------------------------------------------
// The phone's switch: on at once; off asks for how long, then waits as any loosening does.

const OFF_DAYS = [[1, "Today"], [3, "3 days"], [7, "A week"], [0, "Until I turn it on"]];
let turningOff = null; // { blockId, name } while the length is being picked
let offView = null; // { node, key }

function onSwitch(b) {
  return h("input", {
    type: "checkbox", role: "switch", class: "switch", "data-key": `on:${b.id}`, checked: b.enabled, title: b.enabled ? "Turn off" : "Turn on", "aria-label": `${b.name} on`,
    onchange: (e) => {
      const on = e.target.checked;
      e.target.checked = b.enabled; // as the daemon has it, until it says otherwise
      if (on) return setOn(b.id, b.name, true);
      turningOff = { blockId: b.id, name: b.name };
      render();
    },
  });
}

async function setOn(blockId, name, on, days = 0) {
  turningOff = null;
  const result = await post("/api/enabled", { blockId, on, days });
  message = result.error ?? "";
  if (result.token) startGuard(result.token, result.waitMs, result.label ?? `Turning ${name} off`, false);
  refresh();
}

/** Shows or takes down the picker of how long. */
function showOff() {
  const want = turningOff?.blockId ?? null;
  if ((offView?.key ?? null) === want) return;
  offView?.node.remove();
  offView = null;
  if (!want) return;
  const { blockId, name } = turningOff;
  const close = () => { turningOff = null; render(); };
  const first = (days, label) => (days === 1 && state?.settings.loosenNextDay ? "Tomorrow" : label);
  const node = h("div", { class: "scrim", role: "dialog", "aria-modal": "true", "aria-label": `Turn ${name} off`, onkeydown: (e) => e.key === "Escape" && close() },
    h("div", { class: "modal" },
      h("p", { class: "what" }, `Turn ${name} off`),
      h("div", { class: "actions" }, OFF_DAYS.map(([days, label]) => h("button", { class: "btn outline", type: "button", "data-key": `offfor:${days}`, onclick: () => setOn(blockId, name, false, days) }, first(days, label)))),
      h("button", { class: "btn outline", type: "button", onclick: close }, "Cancel")));
  offView = { node, key: want };
  document.body.append(node);
  node.querySelector(".btn")?.focus();
}

// ---- several into one (contract I64) ---------------------------------------------------------
// "Combine" turns the cards into a list to pick from; the daemon says what the picked ones make,
// and its form opens on that. Saving it is one change: one wait, for the longest any of them asks.

function pickToCombine(on) {
  picking = on ? new Set() : null;
  message = "";
  render();
}

async function combinePicked() {
  const ids = state.blocks.map((b) => b.id).filter((id) => picking.has(id));
  const made = await fetch(`/api/combine?ids=${encodeURIComponent(ids.join(","))}`, { cache: "no-store" }).then((r) => r.json()).catch(() => ({ error: "The laptop app isn't answering" }));
  if (made.error) {
    message = made.error;
    return render();
  }
  const names = state.blocks.filter((b) => ids.includes(b.id)).map((b) => b.name);
  picking = null;
  openForm({ ...made, name: made.name || names.join(", ") }, null, ids);
}

/** A new block's form with everything [b] has; nothing is made until it's saved. */
async function copyBlock(b) {
  const made = await fetch(`/api/copy?id=${encodeURIComponent(b.id)}`, { cache: "no-store" }).then((r) => r.json()).catch(() => ({ error: "The laptop app isn't answering" }));
  if (made.error) return showFormError(made.error);
  openForm(made, null, null, b.id);
}

// ---- locking from the card (contract I39) ---------------------------------------------------
// 1, 7 or 30 days from now, confirmed once: only an emergency unlock on the phone ends it early
// (I40). The daemon applies it at once, since locking only tightens, and never shortens a lock.

const DAY_MS = 86_400_000;
const LOCK_DAYS = [1, 7, 30];
const dayCount = (d) => (d === 1 ? "1 day" : `${d} days`);
const lockUntil = new Intl.DateTimeFormat(undefined, { weekday: "short", day: "numeric", month: "short", hour: "2-digit", minute: "2-digit", hourCycle: "h23" });

/** The card's lock lengths, in days, that end later than the lock [b] has at [now]: locking only tightens. */
function lockChoices(b, now) {
  return LOCK_DAYS.filter((d) => !b.lockedUntilWall || now + d * DAY_MS > b.lockedUntilWall);
}

let locking = null; // { blockId, name, days: null while picking }
let lockView = null; // { node, key }

function openLock(b) {
  locking = { blockId: b.id, name: b.name, days: null };
  render();
}

function closeLock() {
  locking = null;
  render();
}

async function lockFor(days) {
  const { blockId } = locking;
  locking = null;
  const result = await post("/api/lock", { blockId, days });
  message = result.error ?? "";
  refresh();
}

/** Shows or takes down the lock's dialog: the lengths, then the end to confirm. */
function showLock() {
  const want = locking && `${locking.blockId}:${locking.days}`;
  if (lockView?.key === want) return;
  lockView?.node.remove();
  lockView = null;
  if (!want) return;
  const b = state?.blocks.find((x) => x.id === locking.blockId);
  const now = Date.now() + clockOffset;
  const choices = b ? lockChoices(b, now) : [];
  const body = locking.days == null
    ? [
      h("p", { class: "what" }, `Lock ${locking.name}`),
      h("div", { class: "actions" }, choices.map((d) => h("button", { class: "btn outline", type: "button", "data-key": `lockfor:${d}`, onclick: () => { locking = { ...locking, days: d }; render(); } }, dayCount(d)))),
      h("button", { class: "btn outline", type: "button", onclick: closeLock }, "Cancel"),
    ]
    : [
      h("p", { class: "what" }, `${locking.name} · until ${lockUntil.format(now + locking.days * DAY_MS)}`),
      h("p", { class: "phrase-line" }, `Emergency unlocks left · ${state?.emergencyLeft ?? 0}`),
      h("div", { class: "actions" },
        h("button", { class: "btn primary", type: "button", "data-key": "lockit", onclick: () => lockFor(locking.days) }, icon("lock"), "Lock"),
        h("button", { class: "btn outline", type: "button", onclick: () => { locking = { ...locking, days: null }; render(); } }, "Back")),
    ];
  const node = h("div", { class: "scrim", role: "dialog", "aria-modal": "true", "aria-label": `Lock ${locking.name}`, onkeydown: (e) => e.key === "Escape" && closeLock() },
    h("div", { class: "modal" }, ...body));
  lockView = { node, key: want };
  document.body.append(node);
  node.querySelector(".btn")?.focus();
}

// ---- the block form ------------------------------------------------------------------------
// The phone's create screen, on the laptop (BlockForms.kt has the rules). A new block targets
// apps of both devices and websites, and an edit can change its kind and how it unlocks; anything
// that loosens it waits with the page open. An NFC tag and hardcore need the phone.

const DAYS = ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"];
const hhmm = (m) => `${String(Math.floor(m / 60)).padStart(2, "0")}:${String(m % 60).padStart(2, "0")}`;
// Minutes past midnight from "22:00", "7:30" or "0730"; null for anything else, a half-typed time included.
const minutesOf = (text) => {
  const m = /^(\d{1,2}):?(\d{2})$/.exec(text.trim());
  return !m || +m[1] > 23 || +m[2] > 59 ? null : +m[1] * 60 + +m[2];
};

/**
 * The form on block [b]; on a new one (null), filled in from a link's or a suggestion's [fill]
 * ({site, app, minutes}); or on what the blocks [replaces] become together, or on a copy of the
 * block [copies], [b] as the daemon made it.
 */
async function openForm(b, fill = null, replaces = null, copies = null) {
  cancelGuard();
  message = "";
  const hours = { days: [1, 2, 3, 4, 5, 6, 7], startMin: 540, endMin: 1020, moreWindows: [] };
  const base = { limitOn: false, habitFirst: false, hoursOn: false, hoursAllDay: false, hours, checklist: true, timer: false, combineOr: false, timerMin: 30, unlockMin: 5, selfPaced: true, devices: "BOTH", dailyOn: true, allowanceMin: 30, rowOn: false, rowMin: 15, rowBreakMin: 15, opensOn: false, opensPerDay: 3, openWaitOn: false, openWaitS: 5, perDevice: false, lockdownMin: 60, days: [1, 2, 3, 4, 5], startMin: 540, endMin: 1020, moreWindows: [], allDay: false,
    appTime: false, timerApps: new Set(), kinds: new Set(), rulesOn: false, appsOf: "LAPTOP", itemsText: "", linked: new Map(),
    everything: false, freeChannelsText: "", finishVideoOn: false, finishVideoMin: 5, followFocus: false, followBed: false, bank: false, moreEarn: false,
    byDayOn: false, byDay: {}, stepOn: false, stepBy: 5, stepTo: 15, carryHalf: false, capsOn: false, caps: [], windDownOn: false, windDownMin: 10, watch: false,
    lockOn: false, lockAllDay: false, lock: { days: [1, 2, 3, 4, 5, 6, 7], startMin: 1260, endMin: 420, moreWindows: [] }, moreLimit: false, moreRest: false };
  form = b
    ? {
      blockId: replaces || copies ? null : b.id,
      replaces,
      copies,
      block: b,
      data: {
        ...base,
        name: b.name,
        mode: b.mode,
        checklist: b.mode === "HABIT" && b.trigger !== "TIMER",
        timer: b.mode === "HABIT" && b.trigger !== "CHECKLIST" && !b.habitPackages?.length,
        appTime: b.mode === "HABIT" && b.trigger !== "CHECKLIST" && b.habitPackages?.length > 0,
        timerApps: new Set(b.habitPackages ?? []),
        kinds: new Set(b.kinds ?? []),
        rulesOn: b.mode !== "SCHEDULE" && b.scheduleText != null,
        appsOf: b.desktopApps.length ? "LAPTOP" : "PHONE",
        timerMin: min(b.requiredMs) || 30,
        combineOr: b.combineOr,
        unlockMin: min(b.unlockMs),
        selfPaced: b.selfPaced,
        devices: b.devices,
        dailyOn: !b.hasLimit || b.daily != null,
        limitOn: b.hasLimit || b.mode === "ALLOWANCE",
        habitFirst: b.habitFirst,
        hoursOn: b.hoursDays != null,
        hoursAllDay: b.hoursDays != null && b.hoursStart == null,
        hours: {
          days: b.hoursDays ?? hours.days,
          startMin: b.hoursStart ?? hours.startMin,
          endMin: b.hoursEnd ?? hours.endMin,
          moreWindows: b.hoursMore.map((w) => ({ ...w })),
        },
        allowanceMin: b.daily?.minutes || 30,
        byDayOn: Object.keys(b.daily?.byDay ?? {}).length > 0,
        byDay: { ...b.daily?.byDay },
        stepOn: b.daily?.stepTo != null,
        stepBy: b.daily?.stepBy ?? base.stepBy,
        stepTo: b.daily?.stepTo ?? base.stepTo,
        carryHalf: !!b.carryHalf,
        capsOn: b.caps?.length > 0,
        caps: (b.caps ?? []).map((c) => ({ min: min(c.limitMs), targets: new Set(c.targets) })),
        windDownOn: b.windDownMs > 0,
        windDownMin: min(b.windDownMs) || base.windDownMin,
        watch: b.watchSinceWall != null,
        lockOn: b.lockDays != null,
        lockAllDay: b.lockDays != null && b.lockStart == null,
        lock: {
          days: b.lockDays ?? base.lock.days,
          startMin: b.lockStart ?? base.lock.startMin,
          endMin: b.lockEnd ?? base.lock.endMin,
          moreWindows: (b.lockMore ?? []).map((w) => ({ ...w })),
        },
        moreLimit: b.daily?.stepTo != null || Object.keys(b.daily?.byDay ?? {}).length > 0 || !!b.carryHalf || b.caps?.length > 0,
        moreRest: b.windDownMs > 0 || b.watchSinceWall != null || b.lockDays != null,
        rowOn: b.rowMs > 0,
        rowMin: min(b.rowMs) || 15,
        rowBreakMin: min(b.rowBreakMs) || 15,
        opensOn: b.opensPerDay > 0,
        opensPerDay: b.opensPerDay || 3,
        openWaitOn: b.openWaitS > 0,
        openWaitS: b.openWaitS || 5,
        perDevice: b.perDevice,
        lockdownMin: min(b.lockdownMs) || 60,
        everything: !!b.everything,
        freeChannelsText: (b.freeChannels ?? []).join("\n"),
        finishVideoOn: (b.finishVideoMs ?? 0) > 0,
        finishVideoMin: min(b.finishVideoMs) || 5,
        followFocus: !!b.followFocus,
        followBed: !!b.followBed,
        bank: !!b.bank,
        moreEarn: !!b.everything || (b.freeChannels ?? []).length > 0 || (b.finishVideoMs ?? 0) > 0 || !!b.followFocus || !!b.followBed || !!b.bank,
        days: b.scheduleDays.length ? b.scheduleDays : base.days,
        startMin: b.scheduleStart ?? base.startMin,
        endMin: b.scheduleEnd ?? base.endMin,
        moreWindows: b.moreWindows.map((w) => ({ ...w })),
        allDay: b.scheduleStart == null,
        wholeDays: b.mode === "SCHEDULE" && b.scheduleStart == null,
        newTask: "",
      },
      apps: new Set(b.desktopApps), phone: new Set(b.phonePackages ?? []), sitesText: b.sites.join("\n"), exceptText: b.exceptSites.join("\n"), filter: "", error: "",
    }
    : {
      blockId: null,
      data: {
        ...base, name: "", kind: "HABIT", setTime: "SCHEDULE",
        ...(fill && { kind: "ALLOWANCE", name: fill.site ?? appName(fill.app), allowanceMin: fill.minutes ?? base.allowanceMin }),
      },
      apps: new Set(fill?.app ? [fill.app] : []), phone: new Set(), sitesText: fill?.site ?? "", exceptText: "", filter: "", error: "",
    };
  formNode = null;
  form.opened = formSnapshot();
  if (window.history?.state?.form === undefined && window.history?.pushState) history.pushState({ form: true }, "");
  window.scrollTo(0, 0);
  render();
  const loads = [];
  if (!apps) loads.push(fetch("/api/apps").then((r) => r.json()).then((list) => (apps = list)));
  if ((!habits || habits.error) && state?.syncConfigured) loads.push(fetch("/api/habits").then((r) => r.json()).then((list) => (habits = list)).catch(() => (habits = { error: "Can't list your habits." })));
  if (!historyData) loads.push(loadHistory()); // the phone's apps, by the names it gave them
  await Promise.allSettled(loads);
  if (!form) return;
  if (fill?.app && form.data.name === fill.app) { // its name came with the list
    const untouched = !formChanged();
    form.data.name = appName(fill.app);
    if (untouched) form.opened = formSnapshot();
  }
  rebuildForm();
}

/** What the form would save, as text: whether anything was changed since it opened. */
const formSnapshot = () => JSON.stringify(
  [form.data, form.apps, form.phone, form.sitesText, form.exceptText],
  (key, value) => (/^(appsOf|more[A-Z]\w*)$/.test(key) ? undefined : value?.size != null && value[Symbol.iterator] ? [...value] : value),
);
const formChanged = () => form?.opened != null && form.opened !== formSnapshot();

function dropForm() {
  form = null;
  formNode = null;
  render();
}

function closeForm() {
  dropForm();
  if (window.history?.state?.form) history.back(); // its own entry, so the browser's Back closes it too
}

/** Off the form without saving: asked first when something was changed. False: it stays open. */
function leaveForm() {
  if (formChanged() && !confirm("Leave without saving?")) return false;
  cancelGuard();
  message = "";
  return true;
}

window.addEventListener("popstate", () => {
  if (!form || window.history?.state?.form) return;
  if (leaveForm()) dropForm();
  else history.pushState({ form: true }, "");
});

/** Whether the form can change a block's kind: any being edited but a lockdown, which stays one. */
const reshapes = () => !!form.blockId && form.data.mode !== "LOCKDOWN";

/**
 * One way to unlock it, or its limit, turned on or off. A block has one timer. Hours keep meaning
 * "blocked" as rules come and go: alone they are its schedule, beside a rule its blocked hours (I44).
 */
function setRule(key, on) {
  const d = form.data;
  const was = formMode();
  d[key] = on;
  if (on && key === "timer") d.appTime = false;
  if (on && key === "appTime") d.timer = false;
  const now = formMode();
  if (reshapes() && was === "SCHEDULE" && now !== "SCHEDULE") {
    d.hoursOn = true;
    d.hoursAllDay = d.allDay;
    d.hours = { days: d.days, startMin: d.startMin, endMin: d.endMin, moreWindows: d.moreWindows };
    Object.assign(d, { rulesOn: false, days: [1, 2, 3, 4, 5, 6, 7], allDay: true, moreWindows: [] });
  } else if (reshapes() && was !== "SCHEDULE" && now === "SCHEDULE") {
    if (d.hoursOn) Object.assign(d, { allDay: d.hoursAllDay, days: d.hours.days, startMin: d.hours.startMin, endMin: d.hours.endMin, moreWindows: d.hours.moreWindows });
    d.hoursOn = false;
    d.wholeDays = true;
  }
}

/** The phone's apps to pick from, [{id, name}]: those its screen time has named, and those picked. */
function phoneAppList(picked, history) {
  const ids = new Set(picked);
  for (const [device, days] of Object.entries(history?.usage ?? {})) {
    if (device === "laptop") continue;
    for (const day of Object.values(days)) for (const id of Object.keys(day.apps ?? {})) if (history.usageNames[id]) ids.add(id);
  }
  return [...ids].map((id) => ({ id, name: history?.usageNames?.[id] ?? id })).sort((a, b) => a.name.localeCompare(b.name));
}

/** The mode the form is about: the block's own, or the one picked for a new block. */
function formMode() {
  const d = form.data;
  if (reshapes()) return d.checklist || d.timer || d.appTime ? "HABIT" : d.limitOn ? "ALLOWANCE" : "SCHEDULE";
  if (form.blockId || form.replaces || form.copies) return d.mode;
  return d.kind === "TIME" ? d.setTime : d.kind;
}

/** The block the form is about, as it stands; what several become (I64), or a copy, stands nowhere yet. Undefined for a new one. */
const formBlock = () => (form.replaces || form.copies ? form.block : state?.blocks.find((x) => x.id === form.blockId));

/** The form's page: built once, then only what the daemon changes (its tasks, its rules in words) moves. */
function formView(b) {
  if (!formNode) formNode = buildForm(b);
  formNode.querySelector(".form-notice").replaceChildren(noticeView() ?? "");
  const howNote = formNode.querySelector(".form-how");
  if (howNote && b && howNote.textContent !== (how(b) ?? "")) howNote.textContent = how(b) ?? "";
  const list = formNode.querySelector(".form-items");
  if (list && b) {
    const key = JSON.stringify(b.items);
    if (list.dataset.key !== key) {
      list.dataset.key = key;
      list.replaceChildren(...itemRows(b));
    }
  }
  return formNode;
}

function rebuildForm() {
  if (!form) return;
  const old = formNode;
  // Its lists can come while a name is being typed: the new page's same field goes on from there.
  const typed = 'textarea, input:not([type="checkbox"])';
  const at = old ? [...old.querySelectorAll(typed)].indexOf(document.activeElement) : -1;
  const was = at >= 0 ? document.activeElement : null;
  formNode = null;
  if (old?.isConnected) old.replaceWith(formView(formBlock()));
  else render();
  const now = was && formNode?.querySelectorAll(typed)[at];
  if (!now || now.placeholder !== was.placeholder || now.type !== was.type) return;
  now.focus({ preventScroll: true });
  try {
    now.setSelectionRange(was.selectionStart, was.selectionEnd);
  } catch {} // a number has no selection
}

function buildForm(b) {
  const d = form.data;
  const isNew = !form.blockId && !form.replaces && !form.copies;
  const mode = formMode();
  const errorBox = h("div", { class: "error" }, form.error);
  const number = (key, attrs = {}) => h("input", { type: "number", min: 1, step: 1, value: d[key], oninput: (e) => (d[key] = Number(e.target.value)), ...attrs });
  const field = (label, input) => h("label", { class: "field" }, h("span", {}, label), input);
  const check = (key, label) => h("label", { class: "check" }, h("span", {}, label), h("input", { type: "checkbox", class: "switch", checked: d[key], onchange: (e) => { d[key] = e.target.checked; rebuildForm(); } }));
  // A way to unlock it, or its limit: turning one changes the block's kind, and where its hours go.
  const rule = (key, label, cls = "pick") => {
    const box = h("input", { type: "checkbox", class: cls, "data-key": `rule:${key}`, checked: d[key], onchange: (e) => { setRule(key, e.target.checked); rebuildForm(); } });
    return h("label", { class: "check" }, cls === "pick" ? [box, label] : [h("span", {}, label), box]);
  };
  const seg = (key, options) => h("div", { class: "seg" }, options.map(([value, label]) =>
    h("button", { type: "button", class: d[key] === value ? "on" : "", onclick: () => { d[key] = value; rebuildForm(); } }, label)));
  const group = (title, ...children) => [title && h("h3", { class: "section" }, title), h("div", { class: "group" }, children)];
  // What most blocks don't use, behind one row; open from the start on a block that does.
  const more = (key, rows) => (d[key] ? rows() : h("button", { class: "more", type: "button", "data-key": key, onclick: () => { d[key] = true; rebuildForm(); } }, h("span", {}, "More"), icon("chevronDown")));

  // A list of the phone's apps to tick, those in [picked].
  const phoneRows = (picked, changed = () => {}) => {
    const q = form.filter.toLowerCase();
    const all = phoneAppList(picked, historyData);
    if (!all.length) return [h("div", { class: "note" }, historyData ? "None yet" : "Loading your apps…")];
    return all.filter((a) => picked.has(a.id) || !q || a.name.toLowerCase().includes(q)).map((a) => h("label", {},
      h("input", { type: "checkbox", checked: picked.has(a.id), onchange: (e) => { e.target.checked ? picked.add(a.id) : picked.delete(a.id); changed(); } }), a.name));
  };

  // What to block
  const list = h("div", { class: "applist" });
  const drawList = () => {
    if (d.appsOf === "PHONE") return list.replaceChildren(...phoneRows(form.phone, () => drawCaps()));
    const q = form.filter.toLowerCase();
    const shown = (apps ?? []).filter((a) => form.apps.has(a.id) || !q || a.name.toLowerCase().includes(q) || a.id.toLowerCase().includes(q));
    const missing = [...form.apps].filter((id) => !(apps ?? []).some((a) => a.id === id));
    list.replaceChildren(...(apps ? [] : [h("div", { class: "note" }, "Loading your apps…")]),
      ...[...missing.map((id) => ({ id, name: id })), ...shown].slice(0, 200).map((a) =>
        h("label", {},
          h("input", { type: "checkbox", checked: form.apps.has(a.id), onchange: (e) => { e.target.checked ? form.apps.add(a.id) : form.apps.delete(a.id); drawCaps(); } }),
          a.name, h("small", {}, a.id))));
  };
  drawList();
  const everythingCheck = h("label", { class: "check" }, h("span", {}, "Everything except a list"),
    h("input", { type: "checkbox", class: "switch", checked: !!d.everything, onchange: (e) => { d.everything = e.target.checked; rebuildForm(); } }));
  const targetsGroup = group("What to block",
    everythingCheck,
    !d.everything && seg("appsOf", [["PHONE", `Phone apps${form.phone.size ? ` · ${form.phone.size}` : ""}`], ["LAPTOP", `Laptop apps${form.apps.size ? ` · ${form.apps.size}` : ""}`]]),
    !d.everything && h("input", { type: "search", placeholder: "Find an app", value: form.filter, oninput: (e) => { form.filter = e.target.value; drawList(); } }),
    !d.everything && list,
    !d.everything && d.appsOf === "PHONE" && h("div", { class: "checks" }, [...new Set([...Object.keys(KINDS), ...d.kinds])].map((id) => h("label", { class: "check" },
      h("input", { type: "checkbox", class: "pick", checked: d.kinds.has(id), onchange: (e) => (e.target.checked ? d.kinds.add(id) : d.kinds.delete(id)) }), `All ${(KINDS[id] ?? id).toLowerCase()}`))),
    !d.everything && field("Websites", h("textarea", { value: form.sitesText, placeholder: "youtube.com\nreddit.com", oninput: (e) => (form.sitesText = e.target.value), onchange: () => drawCaps() })),
    field(d.everything ? "Except these sites" : "Leave these alone", h("textarea", { class: "short", value: form.exceptText, placeholder: "music.youtube.com", oninput: (e) => (form.exceptText = e.target.value) })),
    field("Blocks on", seg("devices", [["BOTH", "Both"], ["PHONE", "Phone"], ["LAPTOP", "Laptop"]])));

  // Days and times, for a schedule or a block's blocked hours.
  const dayPick = (w, changed) => h("div", { class: "daypick" }, DAYS.map((name, i) => h("label", {},
    h("input", {
      type: "checkbox", checked: w.days.includes(i + 1),
      onchange: (e) => { w.days = e.target.checked ? [...new Set([...w.days, i + 1])].sort() : w.days.filter((x) => x !== i + 1); changed(); },
    }), name)));
  // A browser's own time field follows its language and can show am/pm, so this one is plain text.
  // Until the text is a whole time the last good one stands, and leaving the field shows it again.
  const timeInput = (w, key, changed) => h("input", {
    type: "text", class: "clock", maxlength: 5, placeholder: "22:00", value: hhmm(w[key]),
    oninput: (e) => { const m = minutesOf(e.target.value); if (m != null) { w[key] = m; changed(); } },
    onblur: (e) => (e.target.value = hhmm(w[key])),
  });
  const times = (w, changed) => h("div", { class: "row" }, field("From", timeInput(w, "startMin", changed)), field("Until", timeInput(w, "endMin", changed)));
  const timesEditor = (sched, allDay = false, changed = () => {}) => [
    dayPick(sched, changed),
    !allDay && times(sched, changed),
    sched.moreWindows.map((w, i) => h("div", { class: "window" },
      dayPick(w, changed),
      times(w, changed),
      h("button", { class: "btn ghost", type: "button", onclick: () => { sched.moreWindows.splice(i, 1); rebuildForm(); } }, icon("delete"), "Remove"))),
    h("button", { class: "btn outline", type: "button", onclick: () => { sched.moreWindows.push({ days: [1, 2, 3, 4, 5, 6, 7], startMin: 1080, endMin: 1320 }); rebuildForm(); } }, icon("add"), "More times"),
  ];

  // I65: a day's own minutes; an empty one has the everyday ones.
  const byDayFields = () => h("div", { class: "daymin" }, DAYS.map((name, i) => h("label", { class: "field" }, h("span", {}, name),
    h("input", {
      type: "number", min: 1, step: 1, value: d.byDay[i + 1] ?? "", placeholder: String(d.allowanceMin),
      oninput: (e) => { const m = Number(e.target.value); if (m > 0) d.byDay[i + 1] = m; else delete d.byDay[i + 1]; },
    }))));
  // I64: minutes of their own for some of what's picked above. Drawn again when that changes.
  const capsBox = h("div", { class: "caps" });
  const drawCaps = () => {
    const picked = d.everything ? [] : [
      ...[...form.apps].map((id) => `desk:${id}`),
      ...form.sitesText.split(/[\s,]+/).filter(Boolean).map((x) => `site:${x}`),
      ...[...form.phone].map((p) => `app:${p}`),
    ];
    capsBox.replaceChildren(
      ...d.caps.map((c, i) => h("div", { class: "cap" },
        h("div", { class: "row" },
          field("Minutes a day", h("input", { type: "number", min: 1, step: 1, value: c.min, oninput: (e) => (c.min = Number(e.target.value)) })),
          h("button", { class: "btn ghost", type: "button", onclick: () => { d.caps.splice(i, 1); drawCaps(); } }, icon("delete"), "Remove")),
        h("div", { class: "checks" }, picked.map((key) => h("label", { class: "check" },
          h("input", { type: "checkbox", class: "pick", checked: c.targets.has(key), onchange: (e) => (e.target.checked ? c.targets.add(key) : c.targets.delete(key)) }),
          logo(key, 24), targetName(key)))))),
      h("button", { class: "btn outline", type: "button", onclick: () => { d.caps.push({ min: 15, targets: new Set() }); drawCaps(); } }, icon("add"), "Another limit"));
  };
  drawCaps();
  const moreLimits = () => [
    d.dailyOn && check("byDayOn", "By weekday"),
    d.dailyOn && d.byDayOn && byDayFields(),
    d.dailyOn && check("stepOn", "Less each week"),
    d.dailyOn && d.stepOn && h("div", { class: "row" }, field("Minutes less a week", number("stepBy")), field("Down to", number("stepTo"))),
    d.dailyOn && !d.perDevice && check("carryHalf", "Carry half of the rest over"),
    h("label", { class: "check" }, h("span", {}, "Minutes for one app or site"), h("input", {
      type: "checkbox", class: "switch", checked: d.capsOn,
      onchange: (e) => { d.capsOn = e.target.checked; if (d.capsOn && !d.caps.length) d.caps.push({ min: 15, targets: new Set() }); rebuildForm(); },
    })),
    d.capsOn && capsBox,
  ];

  // The limit and blocked hours go on a habit block too (I44).
  const limitFields = () => [
    check("dailyOn", "A limit a day"),
    d.dailyOn && field("Minutes a day", number("allowanceMin")),
    check("rowOn", "At most so long in a row"),
    d.rowOn && h("div", { class: "row" }, field("Minutes in a row", number("rowMin")), field("Then a break of (minutes)", number("rowBreakMin"))),
    check("opensOn", "At most so many opens a day"),
    d.opensOn && field("Opens a day", number("opensPerDay")),
    check("openWaitOn", "A pause before it opens"),
    d.openWaitOn && field("Seconds (websites)", number("openWaitS")),
    field("Phone and laptop", seg("perDevice", [[false, "Share one limit"], [true, "Each has its own"]])),
    more("moreLimit", moreLimits),
  ];
  const limitSet = mode === "ALLOWANCE" && !reshapes() ? group("Daily limit", limitFields())
    : (mode === "HABIT" || reshapes()) && group("Daily limit",
      rule("limitOn", mode === "HABIT" ? "Limit it too" : "Limit it", "switch"),
      d.limitOn && limitFields(),
      mode === "HABIT" && d.limitOn && (d.dailyOn || d.opensOn) && field("What comes first", seg("habitFirst", [[false, "Limit first"], [true, "Habit first"]])));
  const hoursSet = (mode === "HABIT" || mode === "ALLOWANCE") && group("Blocked hours",
    check("hoursOn", "Block it outright at set times"),
    d.hoursOn && check("hoursAllDay", "All day on these days"),
    d.hoursOn && timesEditor(d.hours, d.hoursAllDay));
  const rulesSet = (mode === "HABIT" || mode === "ALLOWANCE") && !form.replaces && !form.copies && group("When the rules count",
    check("rulesOn", "Only at some times"),
    d.rulesOn && check("allDay", "All day on these days"),
    d.rulesOn && timesEditor(d, d.allDay));
  const hasHours = mode === "SCHEDULE" || (hoursSet && d.hoursOn);
  // Lock hours that are on now lock it as soon as it's saved, and only an emergency unlock ends that.
  const locksNote = h("div", { class: "note" });
  form.lockHoursWere ??= lockHoursOf(d);
  const drawLocks = () => {
    const until = lockHoursOf(d) !== form.lockHoursWere && d.lockOn && locksUntil(d.lock, d.lockAllDay, new Date(Date.now() + clockOffset));
    locksNote.hidden = !until;
    locksNote.textContent = until ? `Locks now, until ${until}` : "";
  };
  drawLocks();
  const limited = mode === "ALLOWANCE" || (mode === "HABIT" && d.limitOn);
  const earnSet = group(null, more("moreEarn", () => [
    field("Free channels", h("textarea", { class: "short", value: d.freeChannelsText, placeholder: "@handle or UC…", oninput: (e) => (d.freeChannelsText = e.target.value) })),
    limited && check("finishVideoOn", "Finish the video"),
    limited && d.finishVideoOn && field("Minutes left to finish", number("finishVideoMin")),
    mode !== "LOCKDOWN" && check("followFocus", "Focus events"),
    mode !== "LOCKDOWN" && check("followBed", "Bedtime"),
    mode === "HABIT" && check("bank", "Save for the weekend"),
  ]));
  const restSet = group(null, more("moreRest", () => [
    hasHours && check("windDownOn", "Wind down first"),
    hasHours && d.windDownOn && field("Minutes in the first hour", number("windDownMin")),
    check("watch", "Only watch"),
    check("lockOn", "Lock hours"),
    d.lockOn && check("lockAllDay", "All day on these days"),
    d.lockOn && timesEditor(d.lock, d.lockAllDay, drawLocks),
    d.lockOn && locksNote,
  ]));

  // How it unlocks
  let rules;
  const ways = () => h("div", { class: "checks" }, rule("checklist", "Do tasks"), rule("appTime", "Time in phone apps"), rule("timer", "Wait on a timer"));
  if (mode === "HABIT") {
    const ours = isNew || reshapes();
    const hasTasks = ours ? d.checklist : b.trigger !== "TIMER";
    const hasTimer = ours ? d.timer || d.appTime : b.trigger !== "CHECKLIST";
    // Tasks it has are changed one by one; the first ones come with the form.
    const firstTasks = hasTasks && (isNew || (reshapes() && !(b.mode === "HABIT" && b.trigger !== "TIMER")));
    const linkList = !firstTasks ? null : Array.isArray(habits)
      ? h("div", { class: "applist short" }, habits.length ? habits.map((x) => {
        const on = d.linked.has(x.uuid);
        const link = on && d.linked.get(x.uuid);
        return h("div", { class: "link-habit" },
          h("label", {},
            h("input", { type: "checkbox", checked: on, onchange: (e) => { e.target.checked ? d.linked.set(x.uuid, { uuid: x.uuid, name: x.name, yesterday: false, unitAmount: 0 }) : d.linked.delete(x.uuid); rebuildForm(); } }),
            h("img", { class: "favicon", src: "/xrnloop.svg", alt: "" }),
            x.name),
          on && h("small", {}, h("label", { class: "check inline" }, h("input", { type: "checkbox", class: "pick", checked: link.yesterday, onchange: (e) => (link.yesterday = e.target.checked) }), "yesterday's tick")),
          // I73: an amount habit may ask for its own amount per unlock.
          on && x.numerical && h("label", { class: "inline unit" }, "Every",
            h("input", { type: "number", class: "short", min: 0, step: 1, value: link.unitAmount > 0 ? link.unitAmount / 1000 : "", placeholder: x.unlockUnit > 0 ? String(x.unlockUnit / 1000) : "0",
              oninput: (e) => { const n = Number(e.target.value); link.unitAmount = Number.isFinite(n) && n > 0 ? Math.round(n * 1000) : 0; } })));
      }) : h("div", { class: "note" }, "No habits yet"))
      : h("div", { class: "note" }, habits?.error ?? (state?.syncConfigured ? "Loading…" : "Needs sync"));
    rules = group("How it unlocks",
      ours
        ? ways()
        : h("div", { class: "note form-how" }, how(b) ?? ""),
      hasTasks && hasTimer && field("Needs", seg("combineOr", [[false, "Both"], [true, "Either one"]])),
      hasTimer && field(d.appTime ? "Minutes in them" : "Timer (minutes)", number("timerMin")),
      ours && d.appTime && h("div", { class: "field" }, h("span", {}, "Apps that count"), h("div", { class: "applist short" }, phoneRows(d.timerApps))),
      firstTasks && field("Tasks", h("textarea", { value: d.itemsText, placeholder: "One per line", oninput: (e) => (d.itemsText = e.target.value) })),
      firstTasks && h("div", { class: "field" }, h("span", {}, "Habits that unlock it"), linkList),
      !firstTasks && hasTasks && h("div", { class: "field" }, h("span", {}, "Tasks"), h("div", { class: "form-items" }),
        form.blockId && h("div", { class: "row" },
          h("input", { type: "text", class: "new-task", placeholder: "A new task", value: d.newTask, oninput: (e) => (d.newTask = e.target.value), onkeydown: (e) => e.key === "Enter" && addTask() }),
          h("button", { class: "btn", type: "button", onclick: addTask }, icon("add"), "Add")),
        form.blockId && Array.isArray(habits) && habits.length > 0 && h("div", { class: "row" },
          h("select", { id: "link-pick" }, habits.filter((x) => !b.items.some((i) => i.habit?.id === x.uuid)).map((x) => h("option", { value: x.uuid }, x.name))),
          h("button", {
            class: "btn", type: "button",
            onclick: () => {
              const chosen = formNode.querySelector("#link-pick");
              const x = habits.find((y) => y.uuid === chosen?.value);
              if (x) itemOp({ op: "link", habit: { uuid: x.uuid, name: x.name } });
            },
          }, h("img", { class: "favicon", src: "/xrnloop.svg", alt: "" }), "Link habit"))),
      field(`Block again after (minutes, up to ${min(state.dailyCapMs)} a day)`, number("unlockMin", { max: min(state.dailyCapMs) })),
      field("Counted as", seg("selfPaced", [[false, "Timer"], [true, "Self paced"]])));
  } else if (mode === "SCHEDULE") {
    rules = group("When it blocks", d.wholeDays && check("allDay", "All day on these days"), timesEditor(d, d.allDay));
  } else if (mode === "LOCKDOWN") {
    rules = group("Lockdown", field("Minutes", number("lockdownMin")));
  }

  const waysSet = reshapes() && mode !== "HABIT" && group("How it unlocks", ways());

  const leave = () => { if (leaveForm()) closeForm(); };
  // An error is about what was sent: it goes as soon as something changes.
  return h("div", { class: "subpage", "data-block": form.blockId ?? "" },
    h("div", { class: "form-notice" }),
    h("div", { class: "page-title" },
      h("button", { class: "round", type: "button", title: "Back", "aria-label": "Back", onclick: leave }, icon("back")),
      h("h2", {}, isNew || form.copies ? "New block" : form.replaces ? "Combine" : "Edit block"),
      h("button", { class: "btn primary", type: "button", onclick: submitForm }, isNew || form.copies ? "Create" : "Save")),
    h("div", { class: "editor form", oninput: () => form.error && showFormError(""), onchange: () => form.error && showFormError("") },
      h("div", { class: "group" },
        field("Name", h("input", { type: "text", value: d.name, placeholder: "Games, Social, …", oninput: (e) => (d.name = e.target.value) })),
        isNew && field("Kind", seg("kind", [["HABIT", "Habit"], ["ALLOWANCE", "Daily limit"], ["TIME", "Set time"]])),
        isNew && d.kind === "TIME" && seg("setTime", [["SCHEDULE", "On a schedule"], ["LOCKDOWN", "For a while, from now"]])),
      targetsGroup,
      waysSet,
      rules,
      limitSet,
      hoursSet,
      rulesSet,
      earnSet,
      restSet,
      errorBox,
      h("div", { class: "form-foot" },
        h("button", { class: "btn primary big", type: "button", onclick: submitForm }, isNew || form.copies ? "Create block" : "Save"),
        h("button", { class: "btn ghost", type: "button", onclick: leave }, "Cancel"),
        form.blockId && h("span", { class: "spacer" }),
        form.blockId && h("button", { class: "btn ghost", type: "button", "data-key": "copy", onclick: () => copyBlock(b) }, "Copy"),
        form.blockId && h("button", { class: "btn danger", type: "button", onclick: () => deleteBlock(b) }, icon("delete"), "Delete block"))));
}

function itemRows(b) {
  if (!b.items.length) return [h("div", { class: "note" }, "No tasks yet")];
  return b.items.map((i) => h("div", { class: "row item" },
    h("span", {}, i.text, i.habit && h("small", {}, i.habit.yesterday ? " · habit, yesterday's tick" : " · habit"), i.tag && h("small", {}, " · NFC tag")),
    form.blockId && h("button", { class: "btn ghost", type: "button", onclick: () => itemOp({ op: "remove", itemId: i.id }, `Removing “${i.text}”`) }, "Remove")));
}

function showFormError(text) {
  form.error = text;
  const box = formNode?.querySelector(".error");
  box?.replaceChildren(text);
  if (text) box?.scrollIntoView({ block: "center" }); // Save is at the top too, a page away from it
}

async function submitForm() {
  const d = form.data;
  if (formMode() === "HABIT" && d.appTime && !d.timerApps.size) return showFormError("Pick the apps that count");
  const result = await post("/api/block", {
    id: form.blockId,
    replaces: form.replaces ?? [],
    copies: form.copies ?? null,
    name: d.name,
    mode: formMode(),
    shape: reshapes(),
    phoneApps: [...form.phone],
    kinds: [...d.kinds],
    timerApps: d.appTime ? [...d.timerApps] : [],
    rulesOn: form.replaces || form.copies ? null : d.rulesOn,
    desktopApps: d.everything ? [] : [...form.apps],
    sites: d.everything ? [] : form.sitesText.split(/[\s,]+/).filter(Boolean),
    exceptSites: form.exceptText.split(/[\s,]+/).filter(Boolean),
    everything: !!d.everything,
    freeChannels: (d.freeChannelsText ?? "").split(/[\s,]+/).filter(Boolean),
    finishVideoMin: d.finishVideoOn ? d.finishVideoMin : 0,
    followFocus: !!d.followFocus,
    followBed: !!d.followBed,
    bank: !!d.bank,
    checklist: d.checklist,
    timer: d.timer || d.appTime,
    combineOr: d.combineOr,
    timerMin: d.timerMin,
    unlockMin: d.unlockMin,
    selfPaced: d.selfPaced,
    devices: d.devices,
    items: (d.itemsText ?? "").split("\n"),
    linked: [...(d.linked?.values() ?? [])],
    dailyOn: d.dailyOn,
    allowanceMin: d.allowanceMin,
    rowMin: d.rowOn ? d.rowMin : 0,
    rowBreakMin: d.rowBreakMin,
    opensPerDay: d.opensOn ? d.opensPerDay : 0,
    openWaitS: d.openWaitOn ? d.openWaitS : 0,
    perDevice: d.perDevice,
    lockdownMin: d.lockdownMin,
    days: d.days,
    startMin: d.startMin,
    endMin: d.endMin,
    allDay: d.allDay,
    moreWindows: d.moreWindows,
    limitOn: d.limitOn,
    habitFirst: d.habitFirst,
    hoursOn: d.hoursOn,
    hoursAllDay: d.hoursAllDay,
    hoursDays: d.hours.days,
    hoursStartMin: d.hours.startMin,
    hoursEndMin: d.hours.endMin,
    hoursMore: d.hours.moreWindows,
    byDay: d.byDayOn ? d.byDay : {},
    stepTo: d.stepOn ? d.stepTo : 0,
    stepBy: d.stepOn ? d.stepBy : 0,
    carryHalf: d.carryHalf,
    caps: d.capsOn ? d.caps.map((c) => ({ min: c.min, targets: [...c.targets] })) : [],
    windDownMin: d.windDownOn ? d.windDownMin : 0,
    watch: d.watch,
    lockOn: d.lockOn,
    lockAllDay: d.lockAllDay,
    lockDays: d.lock.days,
    lockStartMin: d.lock.startMin,
    lockEndMin: d.lock.endMin,
    lockMore: d.lock.moreWindows,
  });
  if (result.error) showFormError(result.error);
  else if (result.token) startGuard(result.token, result.waitMs, result.label ?? `Saving ${d.name}`);
  else {
    closeForm();
    refresh();
  }
}

async function addTask() {
  const text = form.data.newTask.trim();
  if (!text) return;
  form.data.newTask = "";
  formNode.querySelector("input.new-task").value = "";
  await itemOp({ op: "add", text });
}

async function itemOp(body, label = "") {
  const result = await post("/api/item", { blockId: form.blockId, ...body });
  if (result.error) showFormError(result.error);
  else if (result.token) startGuard(result.token, result.waitMs, label, false);
  else showFormError("");
  refresh();
}

async function deleteBlock(b) {
  if (!confirm(`Delete "${b.name}"? It goes on the phone too.`)) return;
  const result = await post("/api/block/delete", { blockId: b.id });
  if (result.error) showFormError(result.error);
  else if (result.token) startGuard(result.token, result.waitMs, `Deleting ${b.name}`);
  else {
    closeForm();
    refresh();
  }
}

// ---- Insights ------------------------------------------------------------------------------

let insights = loadInsightsView();
let historyData = null; // what /api/history answered, shared events merged
let historyAt = 0;
let historyLoading = false;
let insightsNode = null;
let insightsDrawn = null; // the data the node was last drawn from

function loadInsightsView() {
  const fallback = { range: "week", device: "all", block: null, historyDays: 7, openDays: {}, topAll: false };
  try {
    const kept = JSON.parse(localStorage.getItem(INSIGHTS_KEY) ?? "{}");
    return { ...fallback, range: kept.range ?? fallback.range, device: kept.device ?? fallback.device };
  } catch {
    return fallback;
  }
}

function setInsights(change) {
  insights = { ...insights, ...change };
  try {
    localStorage.setItem(INSIGHTS_KEY, JSON.stringify({ range: insights.range, device: insights.device }));
  } catch {
    /* a private window: this visit only */
  }
  drawInsights(true);
}

async function loadHistory() {
  if (historyLoading) return;
  historyLoading = true;
  try {
    const res = await fetch("/api/history", { cache: "no-store" });
    const raw = await res.json();
    historyData = {
      events: mergeShared(raw.events, raw.emergencies),
      // Each block's icons as its card has them: the history names its apps, not which device's.
      blocks: normalizeBlocks((raw.blocks ?? []).map((b) => {
        const card = state?.blocks.find((x) => x.id === b.id);
        return card ? { ...b, logos: logosOf(card) } : b;
      })),
      limits: raw.limits ?? {},
      usage: raw.usage ?? null,
      usageNames: raw.usageNames ?? {},
      suggestions: raw.suggestions ?? [],
      now: raw.now,
      zone: raw.zone,
      reached: raw.synced ? raw.reached : null,
    };
  } catch {
    /* the next minute tries again */
  } finally {
    historyAt = Date.now();
    historyLoading = false;
  }
  // The Blocks tab asks for it too (each block's day): it draws its own on the next second.
  if (tab === "insights") drawInsights(false);
}

/** What has no rule and takes a good part of the day (Suggested.kt): a limit's form for it, filled in, or not again. */
function suggestionsCard() {
  const list = historyData.suggestions;
  if (!list?.length) return null;
  const dismiss = async (target) => {
    await post("/api/suggestion/dismiss", { target });
    historyData.suggestions = historyData.suggestions.filter((x) => x.target !== target);
    drawInsights(true);
  };
  const open = (x) => openForm(null, x.target.startsWith("desk:") ? { app: x.target.slice(5), minutes: x.minutes } : { site: x.target.slice(5), minutes: x.minutes });
  return h("section", { class: "card suggested" }, h("div", { class: "card-head" }, h("h3", { class: "section" }, "Suggested limits")),
    list.map((x) => row({
      ic: logo(x.target, 30), tone: "plain", label: x.name, note: x.mostMs ? `${duration(x.mostMs)} in one day` : `${duration(x.averageMs)} a day`,
      action: [
        h("button", { class: "btn outline act", type: "button", "data-key": `suggest:${x.target}`, onclick: () => open(x) }, `${x.minutes} min`),
        ract(`dismiss:${x.target}`, "close", "Dismiss", () => dismiss(x.target)),
      ],
    })));
}

function drawInsights(force) {
  if (!insightsNode) insightsNode = h("div", { class: "insights" });
  if (!historyData) {
    if (!insightsNode.firstChild) insightsNode.replaceChildren(h("p", { class: "boot" }, "Loading…"));
    return insightsNode;
  }
  if (!force && insightsDrawn === historyData) return insightsNode;
  insightsDrawn = historyData;
  renderInsights(insightsNode, historyData, insights, {
    setRange: (range) => setInsights({ range, historyDays: 7, topAll: false, screenAll: false }),
    setDevice: (device) => setInsights({ device }),
    pickBlock: (block) => { setInsights({ block, historyDays: 7, topAll: false }); window.scrollTo({ top: 0, behavior: "smooth" }); },
    more: () => setInsights({ historyDays: insights.historyDays + 7 }),
    moreTop: () => setInsights({ topAll: true }),
    moreScreen: () => setInsights({ screenAll: true }),
    toggleDay: (day, open) => setInsights({ openDays: { ...insights.openDays, [day]: open } }),
  });
  const suggested = suggestionsCard();
  if (suggested) insightsNode.insertBefore(suggested, insightsNode.querySelector(":scope > .card.history")); // above the long list, as on the phone
  if (historyData.reached === false) {
    insightsNode.querySelector(".ins-controls")?.append(h("span", { class: "offline", title: "This laptop's history only" }, icon("cloudOff"), "Phone not reached"));
  }
  return insightsNode;
}

function insightsView() {
  if (!historyLoading && Date.now() - historyAt > 60_000) loadHistory();
  return drawInsights(false);
}

// ---- Settings ------------------------------------------------------------------------------

let settingsPage = null; // { node, sync, prefs, status, bar }: kept, so a field being typed in stays
let settingsForm = null; // the buying-minutes fields as edited, until saved
let settingsDirty = false;
let prefsKey = "";
let settingsError = "";

function settingsView() {
  if (!settingsPage) {
    settingsPage = { sync: h("div"), prefs: h("div"), status: h("div"), bar: h("div") };
    settingsPage.node = h("div", { class: "settings" },
      settingsPage.sync,
      h("h3", { class: "section" }, "Buying minutes"),
      settingsPage.prefs,
      h("h3", { class: "section" }, "This laptop"),
      settingsPage.status,
      settingsPage.bar,
      h("div", { class: "foot-mark" }, h("img", { src: "/icon.svg", alt: "xrnrule" })));
  }
  const st = state.settings;
  const key = JSON.stringify(st);
  if (!settingsDirty && prefsKey !== key) {
    settingsForm = { phrase: st.phrase, waitSec: Math.round(st.waitMs / 1000), grantMin: min(st.grantMs), perDay: st.perDay, showClock: st.showClock, blockOtherBrowsers: st.blockOtherBrowsers, loosenNextDay: st.loosenNextDay };
    settingsPage.prefs.replaceChildren(...buildPrefs(st.pending));
    prefsKey = key;
  }
  const sync = state.syncOff ? ["off", "cloudOff", state.syncOff]
    : !state.syncConfigured ? ["idle", "cloudOff", "Not set up"]
    : state.sync?.ok === false ? ["off", "cloudOff", state.sync.message]
      : ["", "cloud", state.lastContactWall ? `Synced · ${time.format(state.lastContactWall)}` : "Synced"];
  settingsPage.sync.replaceChildren(h("section", { class: `card sync-card ${sync[0]}` }, icon(sync[1]),
    h("div", { class: "stitle" }, h("b", {}, "Home server"), h("small", {}, sync[2]))));
  const theme = savedTheme(THEME_KEY);
  const ext = state.extensionRefused ? ["bad", "Not paired"]
    : state.extensionMissing ? ["bad", "Off in this browser"]
    : state.extensionLatest ? ["bad", `${state.extensionVersion} · ${state.extensionLatest} is out`]
      : state.extensionNoIncognito ? ["bad", "Not in private windows"]
        : ["", state.extensionVersion ?? "–"];
  const windows = state.kwinSeenAgoMs == null ? ["bad", "Not watched"] : ["", state.windowSystem === "hyprland" ? "Hyprland" : "KWin"];
  const row = (lead, title, small, trailing = null, cls = "") => h("div", { class: "srow" }, lead,
    h("div", { class: "stitle" }, h("span", {}, title), small != null && h("small", { class: cls }, small)), trailing);
  settingsPage.status.replaceChildren(h("div", { class: "group-card" },
    row(icon("sun"), "Appearance", null, h("div", { class: "seg" }, [["auto", "Auto"], ["light", "Light"], ["dark", "Dark"]].map(([v, label]) =>
      h("button", { type: "button", class: theme === v ? "on" : "", "data-key": `theme:${v}`, onclick: () => { saveTheme(THEME_KEY, v); render(); } }, label)))),
    row(icon("desktop"), "Windows", windows[1], null, windows[0]),
    row(icon("extension"), "Browser extension", ext[1], null, ext[0]),
    // I56: the laptop takes the extension's calls only once paired. Pair opens the default browser.
    row(icon("lock"), "Pairing", state.extensionPaired ? `Paired · ${state.extensionPaired}` : "Not paired",
      h("div", { class: "seg" },
        h("button", { type: "button", "data-key": "pair", onclick: pairBrowser }, "Pair"),
        state.extensionPaired > 0 && h("button", { type: "button", "data-key": "unpair", onclick: unpairBrowsers }, "Unpair")),
      state.extensionPaired || state.pairingGrace ? "" : "bad"),
    state.habitsUrl && h("a", { class: "srow", href: state.habitsUrl, target: "_blank" }, h("span", { class: "lead" }, h("img", { src: "/xrnloop.svg", alt: "" })),
      h("div", { class: "stitle" }, h("span", {}, "xrnloop"), h("small", { class: state.loop?.ok === false ? "bad" : "" }, state.loop?.ok === false ? state.loop.message : "Synced")), icon("openNew")),
    row(icon("lockOpen"), "Unlock time a day", null, h("span", { class: "val num" }, `${min(state.dailyCapMs)} min`)),
    h("div", { class: "srow", title: state.build ?? null }, icon("desktop"), h("div", { class: "stitle" }, h("span", {}, "Version"), h("small", {}, state.version ?? "–")))));
  settingsPage.bar.replaceChildren(settingsDirty ? h("div", { class: "savebar" },
    h("span", { class: "error" }, settingsError),
    h("button", { class: "btn ghost", type: "button", onclick: () => { settingsDirty = false; settingsError = ""; prefsKey = ""; render(); } }, "Cancel"),
    h("button", { class: "btn primary", type: "button", onclick: saveSettings }, "Save")) : "");
  return settingsPage.node;
}

/** The settings you edit, built once; a change shows the Save bar. */
function buildPrefs(pending) {
  const f = settingsForm;
  const dirty = () => {
    if (!settingsDirty) {
      settingsDirty = true;
      render();
    }
  };
  const num = (key, attrs = {}) => h("input", { type: "number", min: 0, step: 1, value: f[key], oninput: (e) => { f[key] = Number(e.target.value); dirty(); }, ...attrs });
  const sw = (key) => h("input", { type: "checkbox", class: "switch", checked: f[key], onchange: (e) => { f[key] = e.target.checked; dirty(); } });
  const row = (ic, title, ...trailing) => h("label", { class: "srow" }, icon(ic), h("div", { class: "stitle" }, h("span", {}, title)), trailing);
  return [h("div", { class: "group-card" },
    row("edit", "Sentence", h("input", { type: "text", value: f.phrase, oninput: (e) => { f.phrase = e.target.value; dirty(); } })),
    row("timer", "Wait", num("waitSec"), h("span", { class: "unit" }, "s")),
    row("moreTime", "Minutes", num("grantMin", { min: 1 }), h("span", { class: "unit" }, "min")),
    row("calendar", "Times a day per block", num("perDay"), h("span", { class: "unit" })),
    row("timer", "Corner clock on limited sites", sw("showClock")),
    row("globe", "Close other browsers", sw("blockOtherBrowsers"))),
  // I61: the switch, and the settings that wait for the morning.
  h("h3", { class: "section" }, "Making a block easier"),
  h("div", { class: "group-card" },
    row("sun", "From the next morning", sw("loosenNextDay")),
    pending && pendingLine(`Changes ${pending}`, "keep:settings", () => keepAsItIs(null), "Keep as they are"))];
}

/** I56: the key goes to the default browser, opened by the laptop; the extension there takes it. */
async function pairBrowser() {
  const result = await post("/api/pair", {});
  message = result.error ?? "Opened in your browser";
  render();
}

async function unpairBrowsers() {
  await post("/api/pair/forget", {});
  refresh();
}

async function saveSettings() {
  const result = await post("/api/settings", settingsForm);
  if (result.error) {
    settingsError = result.error;
    render();
    return;
  }
  settingsDirty = false;
  settingsError = "";
  prefsKey = "";
  if (result.token) startGuard(result.token, result.waitMs, "Saving the settings");
  refresh();
}

// ---- the page ------------------------------------------------------------------------------

function alerts() {
  const out = [];
  if (failed) out.push(["The laptop app isn't answering", "Is xrnrule-desktop running? systemctl --user status xrnrule-desktop"]);
  if (!state) return out;
  if (state.kwinSeenAgoMs == null) {
    if (state.windowSystem === "hyprland") out.push(["Desktop apps aren't being watched", "Hyprland's sockets haven't answered. Is HYPRLAND_INSTANCE_SIGNATURE in the service's environment? systemctl --user show-environment"]);
    else out.push(["Desktop apps aren't being watched", "Run desktop/install.sh again"]);
  }
  if (state.extensionRefused) out.push(["The browser extension isn't paired", "Settings · Pair"]);
  else if (state.extensionMissing) out.push(["Website blocking is off in this browser", "Turn it on in the browser's extensions page"]);
  else if (!state.extensionPaired && state.pairingGrace) out.push(["Pair the browser extension", "Settings · Pair", true]);
  if (state.extensionNoIncognito) out.push(["Sites aren't blocked in private windows", "Allow it in incognito on the extensions page"]);
  if (!state.extensionMissing && state.extensionLatest) out.push(["The browser extension is out of date", `${state.extensionVersion}; ${state.extensionLatest} is out. Reload it on the extensions page`]);
  if (state.syncConfigured && state.sync && !state.sync.ok) out.push(["Not syncing with the phone", state.sync.message]);
  if (state.phoneQuiet) out.push(["The phone has gone quiet", state.phoneQuiet]);
  if (state.clockNote) out.push(["Blocks keep their own clock", state.clockNote]);
  // A setup step, not a fault: said calmly.
  if (state.syncOff) out.push(["Not syncing", state.syncOff]);
  else if (!state.syncConfigured) out.push(["Not syncing", "Fill in ~/.config/xrnrule/desktop.properties", true]);
  return out;
}

function alertsView() {
  // The block page is about the blocked thing: a setup step can wait for the main page.
  const list = alerts().filter(([, , calm]) => !(calm && onBlockPage));
  return list.length ? h("div", { class: "alerts" }, list.map(([t, d, calm]) =>
    h("div", { class: `alert${calm ? " calm" : ""}` }, icon(calm ? "cloudOff" : "warning"), h("div", {}, h("b", {}, t), h("span", {}, d))))) : null;
}

function noticeView() {
  return message ? h("div", { class: "notice" }, h("span", {}, message), h("button", { class: "round small", type: "button", title: "Close", onclick: () => { message = ""; render(); } }, icon("close"))) : null;
}

function blocksView() {
  const breakButton = !state.pauseRemainingMs && state.breakLifts && h("button", {
    class: "round", type: "button", "data-key": "break", disabled: !state.canPause || !!guard,
    title: state.canPause ? "Take a 15-min break" : "Break used today", "aria-label": "Take a 15-min break", onclick: () => act({ type: "pause" }),
  }, icon("coffee"));
  // Each block's day so far comes from the history Insights reads, asked again once a minute.
  if (!historyLoading && Date.now() - historyAt > 60_000) loadHistory();
  // When the phone last reached the home server (as last asked): green while fresh, amber after half an hour.
  const phoneSeen = state.syncConfigured && state.phoneSeenWall ? state.nowWall - state.phoneSeenWall : null;
  const blocks = blockingFirst(state.blocks);
  const combinable = state.blocks.filter((b) => b.combinable).length > 1;
  if (picking) {
    const picked = blocks.filter((b) => picking.has(b.id)).length;
    return h("div", { class: "blocks-page" },
      alertsView(),
      noticeView(),
      h("div", { class: "page-title" },
        h("h2", {}, "Combine"),
        h("span", { class: "spacer" }),
        h("button", { class: "btn ghost", type: "button", "data-key": "pick-cancel", onclick: () => pickToCombine(false) }, "Cancel"),
        h("button", { class: "btn primary", type: "button", "data-key": "pick-done", disabled: picked < 2, onclick: combinePicked }, picked > 1 ? `Combine ${picked}` : "Combine")),
      h("div", { class: "blocks" }, blocks.map(blockCard)));
  }
  return h("div", { class: "blocks-page" },
    alertsView(),
    noticeView(),
    h("div", { class: "page-title" },
      h("h2", {}, "Blocks"),
      state.summary && h("span", { class: "summary" }, state.summary),
      phoneSeen != null && h("span", { class: "checkins" }, checkIn("Phone", phoneSeen)),
      h("span", { class: "spacer" }),
      h("div", { class: "today" },
        h("div", { class: "figure" }, h("b", {}, `${min(state.unlockCommittedMs)} / ${min(state.dailyCapMs)} min`), h("span", {}, state.eveningUsedMs ? "Unlocked tonight" : "Unlocked today")),
        combinable && h("button", { class: "btn ghost", type: "button", "data-key": "combine", onclick: () => pickToCombine(true) }, "Combine"),
        breakButton,
        h("button", { class: "round", type: "button", "data-key": "new", title: "New block", "aria-label": "New block", onclick: () => openForm(null) }, icon("add")))),
    state.pauseRemainingMs > 0 && h("div", { class: "banner" }, icon("coffee"),
      h("div", {}, h("b", {}, "On a break"), h("span", { class: "left" }, `${clock(state.pauseRemainingMs)} left`)),
      h("button", { class: "btn ghost", type: "button", "data-key": "endPause", onclick: () => act({ type: "endPause" }) }, "End now")),
    state.blocks.length || state.coming?.length
      ? h("div", { class: "blocks" }, blocks.map(blockCard), (state.coming ?? []).map(comingCard))
      : h("section", { class: "card first-run" }, h("p", { class: "label" }, "No blocks yet"), h("button", { class: "btn primary", type: "button", onclick: () => openForm(null) }, icon("add"), "New block")));
}

/** The form's lock hours as one value, to see whether they changed: none while they are off. */
const lockHoursOf = (d) => (d.lockOn ? JSON.stringify([d.lockAllDay, d.lock]) : "");

/**
 * When lock hours that are on at [now] would end: "21 Dec 07:00"; null outside them, and for hours
 * with no end (the daemon takes none). Hours that follow one another are one stretch (Hours.around).
 */
function locksUntil(lock, allDay, now) {
  const WEEK = 7 * 1440;
  const windows = [{ days: lock.days, startMin: 0, endMin: 1440, ...(!allDay && { startMin: lock.startMin, endMin: lock.endMin }) }, ...lock.moreWindows];
  const stretches = windows.filter((w) => w.startMin !== w.endMin).flatMap((w) => w.days.flatMap((day) => {
    const from = (day - 1) * 1440 + w.startMin;
    const to = from + w.endMin - w.startMin + (w.endMin < w.startMin ? 1440 : 0);
    return [-WEEK, 0, WEEK].map((off) => [from + off, to + off]);
  })).sort((a, b) => a[0] - b[0]);
  const at = ((now.getDay() + 6) % 7) * 1440 + now.getHours() * 60 + now.getMinutes();
  let end = at;
  for (const [from, to] of stretches) if (from <= end && to > end) end = to;
  if (end === at || end - at >= WEEK) return null;
  const until = new Date(now.getFullYear(), now.getMonth(), now.getDate(), now.getHours(), now.getMinutes() + end - at);
  return `${lockEnd.format(until)} ${hhmm(end % 1440)}`;
}

/** What's blocking now first; the list keeps its own order otherwise, here and on the phone. */
const blockingFirst = (blocks) => [...blocks.filter((b) => b.holding), ...blocks.filter((b) => !b.holding)];

/** A block being made that waits for the morning (I61): its unlock would open what another one blocks. */
const comingCard = (c) => h("section", { class: "card bcard off", "data-block": c.id },
  h("div", { class: "head" }, h("div", { class: "open" }, h("div", { class: "name" }, h("h3", {}, h("span", {}, c.name)), h("div", { class: "headline idle" }, `Starts ${c.at}`))),
    h("div", { class: "side" }, h("button", { class: "btn ghost act", type: "button", "data-key": `drop:${c.id}`, onclick: () => keepAsItIs(c.id) }, "Don't add it"))));

/**
 * [b] as it holds this site: a block open as a whole can hold one site by the site's own minutes,
 * and only the subject's reasons know that.
 */
function asHeldHere(b, sub) {
  const reason = sub?.reasons?.[b.id] ?? b.reason;
  return reason === b.reason ? b : { ...b, reason, headline: { text: reason === "HABIT" ? "Time's up · do the habit to open it" : "Time's up here", tone: "BLOCKED" } };
}

/**
 * What's still to do today: xrnlrn's tile with its cards left, xrnloop's with its habits left. Each
 * opens its app, and wears a tick once nothing is left there.
 */
function todayTiles() {
  const tile = (name, left, what, href) => left != null && href && h("a", { href, target: "_blank", "data-key": name, title: `${left} ${what} left`, "aria-label": `${name}, ${left} ${what} left` },
    h("img", { src: `/${name}.svg`, alt: "" }), left > 0 ? h("b", {}, left) : icon("check"));
  const tiles = [tile("xrnlrn", state.cardsLeft, "cards", state.reviewUrl), tile("xrnloop", state.habitsLeft, "habits", state.habitsUrl)].filter(Boolean);
  return tiles.length > 0 && h("div", { class: "today" }, tiles);
}

function blockPageView() {
  const sub = state.subject;
  const still = sub ? sub.blocked : blockedApp ? state.blockedApps.includes(blockedApp) : siteBlocked(blockedSite ?? "");
  // Only what's holding this: a block over the same site that's open has nothing to say here.
  let blocks = state.blocks.filter((b) => sub?.blockers.includes(b.id)).map((b) => asHeldHere(b, sub));
  if (!historyLoading && Date.now() - historyAt > 60_000) loadHistory();
  const tries = Math.max(0, ...blocks.map((b) => blockDays()?.get(b.id)?.tries ?? 0));
  const what = blockedApp ? appName(blockedApp) : blockedSite;
  if (still && stillLeaving()) {
    leaveBlockPage();
    return null;
  }
  if (!still && backHere(backUrl, blockedSite) && mayReturn(backUrl)) {
    location.replace(backUrl);
    return null;
  }
  // Habits First's block screen: the thing's own icon, big; for a habit block that holds it, what
  // to do ("To unlock reddit.com, finish your habits first!") and what's left; for one held by
  // time, when it's back and why.
  const lead = still && !sub?.opening && !sub?.back && blocks.find((b) => b.reason === "HABIT" && b.state === "ARMED");
  const words = lead && unlockWords(lead, what);
  // Its habits are done and it can open: opening it is the page's one thing.
  const ready = still && !sub?.opening && blocks.find((b) => b.id === sub?.ready);
  const host = (blockedSite ?? "").split("/")[0].toLowerCase();
  const named = blocks.flatMap((b) => b.shownSites).find((x) => siteMatches(host, x.split("/")[0]));
  const key = blockedApp ? deskKey(blockedApp) : siteKey(named ?? host);
  const hero = h("section", { class: "hero" + (still ? "" : " open") },
    h("div", { class: "pic" }, logo(key, 96)),
    h("h2", {}, sub?.opening ? `${what} is opening` : ready ? `${what} is ready to open` : words ? words.title : still ? `${what} is blocked` : `${what} is open`),
    still && sub?.back && h("div", { class: "back" }, sub.back),
    still && !ready && (words ? words.left && h("p", {}, words.left) : sub?.why && h("p", {}, sub.why)),
    still && tries > 1 && h("p", { class: "tries" }, `${tries} tries today`));
  const buyable = still && sub && !sub.overrideRejection && !sub.overrideReadyAtWall;
  const way = still && h("section", { class: "way" },
    ready && h("button", { class: "btn big leave", type: "button", "data-key": `redeem:${ready.id}`, onclick: () => act({ type: "redeem", blockId: ready.id }) }, icon("lockOpen"), `Open ${min(ready.earnedMs ?? ready.unlockMs)} min`),
    ready?.unlockCost && h("p", { class: "rule" }, ready.unlockCost),
    h("button", { class: ready ? "btn outline" : "btn big leave", type: "button", "data-key": "leave", onclick: leaveBlockPage }, blockedApp ? "Close" : "Back"),
    todayTiles(),
    buyable && h("button", { class: "quiet", type: "button", "data-key": "buy", onclick: () => buy("begin") }, `Take ${min(state.settings.grantMs)} more minutes`),
    sub?.overrideRejection === "NONE_LEFT" && h("p", { class: "rule" }, "None left to buy today"));
  // Time holds these, so they have nothing to do here: they are drawn, and only a habit gets its card.
  const held = blocks.filter((b) => b.reason !== "HABIT").map((b) => heldCard(b, key));
  blocks = blocks.filter((b) => b.reason === "HABIT");
  document.title = sub?.opening ? `${what} is opening · xrnrule` : still ? `${what} is blocked · xrnrule` : "xrnrule";
  return h("div", { class: "focus" },
    alertsView(),
    hero,
    !waitView && noticeView(),
    held,
    way,
    blocks.length > 0 && h("div", { class: "blocks" }, blocks.map(blockCard)));
}

const TABS = [["blocks", "Blocks", "shield"], ["insights", "Insights", "chart"], ["settings", "Settings", "settings"]];

function header() {
  const sync = !state ? null : !state.syncConfigured ? ["idle", "cloudOff", "Local only"] : state.sync?.ok === false ? ["off", "cloudOff", "Offline"] : ["", "cloud", "Synced"];
  return h("header", { class: "bar" }, h("div", { class: "wrap" },
    h("a", { class: "mark", href: "/", title: "xrnrule" }, h("img", { src: "/icon.svg", alt: "xrnrule" })),
    !onBlockPage && h("nav", { class: "tabs" }, TABS.map(([id, label, ic]) => h("button", {
      type: "button", class: tab === id ? "on" : "", "data-key": `tab:${id}`, "aria-current": tab === id ? "page" : null,
      onclick: () => goTo(id),
    }, icon(ic), h("span", {}, label)))),
    h("span", { class: "spacer" }),
    onBlockPage ? h("a", { class: "btn outline", href: "/" }, "All blocks") : [
      sync && h("span", { class: `sync ${sync[0]}`, title: state.sync?.message ?? sync[2] }, icon(sync[1]), h("span", {}, sync[2])),
      state?.habitsUrl && h("a", { class: "app-link", href: state.habitsUrl, target: "_blank", title: "xrnloop" }, h("img", { src: "/xrnloop.svg", alt: "xrnloop" })),
    ]));
}

function goTo(id) {
  if (form) {
    if (!leaveForm()) return;
    form = null;
    formNode = null;
  }
  picking = null;
  tab = id;
  const hash = id === "blocks" ? "" : `#${id}`;
  if (location.hash !== hash) history.replaceState(null, "", location.pathname + location.search + hash);
  window.scrollTo(0, 0);
  render();
}
window.addEventListener("hashchange", () => {
  if (onBlockPage) return;
  const fill = newFrom(location.hash);
  goTo(tabOf(location.hash));
  if (!fill) return;
  linked = fill;
  if (state) openLinked();
});

let shell = null; // { bar, main }

function render() {
  if (pressing) return;
  const app = document.getElementById("app");
  if (!app) return;
  if (!shell) {
    shell = { bar: h("div"), main: h("main", { class: "wrap" }) };
    app.replaceChildren(shell.bar, shell.main);
  }
  // A redrawn button takes the focus back by its key; fields live in parts that aren't redrawn.
  const focused = document.activeElement?.dataset?.key;
  shell.bar.replaceChildren(header());
  let view;
  if (!state) view = h("div", {}, alertsView() ?? h("p", { class: "boot" }, "Loading…"));
  // Drawn every second: they keep their icon elements (ui.js pooled).
  else if (onBlockPage) view = pooled(blockPageView);
  else if (form) view = formView(formBlock());
  else if (tab === "insights") view = insightsView();
  else if (tab === "settings") view = settingsView();
  else view = pooled(blocksView);
  if (!view) return;
  if (shell.main.firstChild !== view || shell.main.childNodes.length !== 1) {
    const scrollY = window.scrollY;
    shell.main.replaceChildren(view);
    window.scrollTo(0, scrollY);
  }
  if (focused) document.querySelector(`[data-key="${CSS.escape(focused)}"]`)?.focus({ preventScroll: true });
  showWait();
  showLock();
  showOff();
}

/** Seconds between looks while nobody can see the page: for its title, and a blocked site that has opened. */
const HIDDEN_EVERY = 30;
let hiddenFor = 0;
const inSight = () => document.visibilityState === "visible";

refresh();
setInterval(() => {
  hiddenFor = inSight() ? 0 : hiddenFor + 1;
  if (hiddenFor % HIDDEN_EVERY === 0) refresh();
  tickGuard();
}, 1000);
document.addEventListener("visibilitychange", () => {
  heartbeat();
  if (inSight()) refresh();
});
setInterval(() => inSight() && heartbeat(), 2000);
heartbeat();
window.addEventListener("focus", heartbeat);
window.addEventListener("blur", heartbeat);
