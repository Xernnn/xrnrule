#!/usr/bin/env node
// xrnrule: talk to the laptop daemon on 127.0.0.1. The bar widget and the focus key use this.
//
//   xrnrule front              what's left on the app or site in front (ms and kind)
//   xrnrule focus [minutes]    hold every in-force block (default 50), silence notices, restore after

import { spawn } from 'node:child_process'
import { mkdir, readFile, writeFile, unlink } from 'node:fs/promises'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { setTimeout as sleep } from 'node:timers/promises'

const DEFAULT_PORT = 47321
const DEFAULT_FOCUS_MIN = 50
const USAGE = `xrnrule front              time left on what's in front
xrnrule focus [minutes]    hold every block (default ${DEFAULT_FOCUS_MIN}); silence notices, then restore`

/** Overridable for tests: fetch, shell runner, sleep, runtime dir, clock. */
export function makeCli(deps = {}) {
  const fetchFn = deps.fetch ?? globalThis.fetch
  const run = deps.run ?? defaultRun
  const wait = deps.sleep ?? sleep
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
      headers: { 'Content-Type': 'application/json' },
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

  /**
   * I69: hold every in-force block with laptop targets for [minutes]. Silences notifications
   * for that long (`omarchy-shell notifications setDnd`), then restores whatever they were.
   */
  async function focus(minutes = DEFAULT_FOCUS_MIN) {
    const mins = Math.max(1, Math.min(24 * 60, Number(minutes) || DEFAULT_FOCUS_MIN))
    const was = (await dnd('isDnd')) === 'on' ? 'on' : 'off'
    await mkdir(runtime, { recursive: true })
    await writeFile(dndFile, JSON.stringify({ was, until: now() + mins * 60_000 }), 'utf8')
    await dnd('setDnd', 'on')
    let held
    try {
      held = await post('/api/lockdown', { minutes: mins })
    } catch (e) {
      await dnd('setDnd', was)
      await unlink(dndFile).catch(() => {})
      throw e
    }
    // Restore after the hold: detached from the keypress; tests pass wait/restore.
    const restore = async () => {
      await wait(mins * 60_000)
      let prev = was
      try {
        const saved = JSON.parse(await readFile(dndFile, 'utf8'))
        if (saved?.was === 'on' || saved?.was === 'off') prev = saved.was
      } catch {}
      await dnd('setDnd', prev)
      await unlink(dndFile).catch(() => {})
    }
    if (deps.deferRestore) deps.deferRestore(restore)
    else restore().catch(() => {})
    return { held: held?.held ?? 0, untilWall: held?.untilWall ?? null, was, minutes: mins }
  }

  return { front, focus, get, post, dnd, port }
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
    console.error(USAGE)
    return 2
  } catch (e) {
    console.error(e.message || e)
    return 1
  }
}

const here = fileURLToPath(import.meta.url)
if (process.argv[1] && resolve(process.argv[1]) === here) {
  main(process.argv.slice(2)).then((code) => process.exit(code), () => process.exit(1))
}
