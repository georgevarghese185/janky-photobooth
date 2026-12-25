import { readFileSync } from 'node:fs'
import { createApp } from '../server.js'
import { fixture, rootId, key, manifest } from './fixture.js'

const images = manifest.files.map((_, i) =>
  readFileSync(new URL('../dist/samples/' + (i + 1) + '.jpg', import.meta.url)))
const port = Number(process.env.PORT || 8081)
createApp(fixture(images), rootId).listen(port, '127.0.0.1', () => {
  console.log('Sample only. Visit http://127.0.0.1:' + port + '/p#' + key)
})
