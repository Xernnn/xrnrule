// xrnrule extension: the toolbar popup. What xrnrule says about the page in front, whether it's
// answering at all, and a way into it (the laptop's local page, or the phone app).

// Both kinds of browser let the host permissions be withheld: Firefox (Zen) at install or in
// about:addons, Chromium with "Site access: on specific sites". Then nothing is blocked or counted,
// and the background says nothing to xrnrule, so xrnrule takes this browser as one without the
// extension (I49). The request must come from the click itself, before anything is awaited.
(async () => {
  const access = document.getElementById("access");
  const origins = self.Xrn.SITE_ORIGINS;
  document.getElementById("grant").addEventListener("click", () => {
    chrome.permissions.request({ origins }).then((ok) => { if (ok) location.reload(); }, () => {});
  });
  access.hidden = await chrome.permissions?.contains({ origins }).catch(() => true) ?? true;
})();

(async () => {
  const X = self.Xrn;
  const $ = (id) => document.getElementById(id);
  const android = /Android/i.test(navigator.userAgent);
  const ask = (msg) => new Promise((resolve) => chrome.runtime.sendMessage(msg, (r) => { void chrome.runtime.lastError; resolve(r); }));

  const engine = await ask({ type: "engine" });
  $("open").href = android ? "intent://open#Intent;scheme=xrnrule;package=com.xern.xrnrule;end" : `${engine}/`;

  const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
  const host = X.locationOf(tab?.url || "");
  if (!host) {
    $("site").textContent = "This page";
    $("state").textContent = "Not a website";
  } else {
    $("site").textContent = X.hostOf(tab.url);
  }

  const v = await ask({ type: "check", host });
  if (v?.access === false) {
    $("state").hidden = true; // the access line above says it
    return;
  }
  $("engine").textContent = v?.reachable ? "Connected" : v?.unpaired ? "Not paired" : "Offline";
  $("engine").classList.toggle("bad", !v?.reachable);
  if (v?.unpaired && !android) $("open").href = `${engine}/#settings`; // where Pair is
  if (!host) return;
  if (v?.blocked) $("state").textContent = "Blocked";
  else if (v?.left) $("state").textContent = `${X.mmss(v.left.ms)} ${X.CLOCK_LABEL[v.left.kind] ?? "left"}${v.label ? ` · ${v.label}` : ""}`;
  else if (v?.reachable) {
    // A rule with nothing running down now (its hours aren't near) is still a rule.
    $("state").textContent = v.label ? `Open now · ${v.label}` : "No rule";
    if (v.label) return;
    // A new block's form with this site filled in, for the user to save: the laptop's or the phone's.
    const site = X.hostOf(tab.url);
    if (X.onEngine(tab.url, engine) || !site.includes(".")) return; // xrnrule's own page, or a name on this network alone
    $("limit").href = android
      ? `intent://new?site=${encodeURIComponent(site)}#Intent;scheme=xrnrule;package=com.xern.xrnrule;end`
      : `${engine}/#new?site=${encodeURIComponent(site)}`;
    $("limit").hidden = false;
  }
  else $("state").textContent = "Not blocked";
})();
