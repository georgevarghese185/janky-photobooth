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
    const upload = s.upload || {};
    $('endingHint').textContent =
      upload.state === 'waiting_for_drive' ? 'Waiting for Google Drive…' :
      upload.state === 'retrying' ? 'Connection trouble, still trying…' : '';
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
  // the share screen covers the button, but just in case
  if (phase === 'capturing' || sessionState !== 'active') return;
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
  drawSession(data);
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

// ---- ending and sharing ----

let sessionState = 'active';
let shownShareId = null; // the session whose QR code is on screen
let shownNotice = null;
let againTimer, noticeTimer;

function drawSession(data) {
  sessionState = data.state || 'active';
  const active = sessionState === 'active';
  $('end').hidden = !active || data.photos.length === 0;
  if (!active) {
    closeViewer();
    // another tablet ended the session
    if (phase === 'countdown') {
      stopCountdown();
      setPhase('idle');
    }
  }
  $('share').hidden = active;
  $('ending').hidden = sessionState !== 'ending';
  $('shared').hidden = sessionState !== 'shared';

  if (sessionState === 'ending') {
    const left = data.share.left;
    $('left').textContent = left > 0 ? left + (left === 1 ? ' photo' : ' photos') + ' to go' : 'Almost done…';
  } else if (sessionState === 'shared') {
    const failed = data.share.failed;
    $('sharedWarning').textContent = failed
      ? failed + (failed === 1 ? ' photo' : ' photos') + " couldn't be uploaded." : '';
    if (shownShareId !== data.id) {
      shownShareId = data.id;
      $('shareQr').src = '/api/session/share-qr.svg?s=' + encodeURIComponent(data.id);
      lockAgain();
    }
  } else {
    shownShareId = null;
    clearInterval(againTimer);
  }

  if (data.notice && data.notice.text + data.id !== shownNotice) {
    shownNotice = data.notice.text + data.id;
    $('notice').textContent = data.notice.text;
    $('notice').hidden = false;
    clearTimeout(noticeTimer);
    noticeTimer = setTimeout(() => { $('notice').hidden = true; }, data.notice.remainingMs);
  }
}

/** Gives guests time to photograph the QR code before the button works. */
function lockAgain() {
  const button = $('again');
  let n = 10;
  const tick = () => {
    button.disabled = n > 0;
    button.textContent = n > 0 ? "Let's go again (" + n + ')' : "Let's go again";
    if (n-- <= 0) clearInterval(againTimer);
  };
  clearInterval(againTimer);
  tick();
  againTimer = setInterval(tick, 1000);
}

async function again() {
  $('again').disabled = true;
  if (await send('POST', '/api/session/next', 'Could not start a new session')) refreshSession();
  else $('again').disabled = false;
}

async function endSession() {
  if (!confirm('End this session and get the link to your photos?')) return;
  if (await send('POST', '/api/session/end', 'Could not end the session')) refreshSession();
}

// ---- wiring ----

timerButtons.forEach(b => { b.onclick = () => setTimer(Number(b.dataset.s)); });
const saved = localStorage.getItem('pb.timer');
setTimer(['0', '2', '3', '5'].includes(saved) ? Number(saved) : 3);
$('capture').onclick = onCapture;
$('end').onclick = endSession;
$('again').onclick = again;
$('notice').onclick = () => { $('notice').hidden = true; };
$('delete').onclick = deleteViewed;
$('close').onclick = closeViewer;
$('viewer').onclick = e => { if (e.target === $('viewer') || e.target === $('full')) closeViewer(); };
$('take').onclick = connect;
$('fullscreen').onclick = () => document.documentElement.requestFullscreen();
document.onfullscreenchange = () => { $('fullscreen').hidden = !!document.fullscreenElement; };

connect();
refreshSession();
poll();
