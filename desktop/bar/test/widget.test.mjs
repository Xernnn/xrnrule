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

test('the widget name is filled in when it is installed', () => {
  assert.equal(JSON.parse(readFileSync(new URL('manifest.json', folder), 'utf8')).id, '@USER@.xrnrule')
  for (const file of readdirSync(folder).filter((f) => f.endsWith('.qml'))) {
    const qml = readFileSync(new URL(file, folder), 'utf8')
    assert.match(qml, /@USER@\.xrnrule/)
  }
})
