import { createServer } from 'node:http'
import { readFileSync } from 'node:fs'
import { pipeline } from 'node:stream/promises'
import { pathToFileURL } from 'node:url'
import { googleDrive } from './drive.js'
import { pickup, Unavailable } from './pickup.js'

const assets = new Map(['/index.html', '/styles.css', '/app.js', '/data.js'].map(path =>
  [path, readFileSync(new URL('./public' + path, import.meta.url))]))
const types = { html: 'text/html', js: 'text/javascript', css: 'text/css' }

function limitRequests() {
  // Bound Drive lookups per process. Configure per-client limits at the trusted HTTPS edge too.
  // Never trust arbitrary forwarded IP headers from the internet.
  const requests = new Map()
  let resetAt = 0
  return address => {
    if (Date.now() >= resetAt) {
      requests.clear()
      resetAt = Date.now() + 60000
    }
    if (requests.size >= 4096 && !requests.has(address)) throw new Unavailable(429)
    const count = (requests.get(address) || 0) + 1
    requests.set(address, count)
    if (count > 300) throw new Unavailable(429)
  }
}

// The local server and Firebase HTTPS function use the same routes and security checks.
export function createHandler(drive, rootId) {
  const resolve = pickup(drive, rootId)
  const limit = limitRequests()
  return async (req, res) => {
    res.setHeader('Cache-Control', 'private, no-store')
    res.setHeader('Referrer-Policy', 'no-referrer')
    res.setHeader('X-Content-Type-Options', 'nosniff')
    res.setHeader('X-Robots-Tag', 'noindex, nofollow, noarchive')
    res.setHeader('Content-Security-Policy', "default-src 'self'; img-src 'self' blob:; object-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
    try {
      if (req.method !== 'GET') throw new Unavailable(405)
      const path = req.url === '/p' || req.url === '/' ? '/index.html' : req.url
      if (assets.has(path)) {
        res.setHeader('Content-Type', types[path.split('.').pop()] + '; charset=utf-8')
        return res.end(assets.get(path))
      }
      const match = /^\/api\/photos\/(0|[1-9]\d{0,5})$/.exec(path)
      if (path !== '/api/set' && !match) throw new Unavailable()
      limit(req.socket.remoteAddress)
      const result = await resolve(req.headers.authorization, match ? Number(match[1]) : undefined)
      if (!match) {
        res.setHeader('Content-Type', 'application/json')
        return res.end(JSON.stringify(result))
      }
      res.setHeader('Content-Type', 'image/jpeg')
      res.setHeader('Content-Disposition', 'attachment; filename="' + result.filename + '"')
      res.setHeader('Content-Length', result.size)
      await pipeline(result.body, res)
    } catch (error) {
      if (res.headersSent || res.destroyed) return res.destroy()
      const status = error instanceof Unavailable ? error.status : 503
      if (status === 429) res.setHeader('Retry-After', '60')
      if (status === 503) res.setHeader('Retry-After', '5')
      res.writeHead(status, { 'Content-Type': 'application/json' })
      res.end(JSON.stringify({ error: status === 410 ? 'Expired' : 'Unavailable' }))
    }
  }
}

export function createApp(drive, rootId) {
  return createServer(createHandler(drive, rootId))
}

if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) {
  const port = Number(process.env.PORT || 8080)
  createApp(googleDrive(), process.env.PHOTOBOOTH_ROOT_ID).listen(port, process.env.HOST || '127.0.0.1',
    () => console.log('Guest pickup listening on port ' + port))
}
