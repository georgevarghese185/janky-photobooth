import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { JSDOM } from 'jsdom'
import { key } from '../demo/fixture.js'

const html = readFileSync(new URL('../public/index.html', import.meta.url), 'utf8')
let serial = 0
const settle = () => new Promise(resolve => setImmediate(resolve))

// Exercise the production UI and HTTP adapter with simulated OS actions. No device permissions here.
async function phone(t, { ios = false, count = 4, response = 200, fail, share, canShare } = {}) {
  const dom = new JSDOM(html, { url: 'https://booth.example/p#' + key })
  const { window } = dom
  const $ = name => window.document.querySelector(name)
  const sent = []
  const downloads = []
  const requests = []
  const names = Array.from({ length: count }, (_, i) => 'test-' + i + '.jpg')
  window.HTMLImageElement.prototype.decode = async () => {}
  window.HTMLElement.prototype.scrollIntoView = () => {}
  window.HTMLAnchorElement.prototype.click = function () { downloads.push(this.download) }
  const overrides = {
    document: window.document, location: window.location, Image: window.Image,
    navigator: {
      userAgent: ios ? 'iPhone' : 'Android', canShare: canShare || (() => true),
      share: data => { sent.push(data); return share ? share() : Promise.resolve() },
    },
    fetch: async (url, options) => {
      requests.push({ url, options })
      if (url === '/api/set') return Response.json({ count, filenames: names }, { status: response })
      if (fail?.(url)) return new Response('', { status: 503 })
      return new Response(new Uint8Array([255, 216, 255, 217]), { headers: { 'Content-Type': 'image/jpeg' } })
    },
  }
  for (const [name, value] of Object.entries(overrides)) {
    const original = Object.getOwnPropertyDescriptor(globalThis, name)
    Object.defineProperty(globalThis, name, { value, configurable: true })
    t.after(() => {
      if (original) Object.defineProperty(globalThis, name, original)
      else delete globalThis[name]
    })
  }
  t.after(() => window.close())
  await import('../public/app.js?case=' + ++serial)
  await settle()
  return { $, downloads, requests, names, sent }
}

test('iPhone receives all four JPEG Files on the tap, with no extra text or URL', async t => {
  const { $, requests, sent, names } = await phone(t, { ios: true })
  assert.equal(requests.length, 5)
  for (const { url, options } of requests) {
    assert.equal(options.headers.Authorization, 'Bearer ' + key)
    assert.ok(!url.includes(key))
    assert.equal(options.cache, 'no-store')
  }
  assert.equal($('#guide').hidden, false)
  assert.equal($('#targetAction').textContent, 'Save 4 Images')
  assert.equal($('#save').parentElement, $('#iphone'))
  assert.equal($('#iphone').closest('header').nextElementSibling, $('#gallery'))
  $('#save').click()
  assert.equal(sent.length, 1) // synchronously within the user gesture
  assert.deepEqual(Object.keys(sent[0]), ['files'])
  assert.deepEqual(sent[0].files.map(file => file.name), names)
  assert.ok(sent[0].files.every(file => file instanceof File && file.type === 'image/jpeg'))
  await settle()
  assert.match($('#hint').textContent, /Check Photos/)
})

test('iOS cancellation is recoverable and never claims a successful save', async t => {
  const { $, sent } = await phone(t, { ios: true, share: () => Promise.reject(new DOMException('', 'AbortError')) })
  $('#save').click()
  await settle()
  assert.match($('#hint').textContent, /try again/)
  $('#save').click()
  assert.equal(sent.length, 2)
})

test('iOS without batch support offers individual saves', async t => {
  const { $, sent } = await phone(t, { ios: true, canShare: ({ files }) => files.length === 1 })
  assert.ok($('details').open)
  $('#singles button').click()
  assert.equal(sent[0].files.length, 1)
})

test('Android uses one download per file and can retry just one', async t => {
  const { $, downloads, names, sent } = await phone(t)
  assert.match($('#hint').textContent, /Allow/)
  assert.equal($('#save span').textContent, 'Save all 4 photos')
  $('#save').click()
  assert.deepEqual(downloads, names)
  assert.equal(sent.length, 0)
  $('#singles button:nth-child(3)').click()
  assert.deepEqual(downloads, [...names, names[2]])
})

test('one photo, seven across two groups, and larger sets never silently drop items', async t => {
  const { $, downloads, names } = await phone(t, { count: 7 })
  $('#save').click()
  $('#next').click()
  await settle()
  assert.equal($('#save span').textContent, 'Save photo')
  $('#save').click()
  assert.deepEqual(downloads, names)
  $('#prev').click()
  await settle()
  assert.equal($('#gallery').childElementCount, 6)
})

test('iPhone guide tracks the current selection, including the last single photo', async t => {
  const { $ } = await phone(t, { ios: true, count: 7 })
  assert.equal($('#targetAction').textContent, 'Save 6 Images')
  $('#next').click()
  await settle()
  assert.equal($('#targetAction').textContent, 'Save Image')
})

test('network retry fetches only the missing file', async t => {
  let offline = true
  const { $, requests, downloads, names } = await phone(t, { fail: url => offline && url.endsWith('/2') })
  assert.equal($('#save span').textContent, 'Retry missing photos')
  assert.equal($('#singles').childElementCount, 3)
  offline = false
  $('#save').click()
  await settle()
  assert.equal(requests.length, 6)
  assert.equal(requests.at(-1).url, '/api/photos/2')
  $('#save').click()
  assert.deepEqual(downloads, names)
})

test('an open photo steps to the next ones, across groups, and closes', async t => {
  const { $, sent } = await phone(t, { ios: true, count: 7 })
  const dialog = $('dialog')
  dialog.showModal = () => { dialog.open = true }
  dialog.close = () => { dialog.open = false; dialog.onclose() }
  const slid = () => new Promise(resolve => setTimeout(resolve, 260))
  $('.tile:nth-child(5)').click()
  assert.equal($('#photo-title').textContent, 'Photo 5 of 7')
  $('#forward').click()
  await slid()
  assert.equal($('#photo-title').textContent, 'Photo 6 of 7')
  $('#forward').click()
  await slid()
  assert.equal($('#photo-title').textContent, 'Photo 7 of 7')
  assert.ok($('#forward').hidden)
  $('#single').click()
  assert.deepEqual(sent[0].files.map(file => file.name), ['test-6.jpg'])
  $('#back').click()
  await slid()
  assert.equal($('#photo-title').textContent, 'Photo 6 of 7')
  $('#close').click()
  assert.equal(dialog.open, false)
  assert.ok(!$('#full').hasAttribute('src'))
})

for (const [response, title] of [[200, 'No photos yet'], [404, 'Link unavailable'], [410, 'Link expired'], [503, 'Couldn’t load photos']]) {
  test('helpful unavailable state for ' + response, async t => {
    const { $, requests } = await phone(t, { count: 0, response })
    assert.equal($('h1').textContent, title)
    assert.equal(requests.length, 1)
    assert.equal($('#save').hidden, response !== 503)
  })
}
