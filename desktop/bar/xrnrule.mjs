#!/usr/bin/env node
// xrnrule: talk to the laptop daemon on 127.0.0.1. The bar widget and the focus key use this.
//
//   xrnrule front              what's left on the app or site in front (ms and kind)
//   xrnrule focus [minutes]    hold every in-force block (default 50), silence notices, restore after

import { spawn } from 'node:child_process'
import { mkdir, readFile, writeFile, unlink } from 'node:fs/promises'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const here = fileURLToPath(import.meta.url)
const DEFAULT_PORT = 47321
const DEFAULT_FOCUS_MIN = 50
const USAGE = `xrnrule front              time left on what's in front
xrnrule focus [minutes]    hold every block (default ${DEFAULT_FOCUS_MIN}); silence notices, then restore`

/** Overridable for tests: fetch, shell runner, runtime dir, clock. */
export function makeCli(deps = {}) {
  const fetchFn = deps.fetch ?? globalThis.fetch
  const run = deps.run ?? defaultRun
  const runtime = deps.runtimeDir ?? process.env.XDG_RUNTIME_DIR ?? '/tmp'
  const now = deps.now ?? Date.now
  const port = deps.port ?? Number(process.env.XRNRULE_PORT || DEFAULT_PORT)
  const base = `http://127.0.0.1:${port}`
  const dndFile = join(runtime, 'xrnrule-dnd')

  async function get(path) {
    const res = await fetchFn(`${base}${path}`, { cache: 'no-store' })
    if (!res.ok) throw new Error(`xrnrule answered ${res.status}`)
    return res.json()
  }

  async function post(path, body) {
    const res = await fetchFn(`${base}${path}`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Xrnrule': '1' }, // the daemon refuses a write without it
      body: JSON.stringify(body),
      cache: 'no-store',
    })
    if (!res.ok) throw new Error(`xrnrule answered ${res.status}`)
    return res.json()
  }

  /** Omarchy's DND: on / off. */
  async function dnd(cmd, value) {
    const args = value == null ? ['notifications', cmd] : ['notifications', cmd, value]
    const out = await run('omarchy-shell', args)
    return String(out || '').trim()
  }

  async function front() {
    const doc = await get('/api/front')
    const left = doc?.left
    if (!left || typeof left.ms !== 'number') {
      return { text: '', ms: null, kind: null, label: doc?.label ?? null, app: doc?.app ?? null, site: doc?.site ?? null }
    }
    return {
      text: formatLeft(left.ms, left.kind, doc.label),
      ms: left.ms,
      kind: left.kind,
      label: doc.label ?? null,
      app: doc.app ?? null,
      site: doc.site ?? null,
    }
  }

  /** What a focus still running said Do Not Disturb was before it, and until when; null when none is. */
  async function silenced() {
    try {
      const saved = JSON.parse(await readFile(dndFile, 'utf8'))
      return saved?.was === 'on' || saved?.was === 'off' ? saved : null
    } catch {
      return null
    }
  }

  /**
   * I69: hold every in-force block with laptop targets for [minutes], and silence notifications
   * (`omarchy-shell notifications setDnd`) for that long. A systemd timer runs [unsilence] at the
   * end: this command is long gone by then. Without one, notices are left as they are.
   */
  async function focus(minutes = DEFAULT_FOCUS_MIN) {
    const mins = Math.max(1, Math.min(24 * 60, Number(minutes) || DEFAULT_FOCUS_MIN))
    const until = now() + mins * 60_000
    const held = await post('/api/lockdown', { minutes: mins })
    try {
      const was = (await silenced())?.was ?? ((await dnd('isDnd')) === 'on' ? 'on' : 'off')
      await run('systemd-run', [
        '--user', '--quiet', '--collect', '--setenv=PATH', '--timer-property=AccuracySec=1s',
        `--on-calendar=@${Math.ceil(until / 1000)}`, process.execPath, here, 'unsilence',
      ])
      await mkdir(runtime, { recursive: true })
      await writeFile(dndFile, JSON.stringify({ was, until }), 'utf8')
      await dnd('setDnd', 'on')
    } catch (e) {
      console.error(`Notices aren't silenced: ${e.message || e}`)
    }
    return { held: held?.held ?? 0, untilWall: held?.untilWall ?? null, minutes: mins }
  }

  /** Do Not Disturb as it was before focus, once the last one is over; a later one has its own timer. */
  async function unsilence() {
    const saved = await silenced()
    if (!saved || saved.until > now()) return
    await unlink(dndFile).catch(() => {})
    await dnd('setDnd', saved.was)
  }

  return { front, focus, unsilence, get, post, dnd, port }
}

function formatLeft(ms, kind, label) {
  const t = Math.max(0, Math.ceil(ms / 1000))
  const m = Math.floor(t / 60)
  const s = t % 60
  const clock = m >= 60
    ? `${Math.floor(m / 60)}:${String(m % 60).padStart(2, '0')}:${String(s).padStart(2, '0')}`
    : `${m}:${String(s).padStart(2, '0')}`
  const what = label ? `${label} ` : ''
  const how = kind === 'ROW' ? 'until break' : kind === 'HOURS' ? 'until blocked' : kind === 'UNLOCK' ? 'open' : 'left'
  return `${what}${clock} ${how}`.trim()
}

function defaultRun(cmd, args) {
  return new Promise((resolve, reject) => {
    const child = spawn(cmd, args, { stdio: ['ignore', 'pipe', 'pipe'] })
    let out = '', err = ''
    child.stdout.on('data', (b) => { out += b })
    child.stderr.on('data', (b) => { err += b })
    child.on('error', reject)
    child.on('close', (code) => (code === 0 ? resolve(out) : reject(new Error(err || `${cmd} exited ${code}`))))
  })
}

async function main(argv) {
  const [cmd, arg] = argv
  if (!cmd || cmd === '-h' || cmd === '--help') {
    console.log(USAGE)
    return 0
  }
  const cli = makeCli()
  try {
    if (cmd === 'front') {
      const f = await cli.front()
      if (f.text) console.log(f.text)
      return 0
    }
    if (cmd === 'focus') {
      const r = await cli.focus(arg)
      console.log(r.held ? `Holding ${r.held} block${r.held === 1 ? '' : 's'} for ${r.minutes} min` : 'Nothing to hold')
      return 0
    }
    if (cmd === 'unsilence') { // focus's own timer
      await cli.unsilence()
      return 0
    }
    console.error(USAGE)
    return 2
  } catch (e) {
    console.error(e.message || e)
    return 1
  }
}

if (process.argv[1] && resolve(process.argv[1]) === here) {
  main(process.argv.slice(2)).then((code) => process.exit(code), () => process.exit(1))
}
