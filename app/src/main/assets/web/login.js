const $ = id => document.getElementById(id);

// only paths on this site, so a crafted link can't send people elsewhere
function nextPath() {
  const next = new URLSearchParams(location.search).get('next') || '/';
  if (!next.startsWith('/') || next.startsWith('//')) return '/';
  return new URL(next, location.origin).origin === location.origin ? next : '/';
}

const next = nextPath();
const role = next.startsWith('/admin') || next.startsWith('/status') ? 'admin' : 'guest';
if (role === 'admin') {
  $('heading').textContent = 'Admin login';
  $('back').hidden = false;
}

$('form').onsubmit = async e => {
  e.preventDefault();
  $('submit').disabled = true;
  $('error').textContent = '';
  try {
    const r = await fetch('/api/login', {
      method: 'POST',
      headers: {'Content-Type': 'application/json'},
      body: JSON.stringify({password: $('password').value, role}),
    });
    if (r.status === 204) {
      location.replace(next);
      return;
    }
    const body = await r.json().catch(() => ({}));
    if (r.status === 401) $('error').textContent = 'Wrong password';
    else if (r.status === 429) $('error').textContent = 'Too many tries, wait ' + body.retryAfterSec + ' s';
    else if (r.status === 503) $('error').textContent = 'Finish setup on the phone';
    else $('error').textContent = body.error || 'Login failed';
  } catch (err) {
    $('error').textContent = 'Phone unreachable';
  }
  $('submit').disabled = false;
};
