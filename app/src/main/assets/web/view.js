const $ = id => document.getElementById(id);
const live = $('live');
// the prefix tells a viewfinder's stream from a controller's
const myId = 'vf-' + crypto.randomUUID();
let connectedAt = 0;
let seenSelf = false;
let takenOver = false;
let shots = null; // unknown until the first poll
let countdownEnd = 0; // on performance.now()'s clock
let closed = false;

function connect() {
  takenOver = false;
  seenSelf = false;
  connectedAt = performance.now();
  $('taken').hidden = true;
  live.hidden = false;
  live.src = '/stream?viewer=' + myId + '&t=' + Date.now();
}

live.onerror = () => { live.hidden = true; }; // the poll reconnects

function follow(viewer) {
  if (takenOver) return;
  if (viewer === myId && !live.hidden) {
    seenSelf = true;
    return;
  }
  if (seenSelf && viewer && viewer !== myId && viewer.startsWith('vf-')) {
    // don't reconnect on our own, or two viewfinders would keep stealing the stream
    takenOver = true;
    live.removeAttribute('src');
    live.hidden = true;
    $('taken').hidden = false;
  } else if (performance.now() - connectedAt > 2000) {
    // first load, a dropped stream, or the controller took it while we were away
    connect();
  }
}

/** Also the heartbeat: the controller drops its preview while this keeps arriving. */
async function poll() {
  if (closed) return;
  try {
    const r = await fetch('/api/view', {cache: 'no-store'});
    if (r.status === 401) return location.replace('/login?next=/view');
    if (!r.ok) throw new Error(r.status);
    const s = await r.json();
    follow(s.viewer);
    showMirrored(s.mirrored, s.frameMirrored);
    showFrame(s.frame, s.width, s.height);
    const banner = !s.cameraInForeground ? 'Open the Photobooth app on the phone' : s.unavailableReason;
    $('banner').textContent = banner || '';
    $('banner').hidden = !banner;
    countdownEnd = s.countdownMs ? performance.now() + s.countdownMs : 0;
    if (shots !== null && s.shots > shots) flash();
    shots = s.shots;
    $('hold').hidden = !s.holdStill;
    showGallery(s.gallery);
    if (s.revision !== shownRevision) refreshSession();
  } catch (e) {
    $('banner').textContent = 'Phone unreachable, retrying…';
    $('banner').hidden = false;
    countdownEnd = 0;
  }
  setTimeout(poll, 300);
}

// ---- what the controller is showing: its gallery, the upload progress, the QR code ----

let shownRevision = null;
let shownShareId = null;
let galleryId = null;

function showGallery(id) {
  if (id === galleryId) return;
  galleryId = id;
  $('gallery').hidden = !id;
  const img = new Image(); // the old one would keep showing its photo while the next one loads
  img.id = 'full';
  if (id) {
    img.style.backgroundImage = 'url("/api/photos/' + id + '/thumb")';
    img.src = '/api/photos/' + id;
  }
  $('full').replaceWith(img);
}

async function refreshSession() {
  let data;
  try {
    const r = await fetch('/api/session', {cache: 'no-store'});
    if (!r.ok) return;
    data = await r.json();
  } catch (e) {
    return; // the next poll tries again
  }
  shownRevision = data.revision;
  const state = data.state || 'active';
  document.body.dataset.screen = state === 'active' ? 'booth' : state;
  const photos = data.photos;
  const done = photos.filter(p => p.upload === 'done').length;
  if (state === 'ending') {
    const left = photos.length - done - photos.filter(p => p.upload === 'failed').length;
    $('left').textContent = left > 0
      ? 'Hang tight! Waiting for ' + left + ' remaining ' + (left === 1 ? 'photo' : 'photos')
        + ' to upload before your QR code is ready.'
      : 'Almost done…';
    $('uploaded').textContent = done + ' of ' + photos.length + ' uploaded';
    $('fill').style.width = (photos.length ? 100 * done / photos.length : 0) + '%';
  }
  if (state === 'shared') {
    const all = done === photos.length;
    $('sharedCount').textContent = !all ? done + ' of ' + photos.length + ' photos uploaded'
      : photos.length === 1 ? 'Your photo is uploaded' : 'All ' + photos.length + ' photos uploaded';
    $('sharedCount').classList.toggle('partial', !all);
    const pickup = data.share?.mode === 'pickup';
    $('shareInstruction').textContent = pickup
      ? 'Scan with your camera and tap Save.'
      : 'Scan with your camera to open your Google Drive folder.';
    $('iphoneHelp').hidden = !pickup;
    const action = done === 1 ? 'Save Image' : done <= 6 ? 'Save ' + done + ' Images' : 'Save Images';
    $('iphoneHelp').textContent = 'On iPhone, choose “' + action + '” in the menu.';
    $('shareDetail').textContent = !all ? 'Ask the host for any missing photos.'
      : pickup ? 'Everyone can scan. Link expires ' + new Date(data.share.expiresAt).toLocaleString() + '.'
      : 'Everyone in your group can scan this code.';
    if (shownShareId !== data.id) {
      shownShareId = data.id;
      $('shareQr').src = '/api/session/share-qr.svg?s=' + encodeURIComponent(data.id);
    }
  } else {
    shownShareId = null;
  }
}

function flash() {
  const flash = $('flash');
  flash.classList.remove('on');
  void flash.offsetWidth; // restarts the animation
  flash.classList.add('on');
}

setInterval(() => {
  const left = countdownEnd - performance.now();
  $('countdown').hidden = !(countdownEnd && left > 0);
  if (left > 0) $('countdown').textContent = Math.ceil(left / 1000);
}, 100);

/** Keeps the screen on, where the browser allows it. */
function stayAwake() {
  if (navigator.wakeLock) navigator.wakeLock.request('screen').catch(() => {});
}

document.addEventListener('visibilitychange', () => { if (!document.hidden) stayAwake(); });
// hand the preview back to the controller right away
addEventListener('pagehide', () => {
  closed = true;
  fetch('/api/view', {method: 'DELETE', keepalive: true}).catch(() => {});
});
addEventListener('pageshow', e => {
  if (!e.persisted) return;
  closed = false;
  connectedAt = 0;
  poll();
});

$('take').onclick = connect;
$('fullscreen').onclick = () => document.documentElement.requestFullscreen();
document.onfullscreenchange = () => { $('fullscreen').hidden = !!document.fullscreenElement; };

stayAwake();
poll();
