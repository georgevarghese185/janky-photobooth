import { sample, getSet, getPhoto } from './data.js'

const $ = selector => document.querySelector(selector)
const apple = /iPhone|iPod|iPad/.test(navigator.userAgent) ||
  (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1)
const android = /Android/.test(navigator.userAgent)
const pageSize = 6 // Bound the number of full-resolution images in memory.
const gallery = $('#gallery')
const hint = $('#hint')
const primary = $('#save')
const details = $('details')
const dialog = $('dialog')
let names = []
let start = 0
let items = []

// Keep the next step high enough to see over the iPhone share sheet. It must be
// visible before the tap, since iOS can snapshot the page as soon as share() runs.
const iphone = apple && !!navigator.share && !!navigator.canShare
if (iphone) {
  document.body.classList.add('ios')
  $('#iphone').hidden = false
  $('#iphone').prepend(primary)
  primary.setAttribute('aria-describedby', 'guide')
}
const saveAction = count => count === 1 ? 'Save Image' : 'Save ' + count + ' Images'

function canShare(selection) {
  if (!apple || !navigator.share || !navigator.canShare) return false
  try {
    return navigator.canShare({ files: selection.map(item => item.file) })
  } catch {
    return false
  }
}

function howToSave(selection) {
  if (canShare(selection)) {
    const action = saveAction(selection.length)
    return 'In the next menu, tap “' + action + '”. You may need to scroll down.'
  }
  if (apple) return 'Open a photo, then touch and hold it to save it to Photos.'
  if (selection.length === 1) return 'Look for your photo in Downloads.'
  return 'If asked to download multiple files, tap “Allow”.'
}

// ---- full-screen photo: swipe to the next one, pinch or double-tap to zoom ----

const stage = $('#stage')
const slideMs = 230
const maxZoom = 5
const pointers = new Map() // fingers on the photo, by pointerId
const zoom = { scale: 1, x: 0, y: 0 }
let slides = [$('#before'), $('#full'), $('#after')]
let viewed = null
let swipe = null // where a one-finger swipe started
let sliding = 0
let lastTap = null
let turning = false // loading the next group of photos

const ready = () => items.filter(item => item.file)
const beside = by => ready()[ready().indexOf(viewed) + by]
/** Whether there's anything that way, in this group or another. */
const more = by => !!beside(by) || (by < 0 ? start > 0 : start + items.length < names.length)

function fill(img, item) {
  if (!item) img.removeAttribute('src')
  else if (img.src !== item.url) img.src = item.url
}

function draw(drag = 0) {
  slides[0].style.transform = 'translateX(calc(-100% - 16px + ' + drag + 'px))'
  slides[1].style.transform = 'translate(' + (zoom.x + drag) + 'px, ' + zoom.y + 'px) scale(' + zoom.scale + ')'
  slides[2].style.transform = 'translateX(calc(100% + 16px + ' + drag + 'px))'
}

function showPhoto(item) {
  viewed = item
  swipe = null
  Object.assign(zoom, { scale: 1, x: 0, y: 0 })
  for (const img of slides) img.style.transition = ''
  ;['before', 'full', 'after'].forEach((id, i) => { slides[i].id = id })
  fill(slides[0], beside(-1))
  fill(slides[1], item)
  fill(slides[2], beside(1))
  draw()
  $('#photo-title').textContent = 'Photo ' + (item.index + 1) + ' of ' + names.length
  slides[0].alt = slides[2].alt = ''
  slides[1].alt = $('#photo-title').textContent
  $('#back').hidden = !more(-1)
  $('#forward').hidden = !more(1)
  const single = $('#single')
  single.hidden = apple && !canShare([item])
  $('#single-hint').textContent = single.hidden
    ? 'Touch and hold this photo, then choose Save to Photos or Add to Photos.'
    : howToSave([item])
  single.onclick = () => save([item], $('#single-hint'))
  if (dialog.open) return
  if (typeof dialog.showModal === 'function') dialog.showModal()
  else window.open(item.url, '_blank', 'noopener')
}

