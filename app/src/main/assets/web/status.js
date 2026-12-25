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

function draw(parts) {
  const bad = parts.filter(p => !p.ok);
  $('now').className = 'card ' + (bad.length ? 'bad' : 'good');
  $('nowTitle').textContent = !bad.length ? 'Everything’s working' : bad.length === 1 ? '1 thing needs a look' : bad.length + ' things need a look';
  $('nowText').textContent = 'Checked ' + new Date().toLocaleTimeString([], {hour: 'numeric', minute: '2-digit', second: '2-digit'});
  document.title = (bad.length ? '⚠ ' : '✓ ') + 'Booth status';
  $('parts').replaceChildren(...parts.map(p => {
    const card = document.createElement('div');
    card.className = 'card part ' + (p.ok ? 'ok' : 'bad');
    const name = document.createElement('b');
    name.textContent = p.name;
    const text = document.createElement('span');
    text.textContent = p.text;
    card.append(name, text);
    if (!p.ok) {
      const fix = document.createElement('small');
      fix.textContent = p.fix;
      card.append(fix);
    }
    return card;
  }));

  const now = Object.fromEntries(parts.map(p => [p.id, p.ok]));
  const changed = before ? parts.filter(p => before[p.id] !== undefined && before[p.id] !== p.ok) : bad;
  if (changed.length) {
    const known = before;
    for (const p of changed) events.unshift({at: Date.now(), ok: p.ok, text: p.name + ': ' + p.text});
    events = events.slice(0, 40);
    try { localStorage.setItem(EVENTS, JSON.stringify(events)); } catch (e) { /* only for this visit */ }
    if (known) tell(!bad.length);
  }
  before = now;
  drawEvents();
}

let misses = 0;
async function poll() {
  try {
    const r = await fetch('/api/status', {cache: 'no-store'});
    if (r.status === 401) {
      if (!leaving) location.replace('/login?next=/status.html');
      return;
    }
    if (!r.ok) throw new Error(r.status);
    const s = await r.json();
    misses = 0;
    draw([{id: 'phone', name: 'Camera phone', ok: true, text: 'Answering', fix: ''}, ...boothParts(s, !!app)]);
  } catch (e) {
    // one missed answer is only a Wi-Fi hiccup
    if (++misses >= 2) draw([{id: 'phone', name: 'Camera phone', ok: false, text: 'Not answering',
      fix: 'Check that it’s on, that the booth app is open, and that both are on the same Wi-Fi.'}]);
  }
  setTimeout(poll, 3000);
}

$('alerts').onchange = () => {
  localStorage.setItem(ALERTS, $('alerts').checked ? 'on' : 'off');
  if ($('alerts').checked) tell(true); // so it's clear what it sounds like
};
$('back').onclick = () => go('/admin');
drawEvents();
poll();
