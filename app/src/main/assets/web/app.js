const $ = id => document.getElementById(id);
const live = $('live');
const myId = crypto.randomUUID();
let takenOver = false;
let seenSelf = false;
let split = null; // whether a viewfinder screen is connected; null until the phone says

// ---- live preview and status ----

function connect() {
  takenOver = false;
  seenSelf = false;
  $('taken').hidden = true;
  live.hidden = false;
  live.src = '/stream?viewer=' + myId + '&t=' + Date.now();
}

live.onerror = () => {
  if (takenOver || split) return;
  live.hidden = true;
  setTimeout(() => { if (!takenOver && !split) connect(); }, 2000);
};

/** With a viewfinder screen, this one is just the controls and leaves it the preview. */
function setSplit(on) {
  split = on;
  document.body.classList.toggle('split', on);
  if (on && viewedId) shareGallery(viewedId);
  if (!on) return connect();
  takenOver = false;
  $('taken').hidden = true;
  live.removeAttribute('src');
  live.hidden = true;
}

/** Fills the space around the preview with a soft glow of its colours. */
function drawAmbient() {
  if (split || (screen !== 'booth' && screen !== 'welcome') || document.hidden || !live.naturalWidth) return;
  const canvas = $('ambient');
  canvas.getContext('2d').drawImage(live, 0, 0, canvas.width, canvas.height);
}

const toLogin = () => location.replace('/login?next=/');

function showBanner(text) {
  $('banner').textContent = text || '';
  $('banner').hidden = !text;
}

let build = null;
let kiosk = null;
let misses = 0;

const onOpenScreen = () => screen === 'loading' || screen === 'welcome' || screen === 'booth' && !viewedId;

/** A calm full screen while the camera is away. Never over a QR code or a photo that still works. */
function showAway(text) {
  const show = !!text && onOpenScreen() && phase === 'idle';
  if (show) $('awayText').textContent = text;
  $('away').hidden = !show;
}

function showHeadline(text) {
  for (const h of document.querySelectorAll('#welcome h1, #slides h1')) {
    if (h.textContent !== text) h.textContent = text;
    h.classList.toggle('long', text.length > 22);
  }
}

async function poll() {
  try {
    const r = await fetch('/api/status', {cache: 'no-store'});
    if (r.status === 401) return toLogin(); // signed out: stop polling
    if (!r.ok) throw new Error(r.status);
    const s = await r.json();
    const st = s.stream;

    if (!!s.viewfinder !== split) {
      setSplit(!!s.viewfinder);
    } else if (split) {
      // the viewfinder has the preview
    } else if (st.viewer === myId) {
      seenSelf = true;
    } else if (seenSelf && st.viewer && !takenOver) {
      // don't reconnect on our own, or two tablets would keep stealing the stream
      takenOver = true;
      live.removeAttribute('src');
      live.hidden = true;
      $('taken').hidden = false;
    }

    if (split && viewedId) shareGallery(viewedId); // keeps it up there while this stays open
    showFilters(s.filters, s.filter);
    showMirrored(st.mirrored, st.frameMirrored);
    if (s.headline) showHeadline(s.headline);
    // the phone's app was updated: get its new pages
    if (build && s.build !== build && phase === 'idle') return location.reload();
    build = s.build;
    showFrame(s.frame, st.width, st.height);
    $('logo').hidden = !s.frame || !$('logo').width;
    placeLogo(st.frameMirrored);
    misses = 0;
    showAway(s.cameraInForeground ? '' : 'Host: open the booth app on the camera phone.');
    if (s.kiosk !== kiosk) { // the tablet app pins itself; elsewhere nothing happens
      kiosk = s.kiosk;
      window.BoothApp?.setKiosk?.(!!kiosk);
    }
    showBanner(st.unavailableReason || (screen === 'welcome' && s.driveConnected === false
        ? 'Google Drive isn’t connected. Open Booth setup on the phone.' : ''));

    $('host').classList.toggle('alert', boothParts(s, true).some(p => !p.ok));
    $('capture').classList.toggle('unavailable', !s.cameraInForeground);
    // another tablet may be the one capturing
    if (phase === 'idle') $('hold').hidden = !s.capturing;
    if (s.session && s.session.revision !== shownRevision) refreshSession();
    const upload = s.upload || {};
    $('endingHint').textContent =
      upload.state === 'waiting_for_drive' ? 'Waiting for Google Drive…' :
      upload.state === 'retrying' ? 'Connection trouble, still trying…' :
      'Your QR code will appear automatically once all photos finish uploading';
  } catch (e) {
    // one missed answer is only a Wi-Fi hiccup, so guests don't hear about it
    if (++misses >= 2) {
      showAway('The camera is reconnecting. This usually takes a few seconds.');
      if (!onOpenScreen()) showBanner('Reconnecting…');
    }
  }
  setTimeout(poll, 2000);
}

// ---- filters ----

let filterList = '';

let filterId = null;

/** The phone owns the choice, so every screen shows what it reports. */
function showFilters(list, current) {
  const box = $('filters');
  if (!list) return;
  $('filterCard').hidden = !list.length;
  if (!list.length) {
    filterList = '';
    box.hidden = true;
    return;
  }
  const key = list.map(f => f.id).join();
  if (key !== filterList) {
    filterList = key;
    let group = '';
    box.replaceChildren(...list.flatMap(f => {
      const b = filterButton(f);
      b.setAttribute('role', 'radio');
      if (!f.group || f.group === group) return b;
      group = f.group;
      const heading = document.createElement('h2');
      heading.innerHTML = icon({Pretty: 'i-heart', Lighting: 'i-sun', Funny: 'i-smile'}[group] || 'i-filter');
      heading.append(group);
      return [heading, b];
    }));
    $('quick').replaceChildren(...Object.keys(QUICK).filter(id => list.some(f => f.id === id)).map(id => filterButton({id, name: QUICK[id]})));
  }
  markFilter(current);
  filterButtons().forEach(b => { b.disabled = phase !== 'idle'; });
}

