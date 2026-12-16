const $ = id => document.getElementById(id);
const live = $('live');
const myId = crypto.randomUUID();
let takenOver = false;
let seenSelf = false;

// ---- live preview and status ----

function connect() {
  takenOver = false;
  seenSelf = false;
  $('taken').hidden = true;
  live.hidden = false;
  live.src = '/stream?viewer=' + myId + '&t=' + Date.now();
}

live.onerror = () => {
  if (takenOver) return;
  live.hidden = true;
  setTimeout(() => { if (!takenOver) connect(); }, 2000);
};

const toLogin = () => location.replace('/login?next=/');

function showBanner(text) {
  $('banner').textContent = text || '';
  $('banner').hidden = !text;
}

async function poll() {
  try {
    const r = await fetch('/api/status', {cache: 'no-store'});
    if (r.status === 401) return toLogin(); // signed out: stop polling
    if (!r.ok) throw new Error(r.status);
    const s = await r.json();
    const st = s.stream;

    if (st.viewer === myId) {
      seenSelf = true;
    } else if (seenSelf && st.viewer && !takenOver) {
      // don't reconnect on our own, or two tablets would keep stealing the stream
      takenOver = true;
      live.removeAttribute('src');
      live.hidden = true;
      $('taken').hidden = false;
    }

    const streaming = !takenOver && st.bound && s.cameraInForeground;
    $('info').textContent = (streaming ? '● LIVE ' + st.fps.toFixed(1) + ' fps' : '○ not live')
      + ' · 🔋 ' + s.batteryPercent + '%'
      + (s.batteryTempC === null ? '' : ' · ' + s.batteryTempC.toFixed(1) + ' °C');
    live.style.transform = st.mirrored ? 'scaleX(-1)' : '';
    showBanner(!s.cameraInForeground ? 'Open the Janky Photobooth app on the phone' : st.unavailableReason);

    $('capture').classList.toggle('unavailable', !s.cameraInForeground);
    // another tablet may be the one capturing
    if (phase === 'idle') $('hold').hidden = !s.capturing;
    if (s.session && s.session.revision !== shownRevision) refreshSession();
  } catch (e) {
    $('info').textContent = '○ not live';
    showBanner('Phone unreachable, retrying…');
  }
  setTimeout(poll, 2000);
}

// ---- helpers ----

let toastTimer;
function toast(text) {
  $('toast').textContent = text;
  $('toast').hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { $('toast').hidden = true; }, 4000);
}

/** Sends a change to the phone. Toasts and returns false if it didn't work. */
async function send(method, url, fallback) {
  try {
    const r = await fetch(url, {method});
    if (r.ok) return true;
    if (r.status === 401) {
      toLogin();
      return false;
    }
    const body = await r.json().catch(() => null);
    toast((body && body.error) || r.statusText || fallback);
  } catch (e) {
    toast('Phone unreachable');
  }
  return false;
}

// Browsers only allow audio after a user gesture: the first beep is inside the capture tap
let audio;
function beep(freq, ms) {
  audio = audio || new (window.AudioContext || window.webkitAudioContext)();
  if (audio.state === 'suspended') audio.resume();
  const o = audio.createOscillator(), g = audio.createGain();
  o.frequency.value = freq;
  o.connect(g);
  g.connect(audio.destination);
  g.gain.setValueAtTime(0.4, audio.currentTime);
  g.gain.exponentialRampToValueAtTime(0.001, audio.currentTime + ms / 1000);
  o.start();
  o.stop(audio.currentTime + ms / 1000);
}

// ---- capture ----

let phase = 'idle'; // 'idle' | 'countdown' | 'capturing'
let countdownTimer;
let timerSeconds = 3;
const timerButtons = [...document.querySelectorAll('#timer button')];

function setTimer(seconds) {
  timerSeconds = seconds;
  timerButtons.forEach(b => b.classList.toggle('selected', Number(b.dataset.s) === seconds));
  localStorage.setItem('pb.timer', seconds);
}

function setPhase(next) {
  phase = next;
  timerButtons.forEach(b => { b.disabled = next !== 'idle'; });
  $('end').disabled = next !== 'idle';
  $('capture').disabled = next === 'capturing';
}

function showCount(n) {
  $('countdown').textContent = n;
  $('countdown').hidden = false;
  beep(880, 120);
}

