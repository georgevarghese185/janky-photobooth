const $ = id => document.getElementById(id);
const EVENTS = 'pb.events';
const ALERTS = 'pb.alerts';
let before = null; // which parts were fine at the last look
let events = [];
try { events = JSON.parse(localStorage.getItem(EVENTS)) || []; } catch (e) { /* starts empty */ }
$('alerts').checked = localStorage.getItem(ALERTS) !== 'off';

let audio;
function unlockAudio() {
  audio = audio || new AudioContext();
  if (audio.state === 'suspended') audio.resume();
}
addEventListener('pointerdown', unlockAudio); // browsers allow sound only after a touch

/** Two notes: falling for trouble, rising when it's over. */
function tell(good) {
  if (!$('alerts').checked) return;
  if (navigator.vibrate) navigator.vibrate(good ? 80 : [200, 100, 200]);
  if (!audio || audio.state !== 'running') return;
  (good ? [660, 880] : [660, 440]).forEach((frequency, i) => {
    const o = audio.createOscillator(), g = audio.createGain(), t = audio.currentTime + i * 0.18;
    o.frequency.value = frequency;
    o.connect(g).connect(audio.destination);
    g.gain.setValueAtTime(0.25, t);
    g.gain.exponentialRampToValueAtTime(0.001, t + 0.3);
    o.start(t);
    o.stop(t + 0.3);
  });
}

function drawEvents() {
  $('events').replaceChildren(...events.map(e => {
    const li = document.createElement('li');
    li.className = e.ok ? 'ok' : 'bad';
    const time = document.createElement('small');
    time.textContent = new Date(e.at).toLocaleTimeString([], {hour: 'numeric', minute: '2-digit'});
    li.append(e.text + ' ', time);
    return li;
  }));
  if (!events.length) $('events').textContent = 'Nothing yet. Problems and fixes show up here.';
}

const dial = healthDial();
$('dial').append(dial.el);

let parts = [];
let status = null; // the phone's last answer

function row(p) {
  const li = document.createElement('li');
  const name = document.createElement('b');
  name.textContent = p.name;
  const text = document.createElement('span');
  text.textContent = p.text;
  li.append(name, text);
  return li;
}

function brokenCard(p) {
  const card = document.createElement('section');
  card.className = 'card broken';
  card.dataset.id = p.id;
  const name = document.createElement('b');
  name.textContent = p.name;
  const text = document.createElement('span');
  text.textContent = p.text;
  const button = document.createElement('button');
  button.className = 'primary';
  button.textContent = 'Fix this';
  button.onclick = () => openFix(p.id);
  card.append(name, text, button);
  return card;
}

let drawn = '';
function draw(next) {
  parts = next;
  const bad = parts.filter(p => p.ok === false);
  const look = JSON.stringify(parts);
  if (look !== drawn) { // or a button could be redrawn under the finger
    drawn = look;
    dial.update(parts);
    $('dialTitle').textContent = !bad.length ? 'Everything’s working' : bad.length === 1 ? '1 thing to fix' : bad.length + ' things to fix';
    document.title = (bad.length ? '⚠ ' : '✓ ') + 'Booth status';
    $('broken').replaceChildren(...bad.map(brokenCard));
    const fine = parts.filter(p => p.ok);
    $('fineCard').hidden = !fine.length;
    $('fine').replaceChildren(...fine.map(row));
  }

  const known = parts.filter(p => p.ok !== null);
  const changed = before ? known.filter(p => before[p.id] !== undefined && before[p.id] !== p.ok) : bad;
  if (changed.length) {
    for (const p of changed) events.unshift({at: Date.now(), ok: p.ok, text: p.name + ': ' + p.text});
    events = events.slice(0, 40);
    try { localStorage.setItem(EVENTS, JSON.stringify(events)); } catch (e) { /* only for this visit */ }
    if (before) tell(!bad.length);
    drawEvents();
  }
  before = {...before, ...Object.fromEntries(known.map(p => [p.id, p.ok]))};
  checkFix();
}

