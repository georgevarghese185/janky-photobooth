import assert from 'node:assert/strict'
import { once } from 'node:events'
import { readdirSync, readFileSync } from 'node:fs'
import { createServer } from 'node:http'
import { test } from 'node:test'
import { guestPickup } from '../index.js'

test('only production routes and assets are staged, with unchanged bytes', () => {
  const files = ['drive.js', 'pickup.js', 'server.js', 'public/app.js', 'public/styles.css',
    'public/index.html', 'public/data.js']
  const runtime = new URL('../runtime/', import.meta.url)
  const source = new URL('../../', import.meta.url)
  assert.deepEqual(readdirSync(runtime, { recursive: true }).sort(), [...files, 'public'].sort())
  for (const file of files) {
    assert.deepEqual(readFileSync(new URL(file, runtime)), readFileSync(new URL(file, source)))
  }
})

test('a fresh Firebase instance serves the page and rejects unauthenticated reads offline', async t => {
  process.env.PHOTOBOOTH_ROOT_ID = 'unused_test_root'
  t.after(() => { delete process.env.PHOTOBOOTH_ROOT_ID })
  const server = createServer(guestPickup).listen(0, '127.0.0.1')
  await once(server, 'listening')
  t.after(() => { server.closeAllConnections(); server.close() })
  const get = path => fetch('http://127.0.0.1:' + server.address().port + path)
  const page = await get('/p')
  assert.equal(page.status, 200)
  assert.equal(page.headers.get('referrer-policy'), 'no-referrer')
  assert.ok((await page.text()).includes('src="./app.js"'))
  for (const path of ['/api/set', '/api/photos/0', '/pickup.json', '/.env', '/samples/1.jpg']) {
    const result = await get(path)
    assert.equal(result.status, 404)
    assert.equal(result.headers.get('cache-control'), 'private, no-store')
    assert.deepEqual(await result.json(), { error: 'Unavailable' })
  }
})
