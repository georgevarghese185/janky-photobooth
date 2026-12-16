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

$('logout').onclick = async () => {
  if (await call('POST', '/api/logout')) toLogin();
};

refresh();
setInterval(refresh, 10000);
