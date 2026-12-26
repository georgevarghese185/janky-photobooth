import { createHash, timingSafeEqual } from 'node:crypto'

export const driveId = /^[A-Za-z0-9_-]{10,160}$/
const bearer = /^Bearer ([A-Za-z0-9_-]{10,160})\.([A-Za-z0-9_-]{22,86})$/
const manifestLimit = 64 * 1024
const folderType = 'application/vnd.google-apps.folder'

export class Unavailable extends Error {
  constructor(status = 404) {
    super('Pickup unavailable')
    this.status = status
  }
}

function check(condition) {
  if (!condition) throw new Unavailable()
}

function parentOf(meta, type) {
  check(meta && !meta.trashed && meta.mimeType === type &&
    Array.isArray(meta.parents) && meta.parents.length === 1 && driveId.test(meta.parents[0]))
  return meta.parents[0]
}

async function readList(response) {
  // Check bytes as well as metadata in case the file changed between requests.
  const chunks = []
  let length = 0
  for await (const chunk of response.body) {
    length += chunk.length
    check(length <= manifestLimit)
    chunks.push(chunk)
  }
  try {
    return JSON.parse(Buffer.concat(chunks).toString('utf8'))
  } catch {
    throw new Unavailable()
  }
}

export function pickup(drive, rootId) {
  // A previous private root may stay available while its existing links expire.
  const roots = Array.isArray(rootId) ? [...rootId] : [rootId]
  if (roots.length < 1 || roots.length > 2 || !roots.every(id => typeof id === 'string' && driveId.test(id))) {
    throw new Error('Configure a valid private Drive folder ID for each pickup root')
  }
  // Simultaneous photo requests can use one in-flight read. Never cache an authorization.
  const reading = new Map()

  async function load(id) {
    const meta = await drive.metadata(id)
    const folder = parentOf(meta, 'application/json')
    check(meta.name === 'pickup.json' && Number(meta.size) > 0 && Number(meta.size) <= manifestLimit)
    check(roots.includes(parentOf(await drive.metadata(folder), folderType)))
    const list = await readList(await drive.media(id))
    check(list?.version === 1 && typeof list.secretSha256 === 'string' && /^[a-f0-9]{64}$/.test(list.secretSha256))
    check(typeof list.expiresAt === 'string' && /^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(\.\d{1,9})?Z$/.test(list.expiresAt) &&
      Number.isFinite(Date.parse(list.expiresAt)))
    check(Array.isArray(list.files) && list.files.length && new Set(list.files).size === list.files.length &&
      list.files.every(file => typeof file === 'string' && driveId.test(file)))
    return { list, folder }
  }

  return async (authorization, index) => {
    const match = bearer.exec(authorization)
    check(match)
    const [, id, secret] = match
    if (!reading.has(id)) reading.set(id, load(id).finally(() => reading.delete(id)))
    const { list, folder } = await reading.get(id)
    const hash = createHash('sha256').update(secret, 'utf8').digest()
    check(timingSafeEqual(hash, Buffer.from(list.secretSha256, 'hex')))
    if (Date.parse(list.expiresAt) <= Date.now()) throw new Unavailable(410)
    const prefix = createHash('sha256').update(id).digest('hex').slice(0, 12)
    const filename = i => 'photobooth-' + prefix + '-' + String(i + 1).padStart(2, '0') + '.jpg'
    if (index === undefined) {
      return { count: list.files.length, expiresAt: list.expiresAt, filenames: list.files.map((_, i) => filename(i)) }
    }
    check(Number.isSafeInteger(index) && index >= 0 && index < list.files.length)
    const file = list.files[index]
    const meta = await drive.metadata(file)
    check(parentOf(meta, 'image/jpeg') === folder && Number(meta.size) > 0)
    const photo = await drive.media(file)
    if (photo.headers.get('content-type')?.split(';')[0] !== 'image/jpeg') {
      await photo.body?.cancel()
      throw new Unavailable()
    }
    return { body: photo.body, filename: filename(index), size: Number(meta.size) }
  }
}
