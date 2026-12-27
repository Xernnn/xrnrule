// xrnrule extension: what every part shares. Plain functions and constants, no chrome.*, so the
// tests (test/shared.test.mjs and the others in test/) load this file as it is. Classic script: it sets self.Xrn.

self.Xrn = (() => {
  /** Where xrnrule listens on this device: the laptop daemon, or the phone app. */
  const DEFAULT_PORT = 47321;
  /** How often an open page says it's still in front. The app forgets a site after 6 s of silence. */
  const HEARTBEAT_MS = 2500;
  /** Minutes left at which a page says so, once each. */
  const WARN_AT_MIN = [10, 5, 3, 1];
  /** The clock stands out this long at each of those, and all through the last 30 s (CornerClock in :domain). */
  const STRONG_MS = 6000;
  const LAST_MS = 30_000;
  /** Kinds of "left" that only run down while you're on the site; the others run by the clock. */
  const USE_KINDS = ["LIMIT", "ROW"];
  /** The longest path kept of a page, as the app does. */
  const MAX_PATH = 200;
  /** How many redirect and allow rules go to the browser. */
  const MAX_RULES = 999;
  /** How long xrnrule may be gone before everything with a rule is blocked (I48). */
  const FAIL_CLOSED_MS = 60_000;
  /** How long a page stays greyed and paused before the block page, even if it ignores the leave (plan #26). */
  const BLOCK_PAUSE_MS = 3_000;
  /** Last minute: the page is greyed so the countdown is hard to miss (plan #26). */
  const GREY_MS = 60_000;
  /** I71 / I72: caps on what a focused beat may say about channels and the playing video. */
  const MAX_CHANNELS = 8;
  const MAX_CHANNEL_CHARS = 64;
  const MAX_VIDEO_KEY = 300;
  /**
   * How long a call to xrnrule may take before it counts as not answered. It answers on the same
   * device within milliseconds; one that takes the call and never answers (stopped, or hung) is
   * as gone as one that isn't there.
   */
  const CALL_TIMEOUT_MS = 5_000;
  /** How long a tab shows the same logo before it's taken for the site's: a "checking your browser" page is gone by then. */
  const TAB_ICON_MS = 10_000;
  /** A tab's logo as sent: at most this many pixels across, and bytes (the phone app takes 64 KB of JSON). */
  const TAB_ICON_PX = 96;
  const TAB_ICON_BYTES = 45_000;
  /** The manifest's host_permissions: every web page, and xrnrule's own address on 127.0.0.1. */
  const SITE_ORIGINS = ["http://*/*", "https://*/*"];

  /** "https://www.YouTube.com/watch" -> "youtube.com"; null for anything that isn't a web page. */
  function hostOf(url) {
    try {
      const u = new URL(url);
      if (u.protocol !== "http:" && u.protocol !== "https:") return null;
      return u.hostname.toLowerCase().replace(/\.$/, "").replace(/^www\./, "") || null;
    } catch {
      return null;
    }
  }

  /**
   * A path as the site reads it: "/%73horts" is "/shorts" to a server and "//shorts" often is too,
   * so neither spelling gets past a rule for "/shorts" (I46). Only what an escape may stand for
   * without changing the path is unescaped (letters, digits, "-._~"). No "//" is left either:
   * xrnrule takes what follows "://" for the host.
   */
  function plainPath(path) {
    return path
      .replace(/%([0-9a-f]{2})/gi, (escape, hex) => {
        const c = String.fromCharCode(parseInt(hex, 16));
        return /[A-Za-z0-9._~-]/.test(c) ? c : escape;
      })
      .replace(/\/{2,}/g, "/");
  }

  /** "https://www.YouTube.com/Shorts/?x=1" -> "youtube.com/shorts": what a page is matched by. */
  function locationOf(url) {
    const host = hostOf(url);
    if (!host) return null;
    return host + plainPath(new URL(url).pathname).toLowerCase().replace(/\/+$/, "").slice(0, MAX_PATH);
  }

  const hostPart = (location) => location.split("/")[0];
  /** The names xrnrule's own address answers to. */
  const LOCAL_HOSTS = ["127.0.0.1", "localhost"];

  /**
   * `youtube.com` covers `youtube.com` and `m.youtube.com/anything`, but not `notyoutube.com`;
   * `youtube.com/shorts` covers that path and what's under it, on the same hosts.
   */
  function matches(location, target) {
    const host = hostPart(location);
    const targetHost = hostPart(target);
    if (host !== targetHost && !host.endsWith("." + targetHost)) return false;
    const want = target.slice(targetHost.length);
    if (!want) return true;
    const path = location.slice(host.length);
    return path === want || path.startsWith(want + "/");
  }

  /** The URL pattern of a target that has a path; one without leaves it to requestDomains. */
  function urlPattern(target) {
    const host = hostPart(target);
    const path = target.slice(host.length);
    if (!path) return "^https?://.*";
    const quote = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
    return `^https?://([^/]*\\.)?${quote(host)}${quote(path)}([/?#].*)?$`;
  }

  /**
   * The rule list as declarativeNetRequest rules, numbered from [base]: a redirect for each
   * blocked target, and above it an allow rule for each exception with a path, which
   * excludedRequestDomains can't say. [back] is the block page's "where it came from" part.
   * Then, while there's room, a blocked target embedded in another page (a video player) is
   * refused: only as a page of its own is it sent to the block page, which stands in for it.
   * Above them all, when a blocked target is 127.0.0.1 or localhost, xrnrule's own address
   * ([engine]) is let through: its pages, the block page among them, would otherwise be sent to
   * the block page. Only then, so the usual list is the same as ever.
   */
  function redirectRules(rules, page, ownPage, base, engine) {
    const out = [];
    const add = (rule) => { if (out.length < MAX_RULES) out.push({ id: base + out.length, ...rule }); };
    const blocked = rules?.blocked ?? [];
    const all = !!rules?.all;
    const allExcept = rules?.allExcept || [];
    const local = all || blocked.some((r) => LOCAL_HOSTS.some((h) => matches(h, hostPart(r.domain))));
    if (engine && local) {
      const port = new URL(engine).port;
      add({
        priority: 3,
        action: { type: "allow" },
        condition: {
          regexFilter: `^http://(127\\.0\\.0\\.1|localhost)${port ? `:${port}` : "(:80)?"}/`,
          requestDomains: ["127.0.0.1", "localhost"],
          resourceTypes: ["main_frame", "sub_frame"],
        },
      });
    }
    const where = (r) => {
      const hosts = (r.except || []).filter((e) => !e.includes("/"));
      return {
        regexFilter: urlPattern(r.domain),
        requestDomains: [hostPart(r.domain)],
        // An exception must hold here too, or the network layer would block music.youtube.com
        // while every other part lets it through.
        ...(hosts.length ? { excludedRequestDomains: hosts } : {}),
      };
    };
    // I70: every site but [allExcept] and the engine's own pages.
    if (all) {
      const hosts = allExcept.filter((e) => !e.includes("/"));
      add({
        priority: 1,
        action: { type: "redirect", redirect: { regexSubstitution: blockUrl(page, ownPage, "*", "\\0") } },
        condition: {
          regexFilter: "^https?://.*",
          resourceTypes: ["main_frame"],
          ...(hosts.length ? { excludedRequestDomains: hosts } : {}),
        },
      });
      for (const e of allExcept.filter((x) => x.includes("/"))) {
        add({
          priority: 2,
          action: { type: "allow" },
          condition: { regexFilter: urlPattern(e), requestDomains: [hostPart(e)], resourceTypes: ["main_frame", "sub_frame"] },
        });
      }
    }
    for (const r of blocked) {
      add({
        priority: 1,
        // \\0 is the whole URL asked for: the block page goes back there once the site opens.
        action: { type: "redirect", redirect: { regexSubstitution: blockUrl(page, ownPage, r.domain, "\\0") } },
        condition: { ...where(r), resourceTypes: ["main_frame"] },
      });
      for (const e of (r.except || []).filter((x) => x.includes("/"))) {
        add({
          priority: 2,
          action: { type: "allow" },
          condition: { regexFilter: urlPattern(e), requestDomains: [hostPart(e)], resourceTypes: ["main_frame", "sub_frame"] },
        });
      }
    }
    for (const r of blocked) {
      add({ priority: 1, action: { type: "block" }, condition: { ...where(r), resourceTypes: ["sub_frame"] } });
    }
    return out;
  }

  /**
   * I48: the rule list once xrnrule has been gone a minute: every site with a rule (`watched`),
   * and still whatever it last said was blocked, which a list from an older xrnrule may leave out.
   * A domain on both keeps only the exceptions both give it. I70: with [watchedAll], every site.
   */
  function failClosed(rules) {
    if (!rules) return rules;
    const byDomain = new Map();
    for (const r of [...(rules.blocked || []), ...(rules.watched || [])]) {
      const except = r.except || [];
      const was = byDomain.get(r.domain);
      byDomain.set(r.domain, { domain: r.domain, except: was ? was.except.filter((e) => except.includes(e)) : except });
    }
    const watchedAll = rules.watchedAll;
    return {
      ...rules,
      blocked: [...byDomain.values()],
      all: !!(rules.all || watchedAll),
      allExcept: watchedAll ? (watchedAll.except || []) : (rules.allExcept || []),
    };
  }

  /** The rule blocking [host] in the engine's last rule list, or null: a domain matches and none of its exceptions. */
  function blockedBy(rules, host) {
    if (!rules || !host) return null;
    const named = (rules.blocked || []).find((r) => matches(host, r.domain) && !(r.except || []).some((e) => matches(host, e)));
    if (named) return named;
    // I70: every site but allExcept and the engine's own pages (127.0.0.1 / localhost).
    if (rules.all) {
      const h = hostPart(host);
      if (LOCAL_HOSTS.includes(h)) return null;
      if ((rules.allExcept || []).some((e) => matches(host, e))) return null;
      return { domain: "*", except: rules.allExcept || [] };
    }
    return null;
  }

  /**
   * I71: channel keys from xrntube's mark on the page (`data-xrntube-channels`), capped as the
   * heartbeat protocol allows. Empty when the mark is missing or too long.
   */
  function pageChannels(raw) {
    if (typeof raw !== "string" || !raw) return [];
    const parts = raw.split(/\s+/).filter(Boolean);
    if (parts.length > MAX_CHANNELS) return [];
    return parts.filter((p) => p.length <= MAX_CHANNEL_CHARS).slice(0, MAX_CHANNELS);
  }

  /**
   * I72: the playing <video>'s remaining time at the current playback rate, or null. [key] is the
   * page's video id when known; without one the beat says nothing about a video.
   */
  function pageVideo(media, key) {
    if (!key || typeof key !== "string" || key.length > MAX_VIDEO_KEY) return null;
    const v = media?.find?.((m) => m && !m.paused && !m.ended && Number.isFinite(m.duration) && m.duration > 0);
    if (!v) return null;
    const rate = v.playbackRate > 0 ? v.playbackRate : 1;
    const leftMs = Math.max(0, ((v.duration - v.currentTime) / rate) * 1000);
    if (!Number.isFinite(leftMs)) return null;
    return { key: key.slice(0, MAX_VIDEO_KEY), leftMs: Math.round(leftMs) };
  }

  /**
   * Whether [url] is one of xrnrule's own pages: on its address ([engine], such as
   * `http://127.0.0.1:47321`), or that port as `localhost`, which it answers too. Only these are
   * left alone. Any other page on this computer (a game or a video server on another port) is a
   * site like any other.
   */
  function onEngine(url, engine) {
    try {
      const u = new URL(url);
      const e = new URL(engine);
      return u.protocol === e.protocol && u.port === e.port && (u.hostname === e.hostname || u.hostname === "localhost");
    } catch {
      return false;
    }
  }

  /**
   * The block page xrnrule names, if it is on xrnrule's own address ([engine], such as
   * `http://127.0.0.1:47321`); else null, which means ours. Whatever answers on that port is
   * believed about what's blocked, but if xrnrule were down and another program had taken the
   * port, it must not be able to send blocked sites to a page of its choosing.
   */
  function enginePage(page, engine) {
    try {
      const u = new URL(page);
      return u.origin === new URL(engine).origin ? u.href : null;
    } catch {
      return null;
    }
  }

  /** A pairing key as xrnrule hands it over (I56): an id and a secret, in hex. */
  const PAIR_KEY = /^[0-9a-f]{16}\.[0-9a-f]{64}$/;

  /**
   * The key in xrnrule's pairing page ([url]), if it is one on xrnrule's own address ([engine]):
   * `http://127.0.0.1:47321/pair#<id>.<secret>`, opened in the browser by xrnrule itself (the
   * laptop's xdg-open, the phone's link to the browser); else null.
   */
  function pairKeyIn(url, engine) {
    if (!onEngine(url, engine)) return null;
    try {
      const u = new URL(url);
      const key = u.hash.slice(1);
      return u.pathname === "/pair" && PAIR_KEY.test(key) ? key : null;
    } catch {
      return null;
    }
  }

  /**
   * I56: what a call carries as X-Xrnrule-Key: `<id>.<ts>.<mac>`, the mac an HMAC-SHA256 under the
   * key's secret of the id, [ts], [method], [target] (the path and its query, as sent) and
   * [body] ("" for none), a line each. The secret itself never goes with a call: a program that
   * took xrnrule's port while it was down learns nothing it could speak with.
   */
  async function signature(key, ts, method, target, body) {
    const [id, secret] = key.split(".");
    const text = new TextEncoder();
    const hmac = await crypto.subtle.importKey("raw", text.encode(secret), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
    const mac = new Uint8Array(await crypto.subtle.sign("HMAC", hmac, text.encode(`${id}\n${ts}\n${method}\n${target}\n${body}`)));
    return `${id}.${ts}.${Array.from(mac, (b) => b.toString(16).padStart(2, "0")).join("")}`;
  }

  /**
   * Where a blocked page goes: the engine's block page when it has one (the laptop), else ours
   * (the phone, whose block screen is the app's overlay). The page it left rides in the hash,
   * so the block page can go back once the site opens.
   */
  function blockUrl(page, ownPage, site, back) {
    const base = `${page || ownPage}?site=${encodeURIComponent(site)}`;
    return back ? `${base}#${back}` : base;
  }

  /** 4:05, or 1:02 for an hour and two minutes. */
  function mmss(ms) {
    const t = Math.max(0, Math.ceil(ms / 1000));
    const h = Math.floor(t / 3600);
    const m = Math.floor((t % 3600) / 60);
    const s = t % 60;
    return h ? `${h}:${String(m).padStart(2, "0")}` : `${m}:${String(s).padStart(2, "0")}`;
  }

  /** The corner clock's label for a kind of "left". */
  const CLOCK_LABEL = { LIMIT: "left today", ROW: "until a break", UNLOCK: "open", OVERRIDE: "bought", BREAK: "break", HOURS: "until blocked" };

  const strongClock = (left) => left <= LAST_MS ||
    WARN_AT_MIN.some((min) => left <= min * 60_000 && left > min * 60_000 - STRONG_MS);

  /** The warning at [min] minutes left, in words. */
  function warning(kind, min, label) {
    const what = label || "this site";
    const mins = `${min} minute${min === 1 ? "" : "s"}`;
    switch (kind) {
      case "ROW": return `${mins} until a break from ${what}`;
      case "UNLOCK": return `${what} locks again in ${mins}`;
      case "OVERRIDE": return `Your bought time on ${what} ends in ${mins}`;
      case "BREAK": return `Your break ends in ${mins}`;
      case "HOURS": return `${mins} until ${what} is blocked`;
      default: return `${mins} left on ${what} today`;
    }
  }

  return {
    DEFAULT_PORT, SITE_ORIGINS, HEARTBEAT_MS, WARN_AT_MIN, STRONG_MS, LAST_MS, GREY_MS, BLOCK_PAUSE_MS,
    MAX_CHANNELS, MAX_CHANNEL_CHARS, MAX_VIDEO_KEY,
    strongClock, USE_KINDS, CLOCK_LABEL, FAIL_CLOSED_MS, CALL_TIMEOUT_MS, TAB_ICON_MS, TAB_ICON_PX, TAB_ICON_BYTES,
    hostOf, locationOf, matches, redirectRules, failClosed, blockedBy, pageChannels, pageVideo,
    onEngine, enginePage, pairKeyIn, signature, blockUrl, mmss, warning,
  };
})();
