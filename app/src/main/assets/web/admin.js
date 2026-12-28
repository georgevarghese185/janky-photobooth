const $ = id => document.getElementById(id);
const toLogin = () => { if (!leaving) location.replace('/login?next=/admin'); };

/** Returns the response, or null after showing why there is none. */
async function call(method, url, data) {
  const options = {method, cache: 'no-store'};
  if (data) {
    options.headers = {'Content-Type': 'application/json'};
    options.body = JSON.stringify(data);
  }
  try {
    const r = await fetch(url, options);
    if (r.ok) return r;
    const body = await r.json().catch(() => ({}));
    // a wrong current password is also a 401, but we're still logged in
    if (r.status === 401 && body.error !== 'Wrong password') {
      toLogin();
      return null;
    }
    $('message').textContent = body.retryAfterSec
      ? 'Too many tries, wait ' + body.retryAfterSec + ' s'
      : body.error || r.statusText || 'Request failed';
  } catch (e) {
    $('message').textContent = 'Phone unreachable';
  }
  return null;
}

/** A name people recognise, from what the browser says about itself. */
function deviceName(label) {
  if (/iPhone/.test(label)) return 'iPhone';
  if (/iPad/.test(label)) return 'iPad';
  const android = label.match(/Android [^;)]*; ([^;)]+?)(?: Build\/[^;)]*)?[;)]/);
  if (android && android[1] !== 'K') return android[1].startsWith('SM-X') ? 'Samsung tablet' : android[1];
  if (/Android/.test(label)) return 'Android device';
  if (/Macintosh/.test(label)) return 'Mac';
  if (/Windows/.test(label)) return 'Windows computer';
  if (/X11/.test(label)) return 'Web browser';
  return (label.match(/\(([^)]*)\)/) || [])[1] || 'Unknown device';
}

async function refresh() {
  const r = await call('GET', '/api/admin/tokens');
  if (!r) return;
  const data = await r.json();
  $('fingerprint').textContent = data.certFingerprint;
  $('devices').replaceChildren(...data.tokens.map(t => {
    const row = document.createElement('li');
    const name = document.createElement('b');
    name.textContent = deviceName(t.label) + (t.current ? ' (you)' : '');
    const seen = document.createElement('small');
    seen.textContent = (t.role === 'admin' ? 'Host' : 'Booth screen') + ' · ' +
      new Date(t.lastSeen).toLocaleString([], {weekday: 'short', hour: 'numeric', minute: '2-digit'});
    const text = document.createElement('span');
    text.append(name, seen);
    row.append(text);
    if (!t.current) {
      const button = document.createElement('button');
      button.textContent = 'Sign out';
      button.onclick = () => revoke('/api/admin/tokens/' + t.id);
      row.append(button);
    }
    return row;
  }));
  $('devicesSummary').textContent = data.tokens.length;
}

async function revoke(url) {
  $('message').textContent = '';
  await call('DELETE', url);
  refresh();
}

$('signOutAll').onclick = () => {
  if (confirm('Sign out all tablets? Each one has to log in again.')) revoke('/api/admin/tokens');
};

$('passwordForm').onsubmit = async e => {
  e.preventDefault();
  $('message').textContent = '';
  $('passwordResult').textContent = '';
  if ($('new').value !== $('repeat').value) {
    $('passwordResult').textContent = 'The new passwords don’t match';
    return;
  }
  const r = await call('POST', '/api/admin/password', {
    current: $('current').value,
    new: $('new').value,
    revokeGuests: $('revokeGuests').checked,
  });
  if (r) {
    $('passwordForm').reset();
    $('passwordResult').textContent = 'Password changed';
    refresh();
  } else {
    $('passwordResult').textContent = $('message').textContent;
  }
};

let driveTimer;
let driveRequest = 0; // an older reply must not overwrite a newer one

function showDrive(d) {
  $('drive').hidden = false;
  $('driveError').textContent = d.error || d.problemText || '';
  $('driveForm').hidden = d.state !== 'disconnected';
  $('drivePending').hidden = d.state !== 'pending';
  $('driveConnected').hidden = d.state !== 'connected';
  $('driveSummary').textContent = d.state === 'connected' ? (d.problem ? 'Needs fixing' : 'Connected') : d.state === 'pending' ? 'Waiting for your code' : 'Not connected';
  if (d.state !== 'connected') $('driveCard').open = true;
  if (!d.hasSecret) $('driveClient').open = true;
  // don't overwrite what's being typed
  if (!$('clientId').value) $('clientId').value = d.clientId;
  $('clientSecret').placeholder = d.hasSecret ? 'Client secret (saved)' : 'Client secret';
  if (d.state === 'pending') {
    $('verificationUrl').href = $('verificationUrl').textContent = d.verificationUrl;
    $('userCode').textContent = d.userCode;
    const left = Math.max(0, d.expiresInSec);
    $('expiresIn').textContent = Math.floor(left / 60) + ':' + String(left % 60).padStart(2, '0');
  }
  if (d.state === 'connected') {
    $('driveEmail').textContent = d.email || 'unknown account';
    if (d.folderUrl) {
      const link = document.createElement('a');
      link.href = d.folderUrl;
      link.target = '_blank';
      link.rel = 'noopener noreferrer';
      link.textContent = d.folderName;
      $('driveFolder').replaceChildren('Folder: ', link);
    } else {
      $('driveFolder').textContent = 'No folder yet. Press “Check folder” to create it.';
    }
  }
}

