import { googleDrive } from './drive.js'
import { driveId } from './pickup.js'

const id = process.env.PHOTOBOOTH_ROOT_ID
try {
  if (!id || !driveId.test(id)) throw new Error()
  const root = await googleDrive().metadata(id)
  if (root.trashed || root.mimeType !== 'application/vnd.google-apps.folder') throw new Error()
  console.log('The server can read the booth folder. Test a new private session before using it with guests.')
} catch {
  console.error('Cannot read the booth folder. Check PHOTOBOOTH_ROOT_ID, service credentials, Drive API and Viewer access.')
  process.exitCode = 1
}