/** Slides the photos into place from wherever the finger left them. */
function slide(by) {
  const width = stage.clientWidth + 16
  for (const img of slides) img.style.transition = 'transform ' + slideMs + 'ms ease-out'
  draw(-by * width)
  sliding = setTimeout(() => settle(by), slideMs)
}

function settle(by) {
  clearTimeout(sliding)
  sliding = 0
  const next = by && beside(by)
  if (!next) return showPhoto(viewed)
  // reuse the image that slid in, so nothing has to be decoded again
  if (by > 0) slides.push(slides.shift())
  else slides.unshift(slides.pop())
  showPhoto(next)
}

/** To the next photo, also across groups. Only one group is kept in memory. */
async function step(by) {
  if (sliding || turning || !viewed) return
  if (beside(by)) {
    Object.assign(zoom, { scale: 1, x: 0, y: 0 })
    return slide(by)
  }
  if (!more(by)) return slide(0)
  turning = true
  $('#photo-title').textContent = 'Loading…'
  for (const img of slides) img.removeAttribute('src')
  draw()
  await page(by < 0 ? start - pageSize : start + pageSize)
  turning = false
  if (!dialog.open) return
  const next = by < 0 ? ready().at(-1) : ready()[0]
  if (next) showPhoto(next)
  else dialog.close()
}

function clampZoom() {
  const img = slides[1]
  const fit = Math.min(img.clientWidth / img.naturalWidth, img.clientHeight / img.naturalHeight) || 0
  const limit = (natural, box) => Math.max(0, (natural * fit * zoom.scale - box) / 2)
  const x = limit(img.naturalWidth, img.clientWidth)
  const y = limit(img.naturalHeight, img.clientHeight)
  zoom.x = Math.min(x, Math.max(-x, zoom.x))
  zoom.y = Math.min(y, Math.max(-y, zoom.y))
}

const fromCentre = (x, y) => {
  const box = stage.getBoundingClientRect()
  return { x: x - box.left - box.width / 2, y: y - box.top - box.height / 2 }
}

/** Zooms so the spot that was at `before` ends up at `after`. */
function zoomTo(scale, before, after = before) {
  scale = Math.min(maxZoom, Math.max(1, scale))
  const ratio = scale / zoom.scale
  zoom.x = after.x - (before.x - zoom.x) * ratio
  zoom.y = after.y - (before.y - zoom.y) * ratio
  zoom.scale = scale
  clampZoom()
  draw()
}

function pinch() {
  const [a, b] = [...pointers.values()]
  return { ...fromCentre((a.x + b.x) / 2, (a.y + b.y) / 2), apart: Math.hypot(a.x - b.x, a.y - b.y) || 1 }
}

stage.onpointerdown = event => {
  if (event.button || turning || event.target.closest('button')) return
  if (sliding) {
    // a quick second swipe doesn't wait for the first to finish
    const shift = new DOMMatrix(getComputedStyle(slides[1]).transform).m41
    settle(Math.abs(shift) < stage.clientWidth / 8 ? 0 : -Math.sign(shift))
  }
  try { stage.setPointerCapture(event.pointerId) } catch { /* the finger is already up */ }
  pointers.set(event.pointerId, { x: event.clientX, y: event.clientY })
  swipe = pointers.size === 1 && zoom.scale === 1 ? { x: event.clientX, y: event.clientY } : null
  if (pointers.size > 1) {
    lastTap = null
    draw()
  }
}

const pulled = x => {
  const distance = x - swipe.x
  return more(distance > 0 ? -1 : 1) ? distance : distance / 3 // resists at both ends
}

stage.onpointermove = event => {
  const last = pointers.get(event.pointerId)
  if (!last) return
  const before = pointers.size === 2 && pinch()
  const now = { x: event.clientX, y: event.clientY }
  pointers.set(event.pointerId, now)
  if (before) {
    const after = pinch()
    zoomTo(zoom.scale * after.apart / before.apart, before, after)
  } else if (swipe) draw(pulled(event.clientX))
  else if (zoom.scale > 1 && pointers.size === 1) {
    zoom.x += now.x - last.x
    zoom.y += now.y - last.y
    clampZoom()
    draw()
  }
}

