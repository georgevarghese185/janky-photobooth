const $ = id => document.getElementById(id);
const live = $('live');
// the prefix tells a viewfinder's stream from a controller's
const myId = 'vf-' + crypto.randomUUID();
let connectedAt = 0;
let seenSelf = false;
let takenOver = false;
let capturing = false;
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
    if (s.width && s.height) $('frame').style.setProperty('--ar', s.width / s.height);
    const banner = !s.cameraInForeground ? 'Open the Janky Photobooth app on the phone' : s.unavailableReason;
    $('banner').textContent = banner || '';
    $('banner').hidden = !banner;
    countdownEnd = s.countdownMs ? performance.now() + s.countdownMs : 0;
    if (s.capturing && !capturing) flash();
    capturing = s.capturing;
    $('hold').hidden = !capturing;
  } catch (e) {
    $('banner').textContent = 'Phone unreachable, retrying…';
    $('banner').hidden = false;
    countdownEnd = 0;
  }
  setTimeout(poll, 300);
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
