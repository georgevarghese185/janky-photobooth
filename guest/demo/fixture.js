import { readFileSync } from 'node:fs'
import { Unavailable } from '../pickup.js'

export const rootId = 'private_root_folder'
export const folder = 'booth_session_a'
export const listId = 'list_for_session_a'
export const key = listId + '.AgMEBQYHCAkKCwwNDg8QERITFBUWFxgZ'
export const manifest = JSON.parse(readFileSync(new URL('../test/pickup.json', import.meta.url)))

// The Kotlin test and the Node tests agree on this exact sample list and key.
export function fixture(images) {
  const entries = new Map()
  const put = (id, name, mimeType, parent, bytes) => {
    entries.set(id, {
      meta: { name, mimeType, parents: [parent], trashed: false, size: String(bytes?.length ?? 0) },
      bytes,
    })
  }
  put(folder, 'Session', 'application/vnd.google-apps.folder', rootId)
  put(listId, 'pickup.json', 'application/json', folder, Buffer.from(JSON.stringify(manifest)))
  manifest.files.forEach((id, index) => put(id, 'picture.jpg', 'image/jpeg', folder, images[index]))
  const read = id => {
    if (!entries.has(id)) throw new Unavailable()
    return entries.get(id)
  }
  return {
    entries,
    async metadata(id) { return read(id).meta },
    async media(id) {
      const entry = read(id)
      return new Response(entry.bytes, { headers: { 'Content-Type': entry.meta.mimeType } })
    },
  }
}
