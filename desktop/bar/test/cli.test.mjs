import assert from 'node:assert/strict'
import { test } from 'node:test'
import { mkdtemp, readFile } from 'node:fs/promises'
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

test('focus holds blocks, silences notices, then restores the previous DND', async () => {
  const runtime = await mkdtemp(join(tmpdir(), 'xrnrule-cli-'))
  const shell = []
  const posts = []
  let restoreFn = null
  let clock = 1_000_000
  const cli = makeCli({
    runtimeDir: runtime,
    now: () => clock,
    sleep: async () => {},
    deferRestore: (fn) => { restoreFn = fn },
    run: async (cmd, args) => {
      shell.push([cmd, ...args])
      if (args[1] === 'isDnd') return 'off\n'
      if (args[1] === 'setDnd') return args[2] + '\n'
      throw new Error('unexpected ' + args.join(' '))
    },
    fetch: async (url, init) => {
      if (init?.method === 'POST') {
        posts.push(JSON.parse(init.body))
        return { ok: true, json: async () => ({ held: 2, untilWall: clock + 50 * 60_000 }) }
      }
      throw new Error(url)
    },
  })
  const r = await cli.focus(50)
  assert.deepEqual(posts, [{ minutes: 50 }])
  assert.equal(r.held, 2)
  assert.equal(r.was, 'off')
  assert.deepEqual(shell.slice(0, 2), [
    ['omarchy-shell', 'notifications', 'isDnd'],
    ['omarchy-shell', 'notifications', 'setDnd', 'on'],
  ])
  const saved = JSON.parse(await readFile(join(runtime, 'xrnrule-dnd'), 'utf8'))
  assert.equal(saved.was, 'off')
  assert.ok(restoreFn)
  await restoreFn()
  assert.deepEqual(shell.at(-1), ['omarchy-shell', 'notifications', 'setDnd', 'off'])
})

test('focus restores the previous DND when the lockdown call fails', async () => {
  const runtime = await mkdtemp(join(tmpdir(), 'xrnrule-cli-'))
  const shell = []
  const cli = makeCli({
    runtimeDir: runtime,
    deferRestore: () => {},
    run: async (_c, args) => {
      shell.push(args.slice())
      if (args[1] === 'isDnd') return 'on\n'
      return (args[2] || '') + '\n'
    },
    fetch: async () => ({ ok: false, status: 500 }),
  })
  await assert.rejects(() => cli.focus(10), /500/)
  assert.deepEqual(shell.at(-1), ['notifications', 'setDnd', 'on'])
})