stage.onpointerup = stage.onpointercancel = event => {
  if (!pointers.delete(event.pointerId)) return
  const from = swipe
  swipe = null
  if (event.type === 'pointercancel') return from ? slide(0) : undefined
  const dx = from ? event.clientX - from.x : 0
  const dy = from ? event.clientY - from.y : 0
  if (Math.abs(dx) >= 45 && Math.abs(dx) > Math.abs(dy)) return void step(dx < 0 ? 1 : -1)
  if (from && Math.abs(dx) > 8) return slide(0)
  if (pointers.size) return
  draw()
  const quick = lastTap && event.timeStamp - lastTap.time < 300 &&
    Math.hypot(event.clientX - lastTap.x, event.clientY - lastTap.y) < 30
  lastTap = quick ? null : { time: event.timeStamp, x: event.clientX, y: event.clientY }
  if (quick) zoomTo(zoom.scale > 1 ? 1 : 2.5, fromCentre(event.clientX, event.clientY))
}

$('#back').onclick = () => step(-1)
$('#forward').onclick = () => step(1)
dialog.onkeydown = event => {
  if (event.key === 'ArrowLeft') step(-1)
  if (event.key === 'ArrowRight') step(1)
}
$('#close').onclick = () => dialog.close()
dialog.onclose = () => {
  clearTimeout(sliding)
  sliding = 0
  viewed = null
  pointers.clear()
  for (const img of slides) img.removeAttribute('src')
}

function showSingles() {
  details.open = true
  details.scrollIntoView({ block: 'nearest' })
}

// No network or asynchronous work before invoking the native share sheet.
function save(selection, message) {
  if (canShare(selection)) {
    const onError = error => {
      if (error.name === 'AbortError') {
        message.hidden = false
        message.textContent = 'Menu closed. Tap Save to try again.'
      } else if (selection.length === 1) {
        if (!dialog.open) showPhoto(selection[0])
        $('#single-hint').textContent = 'Touch and hold the photo to save it to Photos.'
      } else {
        message.hidden = false
        message.textContent = 'Try saving one photo at a time below.'
        showSingles()
      }
    }
    try {
      navigator.share({ files: selection.map(item => item.file) }).then(() => {
        message.hidden = false
        message.textContent = 'Check Photos for your pictures. You can try again here.'
      }, onError)
    } catch (error) {
      onError(error)
    }
    return
  }
  if (apple) {
    if (selection.length === 1) showPhoto(selection[0])
    else showSingles()
    return
  }
  for (const { file, url } of selection) {
    const link = document.createElement('a')
    link.href = url
    link.download = file.name
    document.body.append(link)
    link.click()
    link.remove()
  }
  message.textContent = android ? 'Check Gallery or Downloads.' : 'Check your Downloads folder.'
  if (selection.length > 1) message.textContent += ' Only got one? Tap “Having trouble?” below.'
}

function action(label, handler) {
  primary.hidden = false
  primary.disabled = !handler
  primary.onclick = handler
  $('#save span').textContent = label
}

function stop(title, reason, retry = false) {
  $('h1').textContent = title
  $('#caption').textContent = ''
  hint.textContent = reason
  if (retry) action('Try again', () => location.reload())
  else primary.hidden = true
}

function makeTile(index) {
  const tile = document.createElement('button')
  tile.type = 'button'
  tile.disabled = true
  tile.className = 'tile'
  tile.setAttribute('aria-label', 'Open photo ' + (index + 1))
  tile.textContent = 'Loading…'
  gallery.append(tile)
  return { index, tile }
}

