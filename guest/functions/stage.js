import { copyFileSync, mkdirSync, rmSync } from 'node:fs'

// The CLI can only upload files inside its source directory. Copy our production
// files explicitly so the sample gallery, test credentials and APK stay local.
const target = new URL('./runtime/', import.meta.url)
rmSync(target, { recursive: true, force: true })
mkdirSync(new URL('public/', target), { recursive: true })
for (const file of [
  'drive.js', 'pickup.js', 'server.js',
  'public/index.html', 'public/app.js', 'public/data.js', 'public/styles.css',
]) {
  copyFileSync(new URL('../' + file, import.meta.url), new URL(file, target))
}