/** The ones on the camera screen itself, a taste of each section, with names that fit there. */
const QUICK = {flowers: 'Flowers', rings: 'Rings', dreamy: 'Dreamy', hearts: 'Hearts', golden: 'Golden', hat: 'Party hat'};
const filterButtons = () => document.querySelectorAll('#filters button, #quick button');

/** A picture of what the filter does, on a drawn guest, and its name. */
function filterButton(f) {
  const b = document.createElement('button');
  if (f.id !== 'none') {
    const picture = new Image();
    picture.src = '/filters/' + f.id + '.webp';
    picture.alt = '';
    b.append(picture);
  }
  const name = document.createElement('span');
  name.textContent = f.id === 'none' ? 'No filter' : f.name;
  b.append(name);
  b.dataset.id = f.id;
  // on the camera screen, a second tap takes it off again
  b.onclick = () => setFilter(f.id === filterId && b.parentElement.id === 'quick' ? 'none' : f.id);
  return b;
}

function markFilter(id) {
  filterId = id;
  filterButtons().forEach(b => {
    const on = b.dataset.id === id;
    b.classList.toggle('selected', on);
    b.setAttribute(b.parentElement.id === 'quick' ? 'aria-pressed' : 'aria-checked', on);
  });
  const name = $('filters').querySelector(`[data-id="${id}"]`)?.textContent || '';
  $('filterName').textContent = name;
  const on = id !== 'none' && !!name;
  $('filterName').hidden = !on;
  $('noFilter').hidden = !on; // takes the heading's place
  $('filterCard').classList.toggle('on', on);
}

function toggleFilters(open) {
  if (open === undefined) open = $('filters').hidden;
  $('filters').hidden = !open || !filterList;
  $('filterBtn').setAttribute('aria-expanded', !$('filters').hidden);
}

