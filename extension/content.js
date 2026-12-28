// xrnrule extension, in every web page. It decides nothing: it says the page is in front, acts on
// xrnrule's answer, and draws what that answer says is left.
//
//   - a heartbeat every 2.5 s while the page is visible, and at once on focus changes;
//   - blocked: off to the block page, replacing this one in history so Back doesn't return;
//   - a one-shot timer for the moment the time runs out, so the block lands then and not up to
//     a heartbeat late;
//   - the corner clock (if turned on in xrnrule's settings) and a warning at 10, 5, 3 and 1
//     minutes left.
//
// In a frame of another page (an embedded player), it only says when it plays, as a page playing
// out of sight does (I47), so a limited site's embed counts toward its limit and is blocked once
// that's used up. It never speaks for the page around it, nor draws anything in it.

(() => {
  const X = self.Xrn;
  const OWN_PAGE = chrome.runtime.getURL("block.html");

  let stopped = false;
  // The newest copy in a page is the one that stays: at an update Firefox puts the script into the
  // open pages by itself, and background.js does too, for Chromium, which leaves that to it.
  self.xrnruleStop?.();
  self.xrnruleStop = () => {
    stopped = true;
    teardown();
  };
  let deadline = null;
  /** The last answer, when it came, and time in front since (for kinds that run down with use). */
  let base = null;
  let baseAt = 0;
  let inFrontMs = 0;
  let lastFrame = 0;
  const warned = new Set();

  /** In another page's frame. Comparing windows is allowed across origins; only a missing top isn't a frame. */
  const embedded = (() => {
    try {
      return window.top != null && window.top !== window;
    } catch {
      return true;
    }
  })();

  const inFront = () => !embedded && document.visibilityState === "visible" && document.hasFocus();

  function send(msg) {
    return new Promise((resolve) => {
      try {
        chrome.runtime.sendMessage(msg, (reply) => {
          void chrome.runtime.lastError; // the worker was restarting: try again next beat
          resolve(reply || null);
        });
      } catch {
        // The extension was reloaded under this page: this copy is orphaned.
        stopped = true;
        teardown();
        resolve(null);
      }
    });
  }

  /**
   * Sound from anywhere in this tab as the browser hears it, which the background passes on
   * (I47): an inner frame's player or WebAudio, which this script can't see.
   */
  let tabSounding = false;
  let leaving = false;
  try {
    chrome.runtime.onMessage.addListener((msg, _s, reply) => {
      if (stopped) return;
      if (msg?.type === "audible") {
        tabSounding = !!msg.audible;
        beat();
        return;
      }
      // Plan #26: grey for [ms], then answer so the background can move the tab.
      if (msg?.type === "pauseBeforeBlock") {
        pauseBeforeLeave(msg.ms ?? X.BLOCK_PAUSE_MS).then(() => reply({ ok: true }));
        return true;
      }
    });
  } catch {} // orphaned: send() stops this copy

  /** Sound coming out of this page: muted previews and paused players don't count. */
  const sounding = () => tabSounding || [...document.querySelectorAll("video, audio")]
    .some((m) => !m.paused && !m.ended && !m.muted && m.volume > 0 && m.readyState > 2);

  /** I71 / I72: what a focused beat may add, from xrntube's mark and the playing <video>. */
  function beatExtras(front) {
    if (!front) return {};
    const extras = {
      channels: X.pageChannels(document.documentElement?.getAttribute?.("data-xrntube-channels") || ""),
    };
    const media = [...document.querySelectorAll("video")];
    const search = typeof location.search === "string" ? location.search : "";
    const path = typeof location.pathname === "string" ? location.pathname : "";
    const id = (search.match(/[?&]v=([\w-]{11})/) || path.match(/\/(?:shorts|live|embed|v)\/([\w-]{11})/) || [])[1];
    const video = X.pageVideo(media, id || null);
    extras.video = video; // null clears a previous video on the daemon
    return extras;
  }

  /**
   * A page out of sight says nothing, unless it's playing: that's use like any other (I47), and
   * if the site gets blocked this is what stops it. Sound also keeps its timers running.
   */
  async function beat() {
    if (stopped || leaving) return;
    const front = inFront();
    const playing = !front && sounding();
    if ((embedded || document.visibilityState !== "visible") && !playing) return;
    const msg = { type: "beat", host: X.locationOf(location.href), focused: front, playing, ...beatExtras(front) };
    handle(await send(msg));
  }

  async function handle(v, paused = false) {
    if (!v || stopped) return;
    if (v.engine) {
      // One of xrnrule's own pages (its page, the block page it serves): nothing to say or draw.
      stopped = true;
      teardown();
      return;
    }
    if (v.blocked) {
      // Not stopped here: a page can refuse to go (beforeunload, "Stay on page"), and then this
      // copy must beat on and send it off again, or it would never be counted or blocked again.
      // What it plays stops meanwhile. Plan #26: grey for 3 s first.
      clearTimeout(deadline);
      for (const m of document.querySelectorAll("video, audio")) m.pause();
      if (!paused) {
        await pauseBeforeLeave(X.BLOCK_PAUSE_MS);
        // The page may have gone on to an address that isn't blocked (a site that navigates
        // without loading), or the block has opened: asked again about where it is now.
        const now = await send({ type: "beat", host: X.locationOf(location.href), focused: inFront(), playing: false });
        if (now) return handle(now, true);
      }
      location.replace(X.blockUrl(v.page, OWN_PAGE, v.site || X.locationOf(location.href), location.href));
      return;
    }
    if (embedded) return; // what's left shows on the page you're on, not in someone else's
    base = v;
    baseAt = Date.now();
    inFrontMs = 0;
    lastFrame = baseAt;
    clearTimeout(deadline);
    const left = leftNow();
    if (left != null) deadline = setTimeout(beat, Math.min(left + 250, 2_147_000_000));
    // The clock runs only while something is left: most pages have no rule at all.
    if (left != null) {
      painter ??= setInterval(tick, 1000);
    } else {
      clearInterval(painter);
      painter = null;
    }
    paint();
    warn();
  }

  /** Grey the page for [ms] (and stop media). Resolves when the pause is over. */
  function pauseBeforeLeave(ms) {
    leaving = true;
    for (const m of document.querySelectorAll("video, audio")) m.pause();
    setGrey(true);
    return new Promise((resolve) => setTimeout(() => {
      setGrey(false);
      leaving = false;
      resolve();
    }, Math.max(0, ms | 0)));
  }

  /** What's left now: use-kinds run down while the page is in front, the rest by the clock. */
  function leftNow() {
    const left = base?.left;
    if (!left) return null;
    const spent = X.USE_KINDS.includes(left.kind) ? inFrontMs : Date.now() - baseAt;
    return Math.max(0, left.ms - spent);
  }

  function warn() {
    const left = leftNow();
    if (left == null || !inFront()) return;
    for (const m of X.WARN_AT_MIN) {
      // Once per mark per page, as the countdown crosses it; a page opened at 4 minutes left
      // says so once, not for 10 and 5 as well.
      if (left <= m * 60_000 && left > (m - 1) * 60_000 && !warned.has(m)) {
        warned.add(m);
        toast(X.warning(base.left.kind, m, base.label));
      }
    }
  }

  // ---- the corner clock and the toast, in a shadow root so the page's styles can't reach them ----

  let host = null;
  let shadow = null;

  /**
   * MiSans, as on every xrnrule page, from the extension under a name of its own: a page's own
   * "MiSans" is never replaced, and a page whose policy refuses the file gets the system's MiSans
   * (the phone's own font; the laptop has it installed) or system-ui. Added to the page once, when
   * the clock or a toast is first drawn: a font in a shadow root's style isn't loaded.
   */
  const FONT = "xrnrule MiSans";
  let fontAdded = false;
  function addFont() {
    if (fontAdded) return;
    fontAdded = true;
    try {
      const face = new FontFace(FONT, `url("${chrome.runtime.getURL("fonts/MiSansLatinVF.woff2")}") format("woff2")`, { weight: "150 700" });
      document.fonts.add(face);
      face.load().catch(() => {});
    } catch {} // no FontFace, or orphaned: the fallbacks draw it
  }

  const CSS = `
    :host { all: initial; }
    .toast, .clock {
      position: fixed; z-index: 2147483647;
      font: 500 13px/1.4 "${FONT}", "MiSans", system-ui, -apple-system, "Segoe UI", Roboto, sans-serif;
      font-synthesis: none;
      color: #fff; background: #1d2433; border: 1px solid #38415a;
      border-radius: 10px; box-shadow: 0 8px 28px rgba(0,0,0,.4);
    }
    .toast {
      right: 16px; bottom: 16px; padding: 12px 14px;
      max-width: min(320px, calc(100vw - 32px));
      opacity: 0; transform: translateY(8px);
      transition: opacity .18s ease, transform .18s ease;
      pointer-events: none;
    }
    .toast.in { opacity: 1; transform: none; }
    .clock {
      display: none; align-items: center; gap: 7px; right: 12px; bottom: 12px;
      padding: 5px 10px 5px 8px; border-radius: 999px;
      font-variant-numeric: tabular-nums;
      opacity: .5; transition: opacity .3s ease;
      user-select: none;
    }
    .clock:hover, .clock.strong { opacity: 1; }
    .strong .t { font-weight: 700; }
    .clock.on { display: inline-flex; }
    .dot { width: 7px; height: 7px; border-radius: 50%; background: #6f9bf0; flex: none; }
    .warn .dot { background: #e0a44a; }
    .crit .dot { background: #e2705a; }
    .t { font-weight: 600; font-size: 12.5px; }
    .lbl { font-size: 10.5px; opacity: .65; }
    .grey {
      display: none; position: fixed; inset: 0; z-index: 2147483646;
      background: rgba(0,0,0,.55); pointer-events: none;
    }
    .grey.on { display: block; }
  `;

  function ensureShadow() {
    // Made again if the page tore our host out (single-page apps rewriting the document do).
    if (host?.isConnected) return shadow;
    const root = document.documentElement || document.body;
    if (!root) return null;
    addFont();
    host = document.createElement("div");
    host.id = "xrnrule-host";
    shadow = host.attachShadow({ mode: "closed" });
    const style = document.createElement("style");
    style.textContent = CSS;
    shadow.append(style, el("div", "toast"), el("div", "clock"), el("div", "grey"));
    root.appendChild(host);
    return shadow;
  }

  /** Plan #26: grey the page for the last minute, and while pausing before the block page. */
  function setGrey(on) {
    if (!on && !host) return; // don't load fonts just to clear a grey that was never drawn
    const sh = ensureShadow();
    if (!sh) return;
    sh.querySelector(".grey").className = on ? "grey on" : "grey";
  }

  function el(tag, cls, text) {
    const n = document.createElement(tag);
    n.className = cls;
    if (text != null) n.textContent = text;
    return n;
  }

  function teardown() {
    clearTimeout(deadline);
    clearInterval(beats);
    clearInterval(painter);
    if (host?.isConnected) host.remove();
    host = null;
    shadow = null;
  }

  function toast(text) {
    const sh = ensureShadow();
    if (!sh) return;
    const t = sh.querySelector(".toast");
    t.textContent = text;
    requestAnimationFrame(() => t.classList.add("in"));
    setTimeout(() => t.classList.remove("in"), 5000);
  }

  function paint() {
    const left = leftNow();
    const show = base?.showClock && left != null && !document.fullscreenElement;
    // Plan #26: grey the page through the last minute so the countdown is hard to miss.
    if (!leaving) setGrey(left != null && left <= X.GREY_MS && inFront());
    if (!show && !host) return;
    const sh = ensureShadow();
    if (!sh) return;
    const node = sh.querySelector(".clock");
    if (!show) {
      node.className = "clock";
      return;
    }
    const tone = left <= 60_000 ? "crit" : left <= 5 * 60_000 ? "warn" : "";
    node.className = `clock on ${tone} ${X.strongClock(left) ? "strong" : ""}`.replace(/\s+/g, " ").trim();
    node.replaceChildren(el("span", "dot"), el("span", "t", X.mmss(left)), el("span", "lbl", X.CLOCK_LABEL[base.left.kind] ?? ""));
    node.title = base.label ? `${base.label}: ${X.mmss(left)} ${X.CLOCK_LABEL[base.left.kind] ?? ""}` : "";
  }

  // Once a second while something is left: count time in front (what xrnrule counts too) and repaint.
  let painter = null;
  function tick() {
    if (stopped) return;
    const now = Date.now();
    // Clamped: a throttled background timer can hand back a huge gap.
    if (inFront()) inFrontMs += Math.min(Math.max(0, now - lastFrame), 2000);
    lastFrame = now;
    if (base) {
      paint();
      warn();
    }
  }

  const beats = setInterval(beat, X.HEARTBEAT_MS);
  document.addEventListener("visibilitychange", beat);
  document.addEventListener("fullscreenchange", paint);
  window.addEventListener("focus", beat);
  window.addEventListener("blur", beat);
  window.addEventListener("pageshow", beat);

  // Ask before the page paints, so a site that's blocked shows the block page, not a flash of feed.
  beat();
})();