let misses = 0;
let pollTimer;
async function poll() {
  clearTimeout(pollTimer);
  try {
    const r = await fetch('/api/status', {cache: 'no-store'});
    if (r.status === 401) {
      if (!leaving) location.replace('/login?next=/status.html');
      return;
    }
    if (!r.ok) throw new Error(r.status);
    status = await r.json();
    misses = 0;
    draw([{id: 'phone', name: 'Camera phone', ok: true, text: 'Answering'}, ...boothParts(status, !!app)]);
  } catch (e) {
    // one missed answer is only a Wi-Fi hiccup
    if (++misses >= 2) {
      const others = parts.length > 1 ? parts.slice(1) : boothParts({}, false);
      draw([{id: 'phone', name: 'Camera phone', ok: false, text: 'Not answering'},
        ...others.map(p => ({...p, ok: null, text: 'Can’t tell'}))]);
    }
  }
  pollTimer = setTimeout(poll, 3000);
}

// ---- "Fix this": what to do, with as much of it as possible done from here ----

let fixing = null; // the part that's open
let driveTimer;

function steps(...texts) {
  const list = document.createElement('ol');
  for (const text of texts) {
    const li = document.createElement('li');
    li.textContent = text;
    list.append(li);
  }
  return list;
}

function action(label, onclick) {
  const b = document.createElement('button');
  b.className = 'primary';
  b.textContent = label;
  b.onclick = async () => {
    b.disabled = true;
    try { await onclick(b); } finally { b.disabled = false; }
  };
  return b;
}

function note(text, name = '') {
  const p = document.createElement('p');
  p.className = name;
  p.textContent = text;
  return p;
}

const checkAgain = () => action('Check again', async () => { await poll(); });
const show = (...content) => $('fixBody').replaceChildren(...content);

const fixes = {
  phone: () => show(steps('Wake the camera phone. Hold the screen if it’s in booth mode.', 'Open the booth app.', 'Check that it’s on the same Wi-Fi as this device.'), checkAgain()),
  camera: () => show(steps('Go to the camera phone.', 'Open the booth app and leave it on the screen.', 'It has to be on Camera, not Video.'), checkAgain()),
  battery: () => show(steps('Plug the camera phone into its charger.', 'If it’s plugged in already, try another cable or outlet.'), checkAgain()),
  heat: () => show(steps('Move the phone away from sun and warm lights.', 'Take off its case.', 'Start booth mode on it, which dims the screen.'), checkAgain()),
  uploads() {
    show(note('The photos are safe on the camera phone. This sends everything that’s waiting or didn’t work.'),
      action('Try again now', async b => {
        const r = await fetch('/api/admin/uploads/retry', {method: 'POST'}).catch(() => null);
        b.textContent = r && r.ok ? 'Trying…' : 'That didn’t work, try again';
        setTimeout(() => { b.textContent = 'Try again now'; }, 6000);
      }),
      note('Still stuck? The camera phone probably has no internet. Check its Wi-Fi, or turn on its mobile data.'));
  },
  tablet() {
    const address = status && status.ip ? status.ip + ':' + status.port : '';
    const qr = new Image();
    qr.alt = 'QR code for the booth';
    qr.src = '/api/admin/tablet-qr';
    const box = document.createElement('div');
    box.className = 'qr';
    box.append(qr);
    const other = document.createElement('details');
    const summary = document.createElement('summary');
    summary.textContent = 'It still doesn’t connect';
    other.append(summary,
      note('In the app, tap “Type the address instead” and enter:'), note(address, 'code'),
      note('Or scan this with the tablet’s camera to use its browser instead:'), box);
    show(steps('Put the tablet on the same Wi-Fi as the camera phone.', 'Open Booth Controller on the tablet. It finds the booth by itself.',
      'If it asks, check that the code matches this one:'), note(status ? status.certStart : '', 'code'), note('Waiting for the tablet…', 'waiting'), other);
  },
  drive: () => drive(),
};

/** For when Google no longer accepts the sign-in that's saved on the phone. */
function signInAgain() {
  return action('Sign in to Google again', async () => {
    await fetch('/api/admin/drive', {method: 'DELETE'}).catch(() => {}); // photos wait on the phone
    drive(true);
  });
}

