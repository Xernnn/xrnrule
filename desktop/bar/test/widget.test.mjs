import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { test } from 'node:test'
import vm from 'node:vm'

const folder = new URL('../omarchy-plugin/', import.meta.url)
const M = vm.createContext({})
vm.runInContext(readFileSync(new URL('RuleModel.js', folder), 'utf8').replace('.pragma library', ''), M)

test('portOf keeps a sane port', () => {
  assert.equal(M.portOf(47321), 47321)
  assert.equal(M.portOf('9'), 47321)
  assert.equal(M.portOf(80), 47321)
})

test('read holds /api/front to what the bar draws', () => {
  const ok = M.read(JSON.stringify({ left: { ms: 61_000, kind: 'LIMIT' }, label: 'Games', site: 'youtube.com' }) + '\n200', 0)
  assert.equal(ok.kind, 'ok')
  assert.equal(ok.front.ms, 61_000)
  assert.equal(M.barText(ok.front), '1:01')
  assert.match(M.detail(ok.front), /Games/)
  assert.equal(M.urgent(ok.front), false)
  assert.ok(M.urgent({ ms: 30_000 }))
  assert.equal(M.barText(null), '')
  assert.equal(M.read('x\n500', 0).kind, 'unreachable')
  assert.equal(M.read('', 1).kind, 'unreachable')
})

test('a bar down the side gets at most three characters', () => {
  const short = (ms) => M.shortText({ ms })
  assert.equal(short(0), '0s')
  assert.equal(short(45_000), '45s')
  assert.equal(short(60_000), '60s')
  assert.equal(short(61_000), '1m')
  assert.equal(short(754_000), '12m')
  assert.equal(short(99 * 60_000), '99m')
  assert.equal(short(100 * 60_000), '1h')
  assert.equal(short(24 * 3_600_000), '24h')
  assert.equal(M.shortText(null), '')
  assert.equal(M.shortText({ ms: null }), '')
  assert.match(readFileSync(new URL('BarWidget.qml', folder), 'utf8'), /vertical \? Model\.shortText/)
})

test('the corner clock is for laptop apps, and leaves sites to the extension', () => {
  assert.equal(M.cornerText({ ms: 754_000, app: 'steam', site: '' }), '12:34')
  assert.equal(M.cornerText({ ms: 3_900_000, app: 'steam', site: '' }), '1:05')
  assert.equal(M.cornerText({ ms: 754_000, app: 'zen', site: 'youtube.com' }), '')
  assert.equal(M.cornerText({ ms: null, app: 'steam', site: '' }), '')
  assert.equal(M.cornerText(null), '')
  assert.deepEqual([600_000, 594_001, 594_000, 61_000, 60_000, 40_000, 30_000].map((ms) => M.strong({ ms })), [true, true, false, false, true, false, true])
})

test('the corner clock sits inside the window, on its own monitor', () => {
  const at = (win, mon) => ({ ...M.corner(win, mon, 60, 26) })
  const mon = { x: 1920, y: 0, width: 2560, height: 1440, scale: 2 }
  assert.deepEqual(at({ at: [2000, 40], size: [400, 300] }, mon), { x: 408, y: 302 })
  assert.deepEqual(at({ at: [3000, 600], size: [900, 900] }, mon), { x: 1220, y: 694 })
  assert.deepEqual(at({ at: { 0: 2000, 1: 40 }, size: { 0: 400, 1: 300 } }, mon), { x: 408, y: 302 }) // Quickshell's lists aren't arrays
  assert.equal(M.corner(null, mon, 60, 26), null)
  assert.equal(M.corner({}, mon, 60, 26), null)
})

test('the widget name is filled in when it is installed', () => {
  assert.equal(JSON.parse(readFileSync(new URL('manifest.json', folder), 'utf8')).id, '@USER@.xrnrule')
  for (const file of readdirSync(folder).filter((f) => f.endsWith('Widget.qml'))) {
    const qml = readFileSync(new URL(file, folder), 'utf8')
    assert.match(qml, /@USER@\.xrnrule/)
  }
})