async function setFilter(id) {
  if (phase !== 'idle' || id === filterId) return;
  if (await send('POST', '/api/filter/' + id, 'Could not change the filter')) markFilter(id);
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
function unlockAudio() {
  audio = audio || new (window.AudioContext || window.webkitAudioContext)();
  if (audio.state === 'suspended') audio.resume();
}

function beep(freq, ms) {
  unlockAudio();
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
  filterButtons().forEach(b => { b.disabled = next !== 'idle'; });
  $('filterBtn').disabled = $('noFilter').disabled = next !== 'idle';
  if (next !== 'idle') toggleFilters(false);
  $('end').disabled = next !== 'idle';
  $('startOver').disabled = next === 'capturing'; // a countdown just gets cancelled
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

/** Lets the viewfinder screen show the countdown. It only matters there, so errors are ignored. */
function shareCountdown(seconds) {
  fetch('/api/countdown' + (seconds ? '/' + seconds : ''), {method: seconds ? 'POST' : 'DELETE'})
    .catch(() => {});
}

function onCapture() {
  if (phase === 'capturing' || screen !== 'booth') return;
  if (phase === 'countdown') {
    stopCountdown();
    shareCountdown(0);
    setPhase('idle');
    return;
  }
  unlockAudio(); // with no timer, the first beep comes long after this tap
  if (!timerSeconds) {
    shoot();
    return;
  }
  setPhase('countdown');
  let n = timerSeconds;
  shareCountdown(n);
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

/** How many photos the camera has taken for the tablet. Null if the phone can't say. */
async function shotCount() {
  try {
    const r = await fetch('/api/capture', {cache: 'no-store'});
    return r.ok ? (await r.json()).shots : null;
  } catch (e) {
    return null;
  }
}

/** Says "hold still" until the phone has really taken the picture, which focusing can delay. */
async function shoot() {
  setPhase('capturing');
  $('hold').hidden = false;
  const before = photos.length; // taken before sending: the status poll can add the photo first
  let taken = false;
  let saved = null;
  const onTaken = () => {
    if (taken) return;
    taken = true;
    $('hold').hidden = true;
    showLook(snapPreview());
    beep(1320, 300);
    const flash = $('flash');
    flash.classList.remove('on');
    void flash.offsetWidth; // restarts the animation
    flash.classList.add('on');
  };
  try {
    const shots = await shotCount();
    let answered = false;
    const request = send('POST', '/api/capture', 'Capture failed').finally(() => { answered = true; });
    // the request only answers once the photo is saved, so ask about the shutter meanwhile
    while (shots !== null && !answered && !taken) {
      await new Promise(resolve => setTimeout(resolve, 100));
      if (await shotCount() > shots) onTaken();
    }
    if (await request) {
      onTaken(); // in case the answer beat the check
      await refreshSession();
      saved = photos.length > before && photos[photos.length - 1].id;
    }
  } finally {
    $('hold').hidden = true;
    setPhase('idle');
    finishLook(saved);
  }
}

/**
 * The part of the photo frame that holds its logo, in the picture's own pixels: everything on it, or
 * the biggest piece if the frame has things all around. Null if it's one big border.
 */
function findLogo(img) {
  const cell = 8, cols = 40, w = cols * cell;
  const rows = Math.max(1, Math.round(cols * img.naturalHeight / img.naturalWidth)), h = rows * cell;
  const canvas = document.createElement('canvas');
  canvas.width = w;
  canvas.height = h;
  const c = canvas.getContext('2d', {willReadFrequently: true});
  c.drawImage(img, 0, 0, w, h);
  const pixels = c.getImageData(0, 0, w, h).data;
  const cells = new Map(); // what each cell of the grid holds: left, top, right, bottom, how much
  for (let y = 0; y < h; y++) {
    for (let x = 0; x < w; x++) {
      if (pixels[(y * w + x) * 4 + 3] < 40) continue;
      const key = (y / cell | 0) * cols + (x / cell | 0);
      const b = cells.get(key);
      if (b) cells.set(key, [Math.min(b[0], x), b[1], Math.max(b[2], x), y, b[4] + 1]);
      else cells.set(key, [x, y, x, y, 1]);
    }
  }
  const join = list => list.reduce((a, b) => [
    Math.min(a[0], b[0]), Math.min(a[1], b[1]), Math.max(a[2], b[2]), Math.max(a[3], b[3]), a[4] + b[4]]);
  const fits = b => (b[2] - b[0]) * (b[3] - b[1]) < w * h * 0.5;
  if (!cells.size) return null;
  let found = join([...cells.values()]);
  if (!fits(found)) {
    // pieces at most one empty cell apart belong together
    const groups = [];
    for (const start of [...cells.keys()]) {
      if (!cells.has(start)) continue;
      const group = [], queue = [[start, cells.get(start)]];
      cells.delete(start);
      while (queue.length) {
        const [key, b] = queue.pop();
        group.push(b);
        const row = key / cols | 0, col = key % cols;
        for (let r = row - 2; r <= row + 2; r++) {
          for (let k = Math.max(0, col - 2); k <= Math.min(cols - 1, col + 2); k++) {
            const next = r * cols + k;
            if (!cells.has(next)) continue;
            queue.push([next, cells.get(next)]);
            cells.delete(next);
          }
        }
      }
      groups.push(join(group));
    }
    found = groups.filter(fits).sort((a, b) => b[4] - a[4])[0];
    if (!found) return null;
  }
  const sx = img.naturalWidth / w, sy = img.naturalHeight / h;
  const x = Math.max(0, found[0] - 1) * sx, y = Math.max(0, found[1] - 1) * sy;
  return [x, y, Math.min(w, found[2] + 2) * sx - x, Math.min(h, found[3] + 2) * sy - y];
}

/** Takes the logo off the frame for the welcome screen, where the frame itself would be cropped. */
let logoFlipped = false;
let logoPart = null; // where it is on the frame
let logoPlace = '';

$('overlay').onload = () => {
  const logo = $('logo');
  let part = null;
  try {
    part = findLogo($('overlay'));
  } catch (e) { /* then there's no logo there */ }
  const scale = part ? Math.min(1, 1600 / part[2]) : 0;
  logo.width = part ? Math.max(1, Math.round(part[2] * scale)) : 0;
  logo.height = part ? Math.max(1, Math.round(part[3] * scale)) : 0;
  if (part) logo.getContext('2d').drawImage($('overlay'), ...part, 0, 0, logo.width, logo.height);
  logo.hidden = !part;
  logoPart = part;
  logoPlace = '';
  placeLogo();
};

/**
 * Keeps the logo in the corner and at the size it has in the booth and in the photos, measured from
 * the edges of the screen. It gets a little smaller to stay clear of the words. If that's not
 * enough, because it's in the middle, they move up.
 */
function placeLogo(flipped = logoFlipped) {
  logoFlipped = flipped;
  const logo = $('logo'), welcome = $('welcome'), h1 = welcome.querySelector('h1');
  if (screen !== 'welcome' || split) return;
  const W = innerWidth, H = innerHeight;
  const place = logo.hidden ? 'none' : [W, H, flipped, logo.width, logo.height, ...logoPart, h1.offsetWidth, h1.offsetHeight].join();
  if (place === logoPlace) return;
  logoPlace = place;
  welcome.style.paddingBottom = '';
  if (logo.hidden) return;
  const {naturalWidth: fw, naturalHeight: fh} = $('overlay');
  // about the size of the booth's preview, which isn't laid out now
  const preview = Math.min(H * 0.91 / fh, W * (W > H ? 0.757 : 0.96) / fw);
  let [x, y, w, h] = logoPart;
  if (flipped) x = fw - x - w;
  const EDGE = 20;
  const put = scale => {
    const middle = (x + w / 2) / fw;
    const left = middle < 0.4 ? EDGE + x * scale : middle > 0.6 ? W - EDGE - (fw - x) * scale : W / 2 + (x - fw / 2) * scale;
    const top = y + h / 2 < fh / 2 ? EDGE + y * scale : H - EDGE - (fh - y) * scale;
    Object.assign(logo.style, {left: left + 'px', top: top + 'px', width: w * scale + 'px', height: h * scale + 'px', scale: flipped ? '-1 1' : ''});
  };
  const covers = (list, gap) => {
    const a = logo.getBoundingClientRect();
    return list.map(e => e.getBoundingClientRect()).filter(b => b.width &&
      a.left < b.right + gap && a.right > b.left - gap && a.top < b.bottom + gap && a.bottom > b.top - gap);
  };
  const words = [h1, $('start'), welcome.querySelector('ol')];
  const free = [1, 0.92, 0.84, 0.76, 0.68, 0.6].some(size => {
    put(preview * size);
    return !covers(words, 12).length;
  });
  if (!free) {
    put(Math.min(preview, H * 0.1 / h));
    if (covers(words, 12).length) welcome.style.paddingBottom = H - logo.getBoundingClientRect().top + 14 + 'px';
  }
  const buttons = covers([$('host'), $('play')], 8);
  if (buttons.length) logo.style.top = Math.max(...buttons.map(b => b.bottom)) + 14 + 'px';
}
addEventListener('resize', () => placeLogo());

/** A still of the preview as it is now. Null if it can't be had. */
function snapPreview() {
  const live = $('live');
  if (!live.naturalWidth) return null;
  try {
    const canvas = document.createElement('canvas');
    canvas.width = live.naturalWidth;
    canvas.height = live.naturalHeight;
    canvas.getContext('2d').drawImage(live, 0, 0);
    const mirror = getComputedStyle(live).transform;
    if (mirror && mirror !== 'none') canvas.style.transform = mirror;
    return canvas;
  } catch (e) {
    return null;
  }
}

// ---- a look at the photo just taken ----

const LOOK_MS = 2000; // from the flash, at least
const REAL_LOOK_MS = 1100; // of which the real photo, at least
const REAL_WAIT_MS = 1500; // a slow Wi-Fi doesn't hold the still up for longer
const calm = matchMedia('(prefers-reduced-motion: reduce)');
let look = null;

/**
 * Lays the picture over the preview like a print. It starts as a still of the preview, so it's there
 * with the flash, and becomes the real photo once that's saved. Nothing waits for it: the buttons
 * work meanwhile, and any tap puts it away.
 */
function showLook(still) {
  endLook(false);
  const box = $('frame').getBoundingClientRect();
  if (!still || !box.width) return;
  const card = document.createElement('div');
  card.id = 'look';
  Object.assign(card.style, {left: box.left + 'px', top: box.top + 'px', width: box.width + 'px', height: box.height + 'px'});
  card.append(still);
  if (!$('overlay').hidden) {
    const overlay = $('overlay').cloneNode();
    overlay.removeAttribute('id');
    card.append(overlay);
  }
  document.body.append(card);
  document.body.classList.add('looking');
  look = {card, since: Date.now()};
}

/** Swaps in the saved photo, then puts it away in Review. Without an id it wasn't saved. */
async function finishLook(id) {
  const mine = look;
  if (!mine) return;
  if (!id) return endLook(false);
  mine.thumb = [...$('latest').children].find(t => t.dataset.id === id);
  if (mine.thumb) mine.thumb.style.visibility = 'hidden'; // until the print lands there
  const photo = new Image();
  photo.src = photoUrl(id); // Review shows this one too, so it's already loaded there
  photo.style.transform = live.style.transform; // the same way round as the still
  const real = photo.decode().then(() => {
    if (look !== mine) return;
    mine.card.append(photo);
    mine.real = Date.now();
  }).catch(() => {});
  await Promise.race([real, new Promise(resolve => setTimeout(resolve, REAL_WAIT_MS))]);
  if (look !== mine) return;
  const until = Math.max(mine.since + LOOK_MS, (mine.real || 0) + REAL_LOOK_MS);
  mine.timer = setTimeout(() => endLook(true), until - Date.now());
}

/** Puts the print away: into Review if it's there, or just gone. */
function endLook(animate) {
  const mine = look;
  if (!mine) return;
  look = null;
  clearTimeout(mine.timer);
  document.body.classList.remove('looking');
  const {card, thumb} = mine;
  const done = () => {
    card.remove();
    if (thumb) thumb.style.visibility = '';
  };
  if (!animate || calm.matches) return done();
  const from = card.getBoundingClientRect(); // it may still be settling
  const to = thumb?.isConnected && thumb.getBoundingClientRect();
  const at = r => ({left: r.left + 'px', top: r.top + 'px', width: r.width + 'px', height: r.height + 'px'});
  card.style.animation = 'none';
  card.style.pointerEvents = 'none';
  (to && to.width
    ? card.animate([{...at(from), borderRadius: '14px'}, {...at(to), borderRadius: '8px', boxShadow: '0 0 0 0 #fffdf8'}],
      {duration: 380, easing: 'cubic-bezier(0.4, 0, 0.15, 1)', fill: 'both'})
    : card.animate([{...at(from), opacity: 1}, {...at(from), opacity: 0}], {duration: 180, fill: 'both'})
  ).onfinish = done;
}

// ---- session: which screen, and the photos on it ----

let shownRevision = null;
let latestRequest = 0;
let screen = 'loading'; // 'loading' | 'welcome' | 'booth' | 'ending' | 'shared'
let sessionId = null;
let photos = []; // oldest first
let shownShareId = null; // the session whose QR code is on screen
let shownNotice = null;
let noticeTimer;

const photoUrl = id => '/api/photos/' + id;
const plural = n => n + (n === 1 ? ' photo' : ' photos');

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
  drawSession(data);
}

/**
 * Brings the new screen in with a short, light movement. Its buttons work from the first moment.
 * Between the welcome and camera screens the preview itself glides to its new place.
 */
function enterScreen(box) {
  if (calm.matches || document.hidden) return;
  const timing = {duration: 260, easing: 'cubic-bezier(0.2, 0, 0, 1)'};
  const rise = {opacity: 0, translate: '0 14px'};
  const panel = {welcome: $('welcome'), booth: $('dock'), ending: $('ending'), shared: $('shared')}[screen];
  panel?.animate([rise, {}], timing);
  const frame = $('frame');
  const now = frame.getBoundingClientRect();
  if (!now.width) return;
  if (!box.width) frame.animate([{opacity: 0}, {}], timing);
  else {
    const move = 'translate(' + (box.left - now.left) + 'px, ' + (box.top - now.top) + 'px) scale(' + box.width / now.width + ')';
    frame.animate([{transform: move, transformOrigin: '0 0'}, {transform: 'none', transformOrigin: '0 0'}], timing);
  }
}

function setScreen(next) {
  if (next === screen) return;
  const previous = screen;
  const box = $('frame').getBoundingClientRect();
  screen = next;
  document.body.dataset.screen = next;
  if (previous !== 'loading') enterScreen(box);
  if (next !== 'booth') {
    endLook(false);
    closeViewer();
    // another tablet may have ended the session
    if (phase === 'countdown') {
      stopCountdown();
      shareCountdown(0);
      setPhase('idle');
    }
  }
  closeDialog(false); // whatever it asked about is gone
}

/** The welcome screen shows until Start is tapped, or a photo exists. */
function pickScreen(data) {
  const state = data.state || 'active';
  if (state !== 'active') return state;
  if (data.photos.length) sessionStorage.setItem('pb.started', data.id);
  return sessionStorage.getItem('pb.started') === data.id ? 'booth' : 'welcome';
}

function start() {
  if (!sessionId) return;
  if (sessionStorage.getItem('pb.fullscreen') && !document.fullscreenElement) {
    document.documentElement.requestFullscreen().catch(() => {});
  }
  sessionStorage.removeItem('pb.fullscreen');
  sessionStorage.setItem('pb.started', sessionId);
  setScreen('booth');
}

function drawSession(data) {
  const previous = photos;
  sessionId = data.id;
  photos = data.photos;
  setScreen(pickScreen(data));
  drawStack();
  drawViewer(previous);
  if (screen === 'ending') drawEnding();
  if (screen === 'shared') drawShared(data);
  else {
    shownShareId = null;
  }

  if (data.notice && data.notice.text + data.id !== shownNotice) {
    shownNotice = data.notice.text + data.id;
    $('notice').textContent = data.notice.text;
    $('notice').hidden = false;
    clearTimeout(noticeTimer);
    noticeTimer = setTimeout(() => { $('notice').hidden = true; }, data.notice.remainingMs);
  }
}

// ---- thumbnails ----

const uploads = {
  pending: ['i-up', 'Waiting to upload'],
  uploading: ['i-spin', 'Uploading…'],
  done: ['i-check', 'Uploaded'],
  failed: ['i-alert', 'Upload failed'],
};

const icon = name => '<svg class="icon"><use href="#' + name + '"/></svg>';

/** Makes the container's thumbs match the list, reusing images so they don't flicker. */
function syncThumbs(container, list, tag, onclick) {
  const shown = new Map([...container.children].map(el => [el.dataset.id, el]));
  const ids = new Set(list.map(p => p.id));
  shown.forEach((el, id) => { if (!ids.has(id)) el.remove(); });
  list.forEach((p, i) => {
    let thumb = shown.get(p.id);
    if (!thumb) {
      thumb = document.createElement(tag);
      thumb.className = 'thumb';
      thumb.dataset.id = p.id;
      if (onclick) {
        thumb.onclick = () => onclick(p.id);
        thumb.setAttribute('aria-label', 'Show photo');
      }
      thumb.innerHTML = '<img alt=""><span class="badge"></span>';
      thumb.firstChild.src = photoUrl(p.id) + '/thumb';
    }
    const upload = uploads[p.upload] ? p.upload : 'pending';
    if (thumb.dataset.upload !== upload) {
      thumb.dataset.upload = upload;
      thumb.lastChild.innerHTML = icon(uploads[upload][0]);
    }
    if (container.children[i] !== thumb) container.insertBefore(thumb, container.children[i] || null);
  });
}

/** Lights the review, upload and QR screens with a blurred copy of a photo. */
function setGlow(id) {
  const glow = id ? 'url("' + photoUrl(id) + '/thumb")' : 'none';
  if (document.body.style.getPropertyValue('--glow') !== glow) document.body.style.setProperty('--glow', glow);
}

function drawStack() {
  if (!viewedId) setGlow(photos.length ? photos[photos.length - 1].id : null);
  const any = photos.length > 0;
  $('stack').hidden = !any;
  $('count').textContent = plural(photos.length);
  syncThumbs($('latest'), photos.slice(-1), 'span');
}

// ---- gallery ----

let viewedId = null;

function openViewer(id) {
  if (!id) return;
  $('viewer').hidden = false;
  showPhoto(id);
}

/** Mirrors the open photo onto the viewfinder screen, if there is one. Errors don't matter there. */
function shareGallery(id) {
  fetch('/api/view/gallery' + (id ? '/' + id : ''), {method: id ? 'POST' : 'DELETE'}).catch(() => {});
}

function showPhoto(id) {
  const changed = id !== viewedId;
  viewedId = id;
  if (changed && split) shareGallery(id);
  if (changed) {
    resetZoom();
    setGlow(id);
  }
  syncThumbs($('viewerThumbs'), photos, 'button', showPhoto);
  const index = photos.findIndex(p => p.id === id);
  placePhotos(index);
  $('endLabel').textContent = photos.length === 1 ? 'Download photo' : 'Download all ' + photos.length + ' photos';
  $('viewerTitle').textContent = 'Photo ' + (index + 1) + ' of ' + photos.length;
  const upload = uploads[photos[index].upload] ? photos[index].upload : 'pending';
  const status = $('viewerStatus');
  if (status.dataset.upload !== upload) {
    status.dataset.upload = upload;
    status.innerHTML = icon(uploads[upload][0]) + uploads[upload][1];
  }
  for (const thumb of $('viewerThumbs').children) {
    const current = thumb.dataset.id === id;
    thumb.classList.toggle('current', current);
    if (current && changed) thumb.scrollIntoView({block: 'nearest', inline: 'nearest'});
  }
  document.querySelectorAll('#viewer .prev').forEach(b => { b.disabled = index <= 0; });
  document.querySelectorAll('#viewer .next').forEach(b => { b.disabled = index >= photos.length - 1; });
}

/**
 * Puts photo `index` in the middle and loads its neighbours ahead of the swipe that brings them in.
 * An image keeps its photo for life and moves between the three places instead: one that's given
 * another photo would go on showing the old one until the new one has loaded. Until then, the
 * thumbnail stands in.
 */
function placePhotos(index) {
  const places = ['before', 'full', 'after'];
  const old = places.map($);
  const now = places.map((place, i) => {
    const id = photos[index + i - 1]?.id || '';
    let img = old.find(o => (o.dataset.photo || '') === id && (id || o === old[i]));
    if (!img) {
      img = new Image();
      img.alt = '';
      img.draggable = false; // a mouse drag would pick the image up instead
      if (id) {
        img.dataset.photo = id;
        img.style.backgroundImage = 'url("' + photoUrl(id) + '/thumb")';
        img.src = photoUrl(id);
      }
    }
    return img;
  });
  if (now.every((img, i) => img === old[i])) return;
  const box = old[0].parentElement;
  old.forEach(img => { if (!now.includes(img)) img.remove(); });
  now.forEach((img, i) => {
    img.id = places[i];
    img.className = places[i] === 'full' ? '' : 'beside';
  });
  box.prepend(...now);
}

/** Stops at both ends. */
function step(by) {
  const index = photos.findIndex(p => p.id === viewedId);
  const to = index + by;
  if (index >= 0 && to >= 0 && to < photos.length) showPhoto(photos[to].id);
}

/** Keeps the gallery up to date. If its photo was deleted, shows the one that took its place. */
function drawViewer(previous) {
  if (!viewedId) return;
  if (!photos.length) return closeViewer();
  if (photos.some(p => p.id === viewedId)) return showPhoto(viewedId);
  const index = Math.max(0, previous.findIndex(p => p.id === viewedId));
  closeDialog(false); // it was about the photo that's gone
  showPhoto(photos[Math.min(index, photos.length - 1)].id);
}

function closeViewer() {
  if (viewedId && split) shareGallery(null);
  viewedId = null;
  pointers.clear();
  resetZoom();
  $('viewer').hidden = true;
  placePhotos(-2); // lets go of all three
  $('viewerThumbs').replaceChildren();
}

// ---- gallery gestures: swipe to the next photo, pinch to zoom, drag while zoomed ----

const MAX_ZOOM = 4;
const SWIPE_PX = 50;
const SLIDE_MS = 250;
const pointers = new Map(); // fingers on the gallery, by pointerId
const zoom = {scale: 1, x: 0, y: 0}; // x and y move the photo's centre
let swipe = null; // where a one-finger swipe started
let endSlide = null; // set while the photos are sliding into place

function drawZoom(drag = 0) {
  $('full').style.transform = 'translate(' + (zoom.x + drag) + 'px, ' + zoom.y + 'px) scale(' + zoom.scale + ')';
  $('before').style.transform = $('after').style.transform = 'translateX(' + drag + 'px)';
}

function resetZoom() {
  if (endSlide) endSlide(false);
  swipe = null;
  Object.assign(zoom, {scale: 1, x: 0, y: 0});
  for (const id of ['before', 'full', 'after']) $(id).style.transform = '';
}

/** How far the finger has pulled the photos. Resists where there's no photo to bring in. */
function dragged(clientX) {
  const dx = clientX - swipe.x;
  return $(dx > 0 ? 'before' : 'after').hasAttribute('src') ? dx : dx / 3;
}

/** Slides all three photos on from where the finger let go, then moves by `by` photos. */
function slide(from, by) {
  const width = $('full').parentElement.clientWidth + 16; // the gap in app.css
  const keyframes = [from, -by * width].map(x => ({transform: 'translateX(' + x + 'px)'}));
  const animations = ['before', 'full', 'after'].map(id =>
    $(id).animate(keyframes, {duration: SLIDE_MS, easing: 'ease-out', fill: 'forwards'}));
  endSlide = move => {
    endSlide = null;
    animations.forEach(a => a.cancel());
    drawZoom();
    if (move && by) step(by);
  };
  animations[1].onfinish = () => endSlide(true);
}

/** Keeps a zoomed photo from being dragged off its box. */
function clampZoom() {
  const img = $('full');
  const w = img.clientWidth;
  const h = img.clientHeight;
  // the picture is letterboxed inside the element
  const fullW = img.naturalWidth || w; // not loaded yet
  const fullH = img.naturalHeight || h;
  const fit = Math.min(w / fullW, h / fullH);
  const maxX = Math.max(0, (fullW * fit * zoom.scale - w) / 2);
  const maxY = Math.max(0, (fullH * fit * zoom.scale - h) / 2);
  zoom.x = Math.min(maxX, Math.max(-maxX, zoom.x));
  zoom.y = Math.min(maxY, Math.max(-maxY, zoom.y));
}

/** The middle of the first two fingers, from the photo box's centre, and how far apart they are. */
function pinch() {
  const [a, b] = [...pointers.values()];
  const box = $('full').parentElement.getBoundingClientRect();
  return {
    x: (a.x + b.x) / 2 - box.left - box.width / 2,
    y: (a.y + b.y) / 2 - box.top - box.height / 2,
    apart: Math.hypot(a.x - b.x, a.y - b.y),
  };
}

function onPointerDown(e) {
  // the buttons and the thumbnail strip handle their own touches
  if (e.button !== 0 || e.target.closest('button, .thumbs')) return;
  if (endSlide) endSlide(true); // a quick second swipe doesn't wait
  e.currentTarget.setPointerCapture(e.pointerId);
  pointers.set(e.pointerId, {x: e.clientX, y: e.clientY});
  swipe = pointers.size === 1 && zoom.scale === 1 ? {x: e.clientX, y: e.clientY} : null;
  if (pointers.size > 1) drawZoom(); // a second finger cancels a half-done swipe
}

function onPointerMove(e) {
  const last = pointers.get(e.pointerId);
  if (!last) return;
  const before = pointers.size === 2 ? pinch() : null;
  const dx = e.clientX - last.x;
  const dy = e.clientY - last.y;
  pointers.set(e.pointerId, {x: e.clientX, y: e.clientY});
  if (before) {
    const after = pinch();
    const scale = Math.min(MAX_ZOOM, Math.max(1, zoom.scale * after.apart / (before.apart || 1)));
    const ratio = scale / zoom.scale;
    // the spot between the fingers stays between them
    zoom.x = after.x - (before.x - zoom.x) * ratio;
    zoom.y = after.y - (before.y - zoom.y) * ratio;
    zoom.scale = scale;
    clampZoom();
    drawZoom();
  } else if (swipe) {
    drawZoom(dragged(e.clientX)); // the photos follow the finger
  } else if (zoom.scale > 1) {
    zoom.x += dx;
    zoom.y += dy;
    clampZoom();
    drawZoom();
  }
}

function onPointerUp(e) {
  if (!pointers.delete(e.pointerId) || !swipe) return;
  const dx = e.clientX - swipe.x;
  const dy = e.clientY - swipe.y;
  const from = dragged(e.clientX);
  const far = e.type === 'pointerup' && Math.abs(dx) >= SWIPE_PX && Math.abs(dx) > Math.abs(dy);
  const by = far && $(dx < 0 ? 'after' : 'before').hasAttribute('src') ? (dx < 0 ? 1 : -1) : 0;
  swipe = null;
  if (split) { // the photo is on the viewfinder screen: nothing to slide here
    drawZoom();
    if (far) step(dx < 0 ? 1 : -1);
  } else if (from) {
    slide(from, by);
  }
}

// ---- confirm dialog ----

let answer = null;

/** Resolves to true if confirmed. confirm() would leave fullscreen and ignore the theme. */
function ask(title, text, ok, cancel, danger) {
  closeDialog(false);
  $('dialogTitle').textContent = title;
  $('dialogText').textContent = text;
  $('dialogOk').textContent = ok;
  $('dialogCancel').textContent = cancel;
  $('dialogOk').className = 'pill ' + (danger ? 'danger' : 'primary');
  $('dialog').hidden = false;
  return new Promise(resolve => { answer = resolve; });
}

function closeDialog(result) {
  $('dialog').hidden = true;
  if (answer) answer(result);
  answer = null;
}

/** Throws away this session's photos and goes back to the welcome screen. */
async function startOver() {
  if (phase === 'capturing') return;
  if (phase === 'countdown') {
    stopCountdown();
    shareCountdown(0);
    setPhase('idle');
  }
  const n = photos.length;
  if (n && !await ask('Start over?', (n === 1 ? 'Your photo' : 'All ' + n + ' photos') + " will be deleted. You can't get them back.",
      'Start over', 'Keep going', true)) return;
  for (const p of photos) {
    if (!await send('DELETE', photoUrl(p.id), 'Could not delete the photos')) { refreshSession(); return; }
  }
  // Back to a clean slate: only the login (a cookie) and the admin's settings on the phone stay.
  const original = $('filters').querySelector('button')?.dataset.id;
  if (original && filterId !== original) await send('POST', '/api/filter/' + original, 'Could not reset the filter');
  const fullscreen = !!document.fullscreenElement;
  sessionStorage.clear();
  localStorage.clear();
  if (fullscreen) sessionStorage.setItem('pb.fullscreen', '1'); // the reload drops it; the next Start tap restores it
  location.reload();
}

async function deleteViewed() {
  const id = viewedId;
  if (!id || !await ask('Delete this photo?', "You can't get it back.", 'Delete photo', 'Keep it', true)) return;
  if (await send('DELETE', photoUrl(id), 'Delete failed')) refreshSession();
}

// ---- ending and sharing ----

const uploadedCount = () => photos.filter(p => p.upload === 'done').length;

function drawEnding() {
  const total = photos.length;
  const done = uploadedCount();
  const left = total - done - photos.filter(p => p.upload === 'failed').length;
  $('left').textContent = left > 0
    ? 'Hang tight! Waiting for ' + left + ' remaining ' + (left === 1 ? 'photo' : 'photos')
      + ' to upload before your QR code is ready.'
    : 'Almost done…';
  $('uploaded').textContent = done + ' of ' + total + ' uploaded';
  $('fill').style.width = (total ? 100 * done / total : 0) + '%';
  syncThumbs($('endingThumbs'), photos, 'span');
}

function drawShared(data) {
  const total = photos.length;
  const done = uploadedCount();
  const all = done === total;
  $('sharedCount').textContent = !all ? done + ' of ' + total + ' photos uploaded'
    : total === 1 ? 'Your photo is uploaded' : 'All ' + total + ' photos uploaded';
  $('sharedCount').classList.toggle('partial', !all);
  syncThumbs($('prints'), photos.slice(-4), 'span');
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
}

async function again() {
  if (await send('POST', '/api/session/next', 'Could not start a new session')) refreshSession();
}

async function endSession() {
  if (await send('POST', '/api/session/end', 'Could not end the session')) {
    closeViewer();
    refreshSession();
  }
}

async function leave() {
  if (!await ask('Leave without your QR code?', 'Your photos keep uploading. Ask the host for the link.',
      'Leave', 'Keep waiting', true)) return;
  if (await send('POST', '/api/session/leave', 'Could not go back')) refreshSession();
}

// ---- slideshow: past photos on the welcome screen while nobody's there ----

const SLIDES_AFTER_MS = 20000;
const PRINT_EVERY_MS = 5500;
const QR_GONE_MS = 2 * 60 * 1000; // a group that walked away from its QR code
const PILE = 4;
let touchedAt = Date.now();
let slideTimer;
let slideRun = 0; // bumped to stop the one that's playing
let slidesTriedAt = 0;
let playNow = location.hash === '#play'; // from the gallery's button
if (playNow) history.replaceState(null, '', '/');

function checkIdle() {
  const idle = Date.now() - touchedAt;
  if (document.hidden || !$('dialog').hidden) return;
  if (playNow && screen !== 'loading' && split !== null) {
    playNow = false;
    if (screen === 'welcome' && !split) return void playSlides(true);
    toast('Finish this session first, then play the slideshow');
  }
  if (screen === 'shared' && idle > QR_GONE_MS) {
    touchedAt = Date.now();
    again();
  } else if (screen === 'welcome' && !split && $('slides').hidden && idle > SLIDES_AFTER_MS && Date.now() - slidesTriedAt > 15000) {
    slidesTriedAt = Date.now();
    playSlides();
  } else if (!$('slides').hidden && (screen !== 'welcome' || split)) {
    stopSlides(); // another tablet started a session
  }
}

const shuffled = list => list.map(x => [Math.random(), x]).sort((a, b) => a[0] - b[0]).map(x => x[1]);

/** [asked] by hand, so say so if there's nothing to play. */
async function playSlides(asked) {
  const run = ++slideRun;
  let queue = [];
  let shownAny = false;
  const next = async () => {
    if (run !== slideRun) return;
    try {
      if (!queue.length) {
        const r = await fetch('/api/slideshow', {cache: 'no-store'});
        queue = r.ok ? shuffled((await r.json()).photos) : [];
        if (!queue.length) { // none yet, or turned off
          if (asked) toast('No photos to play yet, or the slideshow is off');
          return stopSlides(run);
        }
      }
      const img = new Image();
      img.alt = '';
      const photo = await fetch('/api/slideshow/' + queue.pop(), {cache: 'no-store'});
      if (!photo.ok) throw new Error(photo.status);
      img.src = URL.createObjectURL(await photo.blob());
      await img.decode();
      if (run !== slideRun) return URL.revokeObjectURL(img.src);
      if (!shownAny) {
        shownAny = true;
        $('slides').hidden = false;
        // the camera's stream isn't needed now, which lets the phone cool down
        live.removeAttribute('src');
        live.hidden = true;
        seenSelf = false;
      }
      dropPrint(img);
    } catch (e) { /* that one is gone, or a Wi-Fi blip: go on with the next */ }
    if (run === slideRun) slideTimer = setTimeout(next, PRINT_EVERY_MS);
  };
  next();
}

/** Lands a photo on the pile, like a print put down on a table. */
function dropPrint(img) {
  const pile = $('pile');
  const print = document.createElement('div');
  print.className = 'print';
  print.style.setProperty('--turn', (Math.random() * 10 - 5).toFixed(1) + 'deg');
  print.style.setProperty('--x', (Math.random() * 8 - 4).toFixed(1) + '%');
  print.style.setProperty('--y', (Math.random() * 6 - 3).toFixed(1) + '%');
  print.append(img);
  pile.append(print);
  $('slideBack').src = img.src;
  while (pile.children.length > PILE) removePrint(pile.firstChild);
}

function removePrint(print) {
  URL.revokeObjectURL(print.firstChild.src);
  print.remove();
}

function stopSlides(run) {
  if (run && run !== slideRun) return;
  slideRun++;
  clearTimeout(slideTimer);
  if ($('slides').hidden) return;
  $('slides').hidden = true;
  $('slideBack').removeAttribute('src');
  [...$('pile').children].forEach(removePrint);
  if (!split) connect();
}

// ---- wiring ----

addEventListener('pointerdown', () => { touchedAt = Date.now(); endLook(true); }, true);
setInterval(checkIdle, 1000);
$('slides').onclick = () => stopSlides();
$('play').onclick = () => playSlides(true);
if (window.BoothApp?.unlock) {
  // the tablet app asks for a fingerprint instead of the password
  $('host').onclick = e => { e.preventDefault(); window.BoothApp.unlock(); };
}

timerButtons.forEach(b => { b.onclick = () => setTimer(Number(b.dataset.s)); });
const saved = localStorage.getItem('pb.timer');
setTimer(['0', '2', '3', '5'].includes(saved) ? Number(saved) : 3);
$('noFilter').onclick = () => { setFilter('none'); toggleFilters(false); };
$('filterBtn').onclick = e => { e.stopPropagation(); toggleFilters(); };
document.addEventListener('click', e => { if (!$('filters').contains(e.target)) toggleFilters(false); });
$('start').onclick = start;
$('capture').onclick = onCapture;
$('stack').onclick = () => openViewer(photos.length && photos[photos.length - 1].id);
$('end').onclick = endSession;
$('startOver').onclick = startOver;
$('leave').onclick = leave;
$('again').onclick = again;
$('notice').onclick = () => { $('notice').hidden = true; };
$('delete').onclick = deleteViewed;
$('close').onclick = closeViewer;
$('more').onclick = closeViewer;
$('viewer').onclick = e => { if (e.target === $('viewer')) closeViewer(); };
document.querySelectorAll('#viewer .prev').forEach(b => { b.onclick = () => step(-1); });
document.querySelectorAll('#viewer .next').forEach(b => { b.onclick = () => step(1); });
const gallery = $('viewer').firstElementChild;
gallery.onpointerdown = onPointerDown;
gallery.onpointermove = onPointerMove;
gallery.onpointerup = gallery.onpointercancel = onPointerUp;
$('dialogOk').onclick = () => closeDialog(true);
$('dialogCancel').onclick = () => closeDialog(false);
$('take').onclick = connect;
$('fullscreen').onclick = () => document.documentElement.requestFullscreen();
document.onfullscreenchange = () => { $('fullscreen').hidden = !!document.fullscreenElement; };

setInterval(drawAmbient, 500);
refreshSession();
poll();
