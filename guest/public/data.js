// Only installed in the production site. Never put the session key in a request URL.
export const sample = false
const key = location.hash.slice(1)
// A second scan in the same tab can be a fragment-only navigation.
globalThis.addEventListener?.('hashchange', () => location.reload())

async function request(path) {
  if (!/^[A-Za-z0-9_-]{10,160}\.[A-Za-z0-9_-]{22,86}$/.test(key)) throw new Error('404')
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(), 60000)
  try {
    const response = await fetch('/api/' + path, {
      headers: { Authorization: 'Bearer ' + key },
      credentials: 'omit', cache: 'no-store', redirect: 'error', signal: controller.signal,
    })
    if (!response.ok) throw new Error(String(response.status))
    return await (path === 'set' ? response.json() : response.blob())
  } finally {
    clearTimeout(timer)
  }
}

export const getSet = () => request('set')
export const getPhoto = index => request('photos/' + index)
