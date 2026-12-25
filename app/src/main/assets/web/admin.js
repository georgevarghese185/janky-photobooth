const $ = id => document.getElementById(id);
const toLogin = () => location.replace('/login?next=/admin');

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

function cell(row, content) {
  const td = document.createElement('td');
  td.append(content); // strings become text nodes: the label is whatever a client sent
  row.appendChild(td);
}

async function refresh() {
  const r = await call('GET', '/api/admin/tokens');
  if (!r) return;
  const data = await r.json();
  $('fingerprint').textContent = data.certFingerprint;
  const rows = data.tokens.map(t => {
    const row = document.createElement('tr');
    cell(row, t.role === 'admin' ? 'admin' : 'tablet');
    // "Mozilla/5.0 (Linux; Android 10; K) …" → "Linux; Android 10; K"
    const platform = t.label.match(/\(([^)]*)\)/);
    cell(row, (platform ? platform[1] : t.label || 'unknown') + (t.current ? ' (you)' : ''));
    row.lastChild.title = t.label;
    cell(row, new Date(t.createdAt).toLocaleString());
    cell(row, new Date(t.lastSeen).toLocaleString());
    if (t.current) {
      cell(row, '');
    } else {
      const button = document.createElement('button');
      button.textContent = 'Revoke';
      button.onclick = () => revoke('/api/admin/tokens/' + t.id);
      cell(row, button);
    }
    return row;
  });
  $('devices').replaceChildren(...rows);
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
  $('driveError').textContent = d.error || '';
  $('driveForm').hidden = d.state !== 'disconnected';
  $('drivePending').hidden = d.state !== 'pending';
  $('driveConnected').hidden = d.state !== 'connected';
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
  if (confirm('Disconnect Google Drive?')) driveAction($('disconnect'), 'DELETE', '');
};

function showFrame(frame) {
  $('frameInfo').textContent = frame ? frame.width + ' × ' + frame.height + ' px' : 'No frame';
  $('framePreview').hidden = !frame;
  if (frame) $('framePreview').src = '/api/overlay/' + frame.name;
  $('removeFrame').hidden = !frame;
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
  $('pickupResult').textContent = r ? 'Delivery settings saved.' : $('message').textContent;
};

$('recentPickups').onclick = async () => {
  const list = $('pickupLinks');
  list.replaceChildren();
  const r = await call('GET', '/api/admin/pickup/recent');
  if (!r) return;
  const {links} = await r.json();
  if (!links.length) list.textContent = 'No active guest links.';
  for (const entry of links) {
    const item = document.createElement('li');
    const link = document.createElement('a');
    link.textContent = entry.session + ' · ' + entry.count + (entry.count === 1 ? ' photo' : ' photos');
    link.href = entry.url;
    link.target = '_blank';
    link.rel = 'noopener noreferrer';
    item.append(link, ' · Expires ' + new Date(entry.expiresAt).toLocaleString());
    list.append(item);
  }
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

async function loadMirror() {
  const r = await call('GET', '/api/admin/mirror');
  if (r) $('mirrorOn').checked = (await r.json()).enabled;
}

$('mirrorOn').onchange = async () => {
  const on = $('mirrorOn').checked;
  const r = await call('POST', '/api/admin/mirror/' + (on ? 'on' : 'off'));
  if (r) $('mirrorOn').checked = (await r.json()).enabled;
  else $('mirrorOn').checked = !on;
};

$('logout').onclick = async () => {
  if (await call('POST', '/api/logout')) toLogin();
};

refresh();
drive();
loadFrame();
loadPickup();
loadFilters();
loadMirror();
setInterval(refresh, 10000);