/** Runs one Drive request, shows the result, and polls while a sign-in is waiting. */
async function drive(method = 'GET', path = '', data) {
  const request = ++driveRequest;
  clearTimeout(driveTimer);
  const r = await call(method, '/api/admin/drive' + path, data);
  if (request !== driveRequest) return;
  // after a failed action, reload the state but keep the message
  if (!r && method !== 'GET') return drive();
  if (r) showDrive(await r.json());
  // the folder is made just after the sign-in, so look again soon if it isn't there yet
  const pending = !$('drivePending').hidden ||
    !$('driveConnected').hidden && !$('driveFolder').querySelector('a');
  driveTimer = setTimeout(drive, pending ? 3000 : 10000);
}

async function driveAction(button, method, path, data) {
  $('message').textContent = '';
  button.disabled = true;
  await drive(method, path, data);
  button.disabled = false;
}

$('driveForm').onsubmit = async e => {
  e.preventDefault();
  await driveAction($('connect'), 'POST', '/connect', {
    clientId: $('clientId').value.trim(),
    clientSecret: $('clientSecret').value.trim(),
  });
  $('clientSecret').value = '';
  $('driveForm').scrollIntoView({block: 'nearest'});
};
$('cancelConnect').onclick = () => driveAction($('cancelConnect'), 'POST', '/cancel');
$('checkFolder').onclick = () => driveAction($('checkFolder'), 'POST', '/folder');
$('disconnect').onclick = () => {
  if (confirm('Disconnect Google Drive on this phone? New photos wait here until you connect it again.')) driveAction($('disconnect'), 'DELETE', '');
};

let hasFrame = false;

function showFrame(frame) {
  hasFrame = !!frame;
  showLogoRow();
  $('frameInfo').textContent = frame ? frame.width + ' × ' + frame.height + ' px' : 'No frame';
  $('framePreview').hidden = !frame;
  if (frame) $('framePreview').src = '/api/overlay/' + frame.name;
  $('removeFrame').hidden = !frame;
  $('frameSummary').textContent = frame ? 'On' : 'None';
}

async function loadFrame() {
  const r = await call('GET', '/api/admin/overlay');
  if (r) showFrame((await r.json()).frame);
}

$('frameFile').onchange = async () => {
  const file = $('frameFile').files[0];
  if (!file) return;
  $('frameError').textContent = '';
  $('frameInfo').textContent = 'Uploading…';
  try {
    const r = await fetch('/api/admin/overlay', {method: 'POST', body: file});
    if (r.status === 401) return toLogin();
    const body = await r.json();
    if (!r.ok) throw new Error(body.error);
    showFrame(body.frame);
  } catch (e) {
    // a refused upload can close the connection before the reply arrives
    $('frameError').textContent = e instanceof TypeError ? 'Upload failed' : e.message;
    loadFrame();
  } finally {
    $('frameFile').value = '';
  }
};

$('removeFrame').onclick = async () => {
  if (!confirm('Remove the photo frame?')) return;
  const r = await call('DELETE', '/api/admin/overlay');
  if (r) showFrame((await r.json()).frame);
};

function togglePickup() {
  const enabled = $('pickupOn').checked;
  $('pickupFields').hidden = !enabled;
  $('pickupOrigin').disabled = !enabled;
  $('pickupOrigin').required = enabled;
  $('pickupDays').disabled = !enabled;
  $('driveSharing').hidden = enabled;
  $('pickupResult').textContent = '';
}

async function loadPickup() {
  const r = await call('GET', '/api/admin/pickup');
  if (!r) return;
  const settings = await r.json();
  $('pickupOrigin').value = settings.origin;
  $('pickupOn').checked = !!settings.origin;
  $('pickupDays').value = settings.days;
  $('linksSummary').textContent = settings.origin ? 'Work for ' + settings.days + ' days' : 'Google Drive folder';
  togglePickup();
  $('pickupForm').hidden = false;
}