async function loadItem(item) {
  if (item.file) return
  const { index, tile } = item
  tile.textContent = 'Loading…'
  try {
    const blob = await getPhoto(index)
    if (!blob.size || blob.type.split(';')[0] !== 'image/jpeg') throw new Error('Invalid photo')
    const file = new File([blob], names[index], { type: 'image/jpeg' })
    const url = URL.createObjectURL(file)
    const img = new Image()
    img.alt = ''
    img.src = url
    try {
      await img.decode()
    } catch (error) {
      URL.revokeObjectURL(url)
      throw error
    }
    item.file = file
    item.url = url
    tile.innerHTML = '<svg aria-hidden="true"><use href="#expand"/></svg>'
    tile.prepend(img)
    tile.disabled = false
    tile.onclick = () => showPhoto(item)
  } catch (error) {
    item.error = error.message
    tile.textContent = 'Unavailable'
  }
}

async function prepare() {
  const count = items.length
  const last = start + count
  const grouped = count < names.length
  const progress = () => action('Preparing ' + items.filter(item => item.file).length + ' of ' + count)
  $('#guide').hidden = true
  hint.hidden = false
  hint.textContent = 'Getting your photos ready…'
  $('#prev').disabled = $('#next').disabled = true
  $('nav').hidden = !grouped
  progress()
  await Promise.all(items.map(async item => {
    await loadItem(item)
    progress()
  }))
  const ready = items.filter(item => item.file)
  $('#prev').disabled = !start
  $('#next').disabled = last >= names.length
  $('#singles').replaceChildren()
  for (const item of ready) {
    const button = document.createElement('button')
    button.type = 'button'
    button.textContent = (apple && !canShare([item]) ? 'Open' : 'Save') + ' photo ' + (item.index + 1)
    button.onclick = () => save([item], hint)
    $('#singles').append(button)
  }
  details.hidden = !ready.length
  $('#help').textContent = apple
    ? 'Tap a photo above to open it. Touch and hold the full photo to save it to Photos.'
    : 'Save any missing photos one at a time. Check Downloads if you don’t see them in your gallery.'
  if (ready.length < count) {
    if (items.some(item => !item.file && item.error === '410')) {
      hint.textContent = 'This link has expired. Ask the host for your photos.'
      primary.hidden = true
      return
    }
    hint.textContent = ready.length + ' of ' + count + ' ready. Check your connection and try again.'
    action('Retry missing photos', prepare)
    return
  }
  hint.textContent = howToSave(items)
  const label = count === 1 ? 'Save photo' : grouped ? 'Save photos ' + (start + 1) + '–' + last : 'Save all ' + count + ' photos'
  const manual = apple && !canShare(items)
  if (iphone && !manual) {
    $('#targetAction').textContent = saveAction(count)
    $('#guide').hidden = false
    hint.hidden = true
  }
  action(manual ? (count === 1 ? 'Open photo' : 'Save one at a time') : label, () => save(items, hint))
  details.open = manual && count > 1
}

function page(offset) {
  for (const item of items) if (item.url) URL.revokeObjectURL(item.url)
  start = offset
  gallery.replaceChildren()
  details.hidden = true
  details.open = false
  items = names.slice(offset, offset + pageSize).map((_, i) => makeTile(offset + i))
  const total = names.length
  $('#caption').textContent = total > pageSize
    ? items.length === 1 ? 'Photo ' + total + ' of ' + total
      : 'Photos ' + (offset + 1) + '–' + (offset + items.length) + ' of ' + total + ' · Save one group at a time'
    : 'Tap a photo to see it full size'
  if (iphone && offset !== 0) primary.scrollIntoView({ block: 'nearest' })
  return prepare()
}

$('#prev').onclick = () => page(start - pageSize)
$('#next').onclick = () => page(start + pageSize)
$('footer').hidden = !sample

async function init() {
  try {
    names = (await getSet()).filenames
    if (!names.length) return stop('No photos yet', 'Ask the host to check your session.')
    if (names.length === 1) $('h1 em').textContent = 'photo'
    await page(0)
  } catch (error) {
    if (error.message === '410') stop('Link expired', 'Ask the host for your photos.')
    else if (error.message === '404') stop('Link unavailable', 'Scan the code again or ask the host for help.')
    else stop('Couldn’t load photos', 'Check your internet connection and try again.', true)
  }
}
init()