/** Google's sign-in from start to finish, without leaving this page. */
async function drive(start, path = '/connect') {
  clearTimeout(driveTimer);
  let d;
  try {
    const r = await fetch('/api/admin/drive' + (start ? path : ''), start
      ? {method: 'POST', headers: {'Content-Type': 'application/json'}, body: '{"clientId":"","clientSecret":""}'}
      : {cache: 'no-store'});
    d = await r.json();
    if (!r.ok) d = {state: 'disconnected', error: d.error || 'Google didn’t answer', hasSecret: true};
  } catch (e) {
    d = {state: 'disconnected', error: 'The camera phone isn’t answering', hasSecret: true};
  }
  if (fixing !== 'drive') return;
  if (d.state === 'pending') {
    const url = d.verificationUrl;
    const open = action('Copy code and open Google', async () => {
      try { await navigator.clipboard.writeText(d.userCode); } catch (e) { /* it can be typed */ }
      if (phone) location.href = url; // the camera phone's app opens it in the browser
      else window.open(url, '_blank', 'noopener');
    });
    show(...(app ? [steps('On your own phone, open google.com/device', 'Type this code:')] : [note('Tap the button. It copies this code:', 'lead')]),
      note(d.userCode, 'code'), ...(app ? [] : [open]),
      note((app ? '' : 'Paste it there, then ') + (app ? 'Then choose' : 'choose') + ' the booth’s Gmail and tap Allow. This page notices by itself.'),
      note('Waiting for Google…', 'waiting'));
    driveTimer = setTimeout(drive, 3000);
  } else if (d.state === 'connected' && d.problem) {
    const offline = d.problem === 'offline';
    show(note(offline ? 'The camera phone can’t reach Google. New photos are safe on it and upload once it’s back.' : d.problemText),
      ...(offline ? [steps('Check that the camera phone is on a Wi-Fi with internet.', 'If it is, turn on its mobile data.')] : []),
      action('Check again', () => drive(true, '/check')),
      ...(offline ? [] : [signInAgain()]));
  } else if (d.state === 'connected') {
    poll(); // shows that it's fixed
  } else if (!d.hasSecret) {
    show(note('This booth has no Google client yet. Add it on the Host page under Google Drive.'), action('Open the Host page', () => go('/admin')));
  } else {
    show(note(d.error || 'The booth isn’t signed in to Google, so guests can’t get their photos. It takes about a minute.'),
      action('Connect Google Drive', () => drive(true)));
  }
}

function openFix(id) {
  fixing = id;
  $('fixTitle').textContent = 'Fix: ' + parts.find(p => p.id === id).name;
  $('fixClose').textContent = 'Close';
  $('fix').hidden = false;
  fixes[id]();
}

function closeFix() {
  fixing = null;
  clearTimeout(driveTimer);
  $('fix').hidden = true;
}
$('fixClose').onclick = closeFix;

/** Says so as soon as the open problem is gone. */
function checkFix() {
  if (!fixing || !parts.some(p => p.id === fixing && p.ok)) return;
  fixing = null;
  clearTimeout(driveTimer);
  const done = document.createElement('div');
  done.className = 'fixed-dial';
  const tick = healthDial({stroke: 10, gap: 8});
  done.append(tick.el);
  requestAnimationFrame(() => tick.update(parts.map(p => ({ok: p.ok || null})))); // draws itself in
  show(done, note('Fixed!', 'big'));
  setTimeout(() => { if (!fixing) closeFix(); }, 1800);
}

$('dial').onclick = e => {
  const id = e.target.dataset && e.target.dataset.id;
  if (id && parts.some(p => p.id === id && p.ok === false)) openFix(id);
};

$('alerts').onchange = () => {
  localStorage.setItem(ALERTS, $('alerts').checked ? 'on' : 'off');
  if ($('alerts').checked) tell(true); // so it's clear what it sounds like
};
$('back').onclick = () => go('/admin');
drawEvents();
poll();