$('pickupOn').onchange = togglePickup;
$('pickupForm').oninput = () => { $('pickupResult').textContent = ''; };
$('pickupForm').onsubmit = async e => {
  e.preventDefault();
  $('savePickup').disabled = true;
  const r = await call('POST', '/api/admin/pickup', {
    mode: $('pickupOn').checked ? 'pickup' : 'drive',
    origin: $('pickupOn').checked ? $('pickupOrigin').value.trim() : '',
    days: Number($('pickupDays').value) || 7,
  });
  $('savePickup').disabled = false;
  if (r) await loadPickup();
  $('pickupResult').textContent = r ? 'Saved. It applies from the next QR code.' : $('message').textContent;
};

async function loadFilters() {
  const r = await call('GET', '/api/admin/filters');
  if (r) $('filtersOn').checked = (await r.json()).enabled;
}

$('filtersOn').onchange = async () => {
  const on = $('filtersOn').checked;
  const r = await call('POST', '/api/admin/filters/' + (on ? 'on' : 'off'));
  if (r) $('filtersOn').checked = (await r.json()).enabled;
  else $('filtersOn').checked = !on;
};

function showMirror(m) {
  $('mirrorOn').checked = m.enabled;
  $('logoOn').checked = m.frameReadable;
  showLogoRow();
}

/** It only matters while the picture is mirrored and there's a frame. */
function showLogoRow() {
  $('logoRow').hidden = !$('mirrorOn').checked || !hasFrame;
}

async function loadMirror() {
  const r = await call('GET', '/api/admin/mirror');
  if (r) showMirror(await r.json());
}

for (const [id, path] of [['mirrorOn', ''], ['logoOn', 'logo/']]) {
  $(id).onchange = async () => {
    const on = $(id).checked;
    const r = await call('POST', '/api/admin/mirror/' + path + (on ? 'on' : 'off'));
    if (r) showMirror(await r.json());
    else $(id).checked = !on;
  };
}

// ---- brightness and white balance ----

const WHITES = {auto: 'Auto', coolest: 'Coolest', cool: 'Cool', neutral: 'Neutral', warm: 'Warm', warmest: 'Warmest'};
let lookNext = null; // the newest change that isn't sent yet
let lookBusy = false;

function showLook(l) {
  $('lookOff').hidden = l.ready;
  $('lookControls').hidden = !l.ready;
  $('lookSummary').textContent = l.white === 'auto' && !l.lock && !l.brightness ? 'Automatic' : 'Adjusted';
  if (!l.ready) return;
  const bright = $('bright');
  $('brightRow').hidden = l.min === l.max;
  Object.assign(bright, {min: l.min, max: l.max, step: 1});
  bright.dataset.step = l.step;
  if (!lookNext) bright.value = l.brightness;
  showBright();
  $('whiteRow').hidden = l.whites.length < 2;
  $('whites').replaceChildren(...l.whites.map(id => {
    const b = document.createElement('button');
    b.type = 'button';
    b.dataset.id = id;
    b.textContent = WHITES[id];
    b.setAttribute('aria-pressed', id === l.white);
    b.onclick = () => changeLook({white: id});
    return b;
  }));
  $('lockRow').hidden = !l.canLock || l.white !== 'auto';
  $('lockOn').checked = l.lock;
}

function showBright() {
  const ev = $('bright').value * $('bright').dataset.step;
  $('brightNow').textContent = Math.abs(ev) < 0.05 ? 'Normal' : (ev > 0 ? '+' : '−') + Math.abs(ev).toFixed(1);
}

async function loadLook() {
  const r = await call('GET', '/api/admin/look');
  if (r) showLook(await r.json());
}

/** One request at a time. Whatever changes meanwhile goes out together in the next one. */
async function changeLook(change) {
  lookNext = {...lookNext, ...change};
  if (lookBusy) return;
  lookBusy = true;
  while (lookNext) {
    const now = lookNext;
    lookNext = null;
    const r = await call('POST', '/api/admin/look', now);
    if (r) showLook(await r.json());
    else await loadLook();
  }
  lookBusy = false;
}

$('bright').oninput = () => {
  showBright();
  changeLook({brightness: +$('bright').value});
};
$('lockOn').onchange = () => changeLook({lock: $('lockOn').checked});
$('lookReset').onclick = () => changeLook({white: 'auto', lock: false, brightness: 0});

/** What the camera sees, while the card is open. The tablet's stream isn't disturbed. */
let lookTimer;
function lookFrame() {
  clearTimeout(lookTimer);
  if ($('lookCard').open && !document.hidden) $('lookImage').src = '/api/frame.jpg?' + Date.now();
}
function lookSeen(ok) {
  $('lookImage').hidden = !ok;
  $('lookNone').hidden = ok;
  clearTimeout(lookTimer);
  lookTimer = setTimeout(lookFrame, ok ? 300 : 2000);
}
$('lookImage').onload = () => lookSeen(true);
$('lookImage').onerror = () => lookSeen(false);
$('lookCard').ontoggle = () => {
  if ($('lookCard').open) loadLook();
  lookFrame();
};
document.addEventListener('visibilitychange', lookFrame);

