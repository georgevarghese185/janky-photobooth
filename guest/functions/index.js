import { onRequest } from 'firebase-functions/v2/https'
import { defineString } from 'firebase-functions/params'
import { createHandler } from './runtime/server.js'
import { googleDrive } from './runtime/drive.js'

const reader = defineString('PHOTOBOOTH_DRIVE_READER')
const root = defineString('PHOTOBOOTH_ROOT_ID')
const previousRoot = defineString('PHOTOBOOTH_PREVIOUS_ROOT_ID', { default: '' })

// Anyone can load the shell. The handler requires the session's bearer key for
// every list and JPEG. Never give the browser access to the runtime identity.
let handler
export const guestPickup = onRequest({
  region: 'us-central1',
  serviceAccount: reader,
  invoker: 'public',
  minInstances: 0,
  maxInstances: 2,
  concurrency: 16,
  memory: '256MiB',
  cpu: 1,
  timeoutSeconds: 60,
  cors: false,
}, (request, response) => {
  if (!handler) {
    const roots = [root.value()]
    const previous = previousRoot.value()
    if (previous) roots.push(previous)
    handler = createHandler(googleDrive(), roots)
  }
  return handler(request, response)
})
