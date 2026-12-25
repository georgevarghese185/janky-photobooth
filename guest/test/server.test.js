import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { once } from 'node:events'
import { createApp } from '../server.js'
import { googleDrive } from '../drive.js'
import { pickup, Unavailable } from '../pickup.js'
import { fixture, manifest, rootId, listId, key, folder } from '../demo/fixture.js'

const images = [1, 3, 4, 5].map(n => Buffer.from([255, 216, 255, n, 255, 217]))
const auth = 'Bearer ' + key
const first = manifest.files[0]

async function booth(t) {
  const drive = fixture(images)
  const server = createApp(drive, rootId).listen(0, '127.0.0.1')
  await once(server, 'listening')
  t.after(() => { server.closeAllConnections(); server.close() })
  const get = (path, authorization = auth) => fetch('http://127.0.0.1:' + server.address().port + path, {
    headers: authorization ? { authorization } : {},
  })
  return { drive, get }
}

test('two guests get separate original files while a different session starts', async t => {
  const { drive, get } = await booth(t)
  const set = await get('/api/set')
  assert.equal(set.status, 200)
  assert.equal(set.headers.get('Cache-Control'), 'private, no-store')
  const data = await set.json()
  assert.equal(data.count, 4)
  assert.equal(data.expiresAt, manifest.expiresAt)
  assert.equal(new Set(data.filenames).size, 4)
  for (const id of [listId, ...manifest.files, key, manifest.secretSha256]) {
    assert.ok(!JSON.stringify(data).includes(id))
  }
  const otherFolder = 'booth_session_b'
  const otherFile = 'different_photo'
  const otherId = 'list_for_session_b'
  const otherSecret = 'random_other_session_secret'
  drive.entries.set(otherFolder, structuredClone(drive.entries.get(folder)))
  const otherPhoto = structuredClone(drive.entries.get(first))
  otherPhoto.meta.parents = [otherFolder]
  otherPhoto.bytes[3] = 90
  drive.entries.set(otherFile, otherPhoto)
  const next = structuredClone(drive.entries.get(listId))
  next.meta.parents = [otherFolder]
  next.bytes = Buffer.from(JSON.stringify({ ...manifest, files: [otherFile],
    secretSha256: createHash('sha256').update(otherSecret).digest('hex') }))
  drive.entries.set(otherId, next)
  const otherAuth = 'Bearer ' + otherId + '.' + otherSecret
  const guest = () => Promise.all(images.map(async (image, i) => {
    const r = await get('/api/photos/' + i)
    assert.equal(r.status, 200)
    assert.equal(r.headers.get('content-type'), 'image/jpeg')
    assert.ok(r.headers.get('content-disposition').includes(data.filenames[i]))
    assert.deepEqual(Buffer.from(await r.arrayBuffer()), image)
  }))
  const [,, second] = await Promise.all([guest(), guest(), get('/api/photos/0', otherAuth)])
  assert.equal(new Uint8Array(await second.arrayBuffer())[3], 90)
  assert.equal((await get('/api/set', auth.replace(listId, otherId))).status, 404)
  assert.equal((await get('/api/photos/1', otherAuth)).status, 404)
})

test('bad credentials, paths, indices and file IDs fail closed', async t => {
  const { get } = await booth(t)
  for (const header of [null, auth + 'A', 'Bearer abc', 'Basic ' + key]) {
    assert.equal((await get('/api/set', header)).status, 404)
  }
  for (const path of ['/api/photos/4', '/api/photos/-1', '/api/photos/00', '/api/photos/' + first,
    '/api/set?key=' + key, '/server.js', '/samples/1.jpg', '/.env']) {
    assert.equal((await get(path)).status, 404)
  }
  const page = await get('/p', null)
  assert.equal(page.status, 200)
  assert.ok(page.headers.get('Content-Security-Policy').includes("frame-ancestors 'none'"))
  assert.ok(!(await (await get('/data.js')).text()).includes('/samples/'))
})