if (phone) $('logout').textContent = 'Close';
// the tablet app has no picture picker
$('framePick').hidden = !!app;
$('frameElsewhere').hidden = !app;
$('logout').onclick = async () => {
  if (phone) return phone.close();
  if (app) return lock();
  if (await call('POST', '/api/logout')) toLogin();
};
$('toPhotos').onclick = () => go('/photos');
$('now').onclick = () => go('/status.html');
$('standby').hidden = !(phone && phone.standby);
$('standby').onclick = () => phone.standby();
$('toPhone').onclick = () => {
  $('hostQr').src = '/api/admin/host-qr';
  $('phoneHelp').hidden = false;
};
let hostUrl = '';
$('phoneSend').onclick = async () => {
  if (!hostUrl) return;
  if (app || phone) return (app || phone).shareText(hostUrl);
  try {
    if (navigator.share) await navigator.share({url: hostUrl});
    else {
      await navigator.clipboard.writeText(hostUrl);
      $('phoneSend').textContent = 'Copied';
    }
  } catch (e) {
    if (e.name !== 'AbortError') prompt('Copy this link', hostUrl);
  }
};
$('phoneClose').onclick = () => { $('phoneHelp').hidden = true; };

// ---- how the booth is doing, and what guests see ----

function check(ok, text) {
  const li = document.createElement('li');
  li.className = ok ? 'ok' : 'bad';
  li.textContent = text;
  return li;
}

const dial = healthDial({stroke: 13, gap: 9});
$('nowRing').append(dial.el);

let loadedHeadline = false;
async function loadStatus() {
  let s;
  try {
    const r = await fetch('/api/status', {cache: 'no-store'});
    if (r.status === 401) return toLogin();
    if (!r.ok) throw new Error(r.status);
    s = await r.json();
  } catch (e) {
    $('now').className = 'card bad';
    dial.update([{id: 'phone', ok: false}, ...Array(6).fill({ok: null})]);
    $('nowTitle').textContent = 'The phone isn’t answering';
    $('checks').replaceChildren(check(false, 'Check that the booth app is open and both are on the same Wi-Fi.'));
    return;
  }
  const parts = boothParts(s, !!app);
  const bad = parts.filter(p => !p.ok);
  $('now').className = 'card ' + (bad.length ? 'bad' : 'good');
  dial.update([{id: 'phone', ok: true}, ...parts]);
  $('nowMore').textContent = bad.length ? 'Fix now' : 'See status';
  $('nowTitle').textContent = !bad.length ? 'Everything’s working' : bad.length === 1 ? '1 thing to fix' : bad.length + ' things to fix';
  $('checks').replaceChildren(...(bad.length ? [check(false, bad.length === 1 ? bad[0].name + ' · ' + bad[0].text : bad.map(p => p.name).join(', '))]
    : [check(true, 'Phone at ' + s.batteryPercent + '%' + (s.charging ? ', charging' : ''))]));
  $('stream').textContent = s.stream.bound ? s.stream.width + ' × ' + s.stream.height + ', ' + s.stream.fps + ' per second' : 'off';
  $('kioskOn').checked = s.kiosk;
  $('build').textContent = s.build;
  hostUrl = s.ip ? 'https://' + s.ip + ':' + s.port + '/admin' : '';
  $('slideshowOn').checked = s.slideshow;
  if (!loadedHeadline) $('headline').value = s.headline;
  loadedHeadline = true;
}

$('headlineForm').onsubmit = async e => {
  e.preventDefault();
  const r = await call('POST', '/api/admin/headline', {text: $('headline').value});
  $('headlineResult').textContent = r ? 'Saved. The tablet shows it in a moment.' : $('message').textContent;
};
$('headline').oninput = () => { $('headlineResult').textContent = ''; };
$('kioskOn').onchange = async () => {
  const on = $('kioskOn').checked;
  if (!await call('POST', '/api/admin/kiosk/' + (on ? 'on' : 'off'))) $('kioskOn').checked = !on;
  $('kioskHelp').hidden = !$('kioskOn').checked;
};
$('slideshowOn').onchange = async () => {
  const on = $('slideshowOn').checked;
  if (!await call('POST', '/api/admin/slideshow/' + (on ? 'on' : 'off'))) $('slideshowOn').checked = !on;
};

loadStatus();
refresh();
drive();
loadFrame();
loadPickup();
loadFilters();
loadMirror();
loadLook();
setInterval(loadStatus, 5000);
setInterval(refresh, 10000);
