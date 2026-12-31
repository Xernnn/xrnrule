// xrnrule extension: the page a blocked site turns into on the phone, where the real block
// screen is xrnrule's overlay on top of the browser (the laptop daemon has a block page of its
// own). The phone app serves this same page at http://127.0.0.1:47321/block, because Quetta
// refuses to open an extension page for a link that came from another app; the extension's own
// copy is for when the app doesn't answer.
//
// It stands in for the site underneath the overlay: while it's the tab you're looking at, it
// keeps telling the app that site is in front, so the overlay stays and a timer habit counts.
// It goes back to the site the moment it opens, and leaves (steps back, or closes its tab) when
// you choose to leave the site on the overlay.

(() => {
  const X = self.Xrn;
  const params = new URLSearchParams(location.search);
  // Raw, as the redirect put it there: decoding could break a URL with a "%" of its own. Only
  // followed back to the site this page stands in for: any site may open this page, and could
  // otherwise send a visitor through it to an address of its choosing.
  const back = location.hash.slice(1);
  // A block on everything (I70) names no site: it's the one the tab was going to.
  const named = params.get("site") || "";
  const site = named === "*" ? X.hostOf(back) || "" : named;
  const backHere = /^https?:/.test(back) && X.matches(X.locationOf(back) || "", site.split("/")[0]);
  const android = /Android/i.test(navigator.userAgent);
  /** Served by xrnrule itself, not the extension: it asks xrnrule directly. */
  const served = location.protocol === "http:";
  /** Faster than a web page's beat: "Leave" on the overlay should land within a second. */
  const BEAT_MS = 1000;
  /**
   * On the phone, served by xrnrule: its own block screen lies over this page and says it all, so
   * while it answers this page is only a backdrop with its tile. Two block screens, one over the
   * other in two different looks (2026-11-24), only read as something gone wrong. Unanswered, the
   * page says so itself, since then no block screen is over it.
   */
  const backdrop = served && android;
  document.body?.classList.toggle("backdrop", backdrop);

  document.getElementById("title").textContent = site ? `${site} is blocked` : "Blocked";
  // The site's letter, as the laptop's block page shows one without the site's icon.
  document.getElementById("pic").textContent = (X.hostOf(`https://${site}`) || site || "x")[0].toUpperCase();
  document.title = site ? `${site} is blocked · xrnrule` : "Blocked · xrnrule";

  const open = document.getElementById("open");
  if (android) {
    // The app's main screen; Chromium on Android opens intent: links from a tap.
    open.href = "intent://open#Intent;scheme=xrnrule;package=com.xern.xrnrule;end";
    open.hidden = false;
  }

  const leaveButton = document.getElementById("leave");
  /** Without xrnrule there's no telling when it's back, only that it stays blocked. */
  const offline = "xrnrule offline";
  /** It answers, but takes this browser for nobody's (I56): xrnrule's own page has the button that pairs it. */
  const unpaired = "This browser isn't paired";

  /** What xrnrule says about the site, or that it says nothing. */
  function show(v) {
    const off = !!v.offline;
    const when = document.getElementById("back");
    when.textContent = off ? "" : v.back ?? "";
    when.hidden = !when.textContent;
    const why = document.getElementById("why");
    why.textContent = v.unpaired ? unpaired : off ? offline : v.why ?? "";
    why.hidden = !why.textContent;
    if (!android) {
      open.hidden = !v.unpaired;
      if (v.unpaired && !open.href) chrome.runtime.sendMessage({ type: "engine" }, (engine) => { if (engine) open.href = `${engine}/#settings`; });
    }
    document.body?.classList.toggle("backdrop", backdrop && !off);
    // Leaving is the point of this page, unless opening xrnrule is what gets it going again.
    const openIt = off && (android || !!v.unpaired);
    leaveButton.classList.toggle("primary", !openIt);
    open.classList.toggle("primary", openIt);
  }

  let gone = false;
  let staying = null;

  /** Off this page: back where you came from, or, with nowhere to go back to, the tab closes. */
  function leave() {
    gone = true;
    if (history.length > 1) {
      history.back();
      // Still here a while later: there was nothing behind this page, only ahead of it.
      staying = setTimeout(close, 3000);
    } else {
      close();
    }
  }

  function close() {
    // Allowed for a tab with one page in its history, such as one a link from another app opened.
    window.close();
    setTimeout(() => location.replace("about:blank"), 300);
  }

  leaveButton.addEventListener("click", leave);
  window.addEventListener("pagehide", () => clearTimeout(staying));
  // Back to this page from the history cache (Forward after leaving): it stands in again.
  window.addEventListener("pageshow", (e) => {
    if (!e.persisted) return;
    gone = false;
    beat();
  });

  /** xrnrule's answer about [site], from the extension or, served, straight from xrnrule. */
  function ask(focused, reply) {
    const msg = { host: site, focused, standIn: true };
    if (!served) {
      chrome.runtime.sendMessage({ type: "beat", ...msg }, (v) => {
        void chrome.runtime.lastError;
        reply(v);
      });
      return;
    }
    // Not as the extension (/ext/heartbeat, which takes only its signed calls, I56): as xrnrule's
    // own page, standing in for [site] and nothing more.
    fetch("/block/beat", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-Xrnrule": "1" },
      body: JSON.stringify(msg),
      cache: "no-store",
    })
      .then((res) => (res.ok ? res.json() : null))
      .then(reply, () => reply({ site, blocked: true, offline: true }));
  }

  /**
   * In another page's frame: this page is open to every site (web_accessible_resources), and framed
   * out of sight it would keep saying [site] is in front, a wait timer on it running (I4) with
   * nobody here. Only the tab's own page stands in for a site.
   */
  const framed = (() => {
    try {
      return window.top != null && window.top !== window;
    } catch {
      return true;
    }
  })();

  /**
   * The block page an answer names. Served, only one on this page's own address: an app holding
   * the port while xrnrule was down could otherwise send the tab anywhere it likes.
   */
  const page = (v) => (served ? X.enginePage(v.page, location.origin) : v.page);

  /**
   * Whether this page may go back to the site now. The browser may not have heard yet that it's
   * open, and sends it right back here: then a try every two seconds, not one with every load.
   */
  function mayReturn() {
    try {
      const last = JSON.parse(sessionStorage.getItem("returned") ?? "null");
      const since = Date.now() - (last?.at ?? 0);
      if (last?.url === back && since >= 0 && since < 2000) return false;
      sessionStorage.setItem("returned", JSON.stringify({ url: back, at: Date.now() }));
    } catch {} // no storage here: go
    return true;
  }

  function beat() {
    // A tab in the background says nothing: the site isn't in front, so neither is the overlay.
    if (framed || gone || !site || document.visibilityState !== "visible") return;
    ask(document.hasFocus(), (v) => {
      if (!v || gone) return;
      show(v);
      if (v.leave) {
        leave();
      } else if (!v.blocked && !v.offline) {
        if (backHere && !mayReturn()) return;
        gone = true;
        if (backHere) location.replace(back);
        else document.getElementById("title").textContent = `${site} is open again`;
      } else if (page(v) && !location.href.startsWith(page(v))) {
        // xrnrule answers again and has a block page of its own: that one says more.
        gone = true;
        location.replace(X.blockUrl(page(v), null, site, back));
      }
    });
  }

  beat();
  setInterval(beat, BEAT_MS);
  document.addEventListener("visibilitychange", beat);
})();