test('expiry rechecked for every image and only disclosed after the key matches', async t => {
  const { drive, get } = await booth(t)
  assert.equal((await get('/api/set')).status, 200)
  drive.entries.get(listId).bytes = Buffer.from(JSON.stringify({ ...manifest, expiresAt: '2000-01-01T00:00:00Z' }))
  assert.equal((await get('/api/photos/0')).status, 410)
  assert.equal((await get('/api/set')).status, 410)
  assert.equal((await get('/api/set', auth + 'A')).status, 404)
})

test('a root change keeps only the explicitly configured folders available', async () => {
  const drive = fixture(images)
  const previous = 'previous_booth_root'
  const resolve = pickup(drive, [rootId, previous])
  assert.equal((await resolve(auth)).count, 4)
  drive.entries.get(folder).meta.parents = [previous]
  assert.equal((await resolve(auth)).count, 4)
  await assert.rejects(pickup(drive, rootId)(auth), { status: 404 })
  drive.entries.get(folder).meta.parents = ['unrelated_folder']
  await assert.rejects(resolve(auth), { status: 404 })
  await assert.rejects(resolve(auth, 0), { status: 404 })
  for (const bad of [[], ['', previous], [rootId, '../wrong'], [rootId, previous, 'third_folder'], undefined]) {
    assert.throws(() => pickup(drive, bad), /private Drive folder/)
  }
})

test('rejects trash, moved files, cross-session files and malformed lists', async () => {
  const invalid = [
    [folder, { parents: ['other_root_id'] }], [folder, { trashed: true }],
    [listId, { trashed: true }], [listId, { size: '65537' }], [listId, { name: 'other.json' }],
    [listId, { mimeType: 'text/plain' }], [first, { parents: ['second_session'] }],
    [first, { mimeType: 'image/png' }], [first, { trashed: true }],
  ]
  for (const [id, changes] of invalid) {
    const drive = fixture(images)
    Object.assign(drive.entries.get(id).meta, changes)
    await assert.rejects(pickup(drive, rootId)(auth, 0), { status: 404 })
  }
  for (const changes of [{ files: [] }, { files: [first, first] }, { files: ['../'] }, { version: 2 },
    { expiresAt: 'forever' }, { secretSha256: '123' }, { pad: 'a'.repeat(65536) }]) {
    const drive = fixture(images)
    drive.entries.get(listId).bytes = Buffer.from(JSON.stringify({ ...manifest, ...changes }))
    await assert.rejects(pickup(drive, rootId)(auth), { status: 404 })
  }
})

test('retries work after a transient Drive error without leaking details', async t => {
  const { get, drive } = await booth(t)
  const read = drive.media
  drive.media = async () => { throw new Error('sensitive backend failure') }
  const failed = await get('/api/set')
  assert.equal(failed.status, 503)
  assert.ok(!(await failed.text()).includes('sensitive'))
  drive.media = read
  assert.equal((await get('/api/set')).status, 200)
})

test('Drive adapter sends only the server identity to Google and maps errors', async () => {
  const authClient = { getAccessToken: async () => 'server-token' }
  const drive = googleDrive(authClient, async (url, options) => {
    assert.equal(options.headers.Authorization, 'Bearer server-token')
    assert.equal(options.redirect, 'error')
    assert.ok(url.startsWith('https://www.googleapis.com/drive/v3/files/' + first + '?'))
    return url.endsWith('?alt=media') ? new Response(images[0]) : Response.json({ mimeType: 'image/jpeg' })
  })
  assert.equal((await drive.metadata(first)).mimeType, 'image/jpeg')
  assert.deepEqual(Buffer.from(await (await drive.media(first)).arrayBuffer()), images[0])
  await assert.rejects(drive.media('../' + first), Unavailable)
  for (const status of [404, 403, 429, 500]) {
    const failing = googleDrive(authClient, async () => new Response('', { status }))
    await assert.rejects(failing.metadata(first), { status: status === 404 ? 404 : 503 })
  }
})

test('repeated invalid requests are limited before Drive', async t => {
  const { get } = await booth(t)
  for (let i = 0; i < 300; i++) assert.equal((await get('/api/set', null)).status, 404)
  assert.equal((await get('/api/set', null)).status, 429)
})
