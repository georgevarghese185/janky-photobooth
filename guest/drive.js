import { GoogleAuth } from 'google-auth-library'
import { Unavailable, driveId } from './pickup.js'

// Use a dedicated server identity. Never forward the guest's Authorization header to Google.
export function googleDrive(auth = new GoogleAuth({
  scopes: ['https://www.googleapis.com/auth/drive.readonly'],
}), send = fetch) {
  async function get(id, query) {
    if (!driveId.test(id)) throw new Unavailable()
    const token = await auth.getAccessToken()
    if (!token) throw new Unavailable(503)
    const response = await send('https://www.googleapis.com/drive/v3/files/' + id + '?' + query, {
      headers: { Authorization: 'Bearer ' + token },
      redirect: 'error',
      signal: AbortSignal.timeout(45000),
    })
    if (!response.ok) {
      await response.body?.cancel()
      throw new Unavailable(response.status === 404 ? 404 : 503)
    }
    return response
  }
  return {
    metadata: async id => (await get(id, 'fields=name,mimeType,parents,trashed,size')).json(),
    media: id => get(id, 'alt=media'),
  }
}
