import assert from 'node:assert/strict'
import { test } from 'node:test'
import { mkdtemp } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { makeCli } from '../xrnrule.mjs'

test('front prints the time left from /api/front', async () => {
  const paths = []
  const cli = makeCli({
    port: 9,
    fetch: async (url) => {
      paths.push(url)
      return {
        ok: true,
        json: async () => ({ left: { ms: 125_000, kind: 'LIMIT' }, label: 'Games', app: null, site: 'youtube.com' }),
      }
    },
  })
  const f = await cli.front()
  assert.equal(paths[0], 'http://127.0.0.1:9/api/front')
  assert.equal(f.ms, 125_000)
  assert.match(f.text, /Games/)
  assert.match(f.text, /2:05/)
})

test('front is empty when nothing is counting', async () => {
  const cli = makeCli({
    fetch: async () => ({ ok: true, json: async () => ({ left: null, label: null }) }),
  })
  assert.equal((await cli.front()).text, '')
})

/**
 * A desktop for the focus command: omarchy-shell's Do Not Disturb, systemd's timers (kept, run when
 * the test says), and the daemon on 127.0.0.1, which refuses a write without X-Xrnrule.
 */
async function desk({ dnd = 'off', fails = '' } = {}) {
  const at = { dnd, clock: 1_800_000_000_000, timers: [], holds: [] }
  const runtimeDir = await mkdtemp(join(tmpdir(), 'xrnrule-cli-'))
  const deps = {
    runtimeDir,
    now: () => at.clock,
    run: async (cmd, args) => {
      if (cmd === fails) throw new Error(`${cmd} exited 1`)
      if (cmd === 'systemd-run') { at.timers.push(args); return '' }
      assert.deepEqual([cmd, args[0]], ['omarchy-shell', 'notifications'])
      if (args[1] === 'setDnd') at.dnd = args[2]
      return at.dnd + '\n'
    },
    fetch: async (url, init) => {
      assert.equal(init?.method, 'POST')
      if (!init.headers['X-Xrnrule']) return { ok: false, status: 403 }
      const { minutes } = JSON.parse(init.body)
      at.holds.push(minutes)
      return { ok: true, json: async () => ({ held: 2, untilWall: at.clock + minutes * 60_000 }) }
    },
  }
  return { at, runtimeDir, cli: makeCli(deps), deps }
}

test('focus holds the blocks and silences notices; its timer puts Do Not Disturb back as it was', async () => {
  // The call went without X-Xrnrule, which the daemon refuses every write without: the command
  // never held anything. And the wait to put Do Not Disturb back died with the command.
  const { at, cli } = await desk()
  const r = await cli.focus(50)
  assert.deepEqual(at.holds, [50])
  assert.equal(r.held, 2)
  assert.equal(at.dnd, 'on')
  assert.equal(at.timers.length, 1)
  const timer = at.timers[0]
  assert.ok(timer.includes('--user'))
  assert.ok(timer.includes(`--on-calendar=@${(at.clock + 50 * 60_000) / 1000}`), 'by the wall clock, as the hold is, so a sleep in between changes nothing')
  assert.equal(timer.at(-1), 'unsilence')
  at.clock += 50 * 60_000
  await cli.unsilence()
  assert.equal(at.dnd, 'off')
  // Run again (an earlier timer, or by hand), it leaves what you set since alone.
  at.dnd = 'on'
  await cli.unsilence()
  assert.equal(at.dnd, 'on')
})

test('a second focus while the first holds restores what was before the first', async () => {
  const { at, cli } = await desk({ dnd: 'off' })
  await cli.focus(50)
  at.clock += 40 * 60_000
  await cli.focus(50)
  at.clock += 10 * 60_000
  await cli.unsilence() // the first one's timer
  assert.equal(at.dnd, 'on', 'the second still holds')
  at.clock += 40 * 60_000
  await cli.unsilence()
  assert.equal(at.dnd, 'off')
})

test('with no timer to put it back, notices are not silenced; the blocks hold all the same', async () => {
  const { at, cli } = await desk({ fails: 'systemd-run' })
  assert.equal((await cli.focus(50)).held, 2)
  assert.equal(at.dnd, 'off')
})

test('focus leaves Do Not Disturb as it was when the daemon does not answer', async () => {
  const { at, deps } = await desk({ dnd: 'off' })
  const cli = makeCli({ ...deps, fetch: async () => ({ ok: false, status: 500 }) })
  await assert.rejects(() => cli.focus(10), /500/)
  assert.equal(at.dnd, 'off')
  at.clock += 10 * 60_000
  at.dnd = 'on'
  await cli.unsilence()
  assert.equal(at.dnd, 'on', 'nothing left to restore')
})