function stopCountdown() {
  clearInterval(countdownTimer);
  $('countdown').hidden = true;
}

function onCapture() {
  if (phase === 'capturing') return;
  if (phase === 'countdown') {
    stopCountdown();
    setPhase('idle');
    return;
  }
  if (!timerSeconds) {
    shoot();
    return;
  }
  setPhase('countdown');
  let n = timerSeconds;
  showCount(n);
  countdownTimer = setInterval(() => {
    if (--n > 0) {
      showCount(n);
    } else {
      stopCountdown();
      shoot();
    }
  }, 1000);
}

async function shoot() {
  setPhase('capturing');
  beep(1320, 300);
  const flash = $('flash');
  flash.classList.remove('on');
  void flash.offsetWidth; // restarts the animation
  flash.classList.add('on');
  $('hold').hidden = false;
  try {
    if (await send('POST', '/api/capture', 'Capture failed')) refreshSession();
  } finally {
    $('hold').hidden = true;
    setPhase('idle');
  }
}

// ---- session strip and viewer ----

let shownRevision = null;
let latestRequest = 0;
let viewedId = null;

async function refreshSession() {
  const request = ++latestRequest;
  let data;
  try {
    const r = await fetch('/api/session', {cache: 'no-store'});
    if (!r.ok) return;
    data = await r.json();
  } catch (e) {
    return; // the next poll tries again
  }
  if (request !== latestRequest) return; // a newer answer is on its way
  shownRevision = data.revision;
  drawStrip(data.photos);
}

function drawStrip(photos) {
  const strip = $('strip');
  const scrollToEnd = () => { strip.scrollLeft = strip.scrollWidth; };
  // reuse the existing images so thumbs don't reload and flicker
  const shown = new Map([...strip.children].map(el => [el.dataset.id, el]));
  const ids = new Set(photos.map(p => p.id));
  shown.forEach((el, id) => { if (!ids.has(id)) el.remove(); });
  let added = false;
  for (const p of photos) {
    let thumb = shown.get(p.id);
    if (!thumb) {
      thumb = createThumb(p.id, scrollToEnd);
      strip.appendChild(thumb);
      added = true;
    }
    thumb.dataset.upload = p.upload || 'pending';
  }
  if (added) scrollToEnd();
  if (viewedId && !ids.has(viewedId)) closeViewer();
}

function createThumb(id, onload) {
  const thumb = document.createElement('div');
  thumb.className = 'thumb';
  thumb.dataset.id = id;
  thumb.onclick = () => openViewer(id);
  const img = document.createElement('img');
  img.loading = 'lazy';
  img.alt = 'Photo';
  img.onload = onload; // the width is only known now
  img.src = '/api/photos/' + id + '/thumb';
  const badge = document.createElement('span');
  badge.className = 'badge'; // upload state, drawn by CSS
  thumb.append(img, badge);
  return thumb;
}

function openViewer(id) {
  viewedId = id;
  $('full').src = '/api/photos/' + id;
  $('viewer').hidden = false;
}

function closeViewer() {
  viewedId = null;
  $('viewer').hidden = true;
  $('full').removeAttribute('src');
}

async function deleteViewed() {
  const id = viewedId;
  if (!id || !confirm('Delete this photo?')) return;
  if (await send('DELETE', '/api/photos/' + id, 'Delete failed')) {
    closeViewer();
    refreshSession();
  }
}

async function endSession() {
  if (!confirm('End this session? The strip will be cleared.')) return;
  if (await send('POST', '/api/session/end', 'Could not end the session')) refreshSession();
}

// ---- wiring ----

timerButtons.forEach(b => { b.onclick = () => setTimer(Number(b.dataset.s)); });
const saved = localStorage.getItem('pb.timer');
setTimer(['0', '2', '3', '5'].includes(saved) ? Number(saved) : 3);
$('capture').onclick = onCapture;
$('end').onclick = endSession;
$('delete').onclick = deleteViewed;
$('close').onclick = closeViewer;
$('viewer').onclick = e => { if (e.target === $('viewer') || e.target === $('full')) closeViewer(); };
$('take').onclick = connect;
$('fullscreen').onclick = () => document.documentElement.requestFullscreen();
document.onfullscreenchange = () => { $('fullscreen').hidden = !!document.fullscreenElement; };

connect();
refreshSession();
poll();
