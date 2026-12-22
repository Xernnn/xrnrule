.pragma library

// Pure logic for the xrnrule bar widget: GET /api/front from the laptop daemon. Everything from
// the daemon is untrusted until it has been through here.

var MAX_BODY = 8000
var MAX_LABEL = 40

function portOf(raw) {
  var n = Number(raw)
  return Number.isInteger(n) && n >= 1024 && n <= 65535 ? n : 47321
}

function clip(value, max) {
  var s = String(value == null ? '' : value).replace(/[\u0000-\u001f\u007f]/g, ' ').trim()
  var m = max || MAX_LABEL
  return s.length > m ? s.slice(0, m - 1) + '…' : s
}

function num(v) { return typeof v === 'number' && isFinite(v) ? v : null }

/** curl's answer with the status on the last line → { kind, front } or why not. */
function read(stdout, exitCode) {
  var all = String(stdout || '')
  var cut = all.lastIndexOf('\n')
  var code = parseInt(all.slice(cut + 1), 10)
  if (exitCode !== 0 || !isFinite(code) || code === 0) return { kind: 'unreachable' }
  if (code !== 200 || cut < 0 || cut > MAX_BODY) return { kind: 'unreachable' }
  var doc
  try { doc = JSON.parse(all.slice(0, cut)) } catch (e) { return { kind: 'unreachable' } }
  if (!doc || typeof doc !== 'object' || Array.isArray(doc)) return { kind: 'unreachable' }
  var left = doc.left && typeof doc.left === 'object' ? doc.left : null
  var ms = left ? num(left.ms) : null
  return {
    kind: 'ok',
    front: {
      ms: ms != null && ms >= 0 ? ms : null,
      kind: left && typeof left.kind === 'string' ? clip(left.kind, 20) : null,
      label: clip(doc.label, MAX_LABEL),
      app: clip(doc.app, 60),
      site: clip(doc.site, 80),
    },
  }
}

function clock(ms) {
  if (ms == null) return ''
  var t = Math.max(0, Math.ceil(ms / 1000))
  var m = Math.floor(t / 60)
  var s = t % 60
  if (m >= 60) return Math.floor(m / 60) + ':' + String(m % 60).padStart(2, '0') + ':' + String(s).padStart(2, '0')
  return m + ':' + String(s).padStart(2, '0')
}

/** Short bar label: "12:34" or empty when nothing is counting. */
function barText(front) {
  if (!front || front.ms == null) return ''
  return clock(front.ms)
}

/** For a bar down the side, too narrow for a clock: "12m", "2h", and seconds in the last minute. */
function shortText(front) {
  if (!front || front.ms == null) return ''
  var s = Math.max(0, Math.ceil(front.ms / 1000))
  if (s <= 60) return s + 's'
  var m = Math.floor(s / 60)
  return m < 100 ? m + 'm' : Math.floor(m / 60) + 'h'
}

/** Tooltip / panel line. */
function detail(front) {
  if (!front || front.ms == null) return 'Nothing counting'
  var what = front.label || front.site || front.app || 'this'
  var how = front.kind === 'ROW' ? 'until a break' : front.kind === 'HOURS' ? 'until blocked' : front.kind === 'UNLOCK' ? 'open' : 'left'
  return what + ' · ' + clock(front.ms) + ' ' + how
}

function urgent(front) {
  return !!(front && front.ms != null && front.ms <= 60_000)
}

// ---- the corner clock over a laptop app (Corner.qml), by the rules of extension/shared.js ----

var MILESTONES_MIN = [10, 5, 3, 1]

/** "12:34", or "1:05" for an hour and five minutes; empty for a site, which the extension draws on. */
function cornerText(front) {
  if (!front || front.ms == null || front.site) return ''
  var s = Math.max(0, Math.ceil(front.ms / 1000))
  var h = Math.floor(s / 3600)
  return h > 0 ? h + ':' + String(Math.floor(s % 3600 / 60)).padStart(2, '0') : Math.floor(s / 60) + ':' + String(s % 60).padStart(2, '0')
}

/** Stands out for 6 s at 10, 5, 3 and 1 minutes left, and for the last 30 s. */
function strong(front) {
  if (!front || front.ms == null) return false
  return front.ms <= 30_000 || MILESTONES_MIN.some(function(m) { return front.ms <= m * 60_000 && front.ms > m * 60_000 - 6000 })
}

function dot(front) {
  var ms = front && front.ms != null ? front.ms : Infinity
  return ms <= 60_000 ? '#e2705a' : ms <= 300_000 ? '#e0a44a' : '#6f9bf0'
}

/** Where a clock of [w] × [h] goes on the monitor: inside the window's bottom right corner. */
function corner(win, monitor, w, h) {
  // Not Array.isArray: a list from Quickshell isn't a JavaScript array.
  if (!win || !monitor || !win.at || !win.size) return null
  var x = win.at[0] - monitor.x + win.size[0] - w - 12
  var y = win.at[1] - monitor.y + win.size[1] - h - 12
  var maxX = monitor.width / monitor.scale - w, maxY = monitor.height / monitor.scale - h
  if (![x, y, maxX, maxY].every(isFinite)) return null
  return { x: Math.round(Math.max(0, Math.min(x, maxX))), y: Math.round(Math.max(0, Math.min(y, maxY))) }
}
