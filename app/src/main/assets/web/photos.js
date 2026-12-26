// The host's gallery. In the tablet app, window.BoothApp (see hostlock.js) shares through Android.
const $ = id => document.getElementById(id);
const photoUrl = id => '/api/admin/photos/' + id;
const thumbUrl = id => photoUrl(id) + '/thumb';
const plural = n => n + (n === 1 ? ' photo' : ' photos');
const picked = new Set();
let selecting = false;
let wasHold = false;
let groups = [];
let mode = 'all'; // the slideshow: 'off' | 'all' | 'picked'
let view = 'all'; // which photos the page lists: 'all' | 'in' | 'out'
let shown = '';
let linkUrl = '';
let busy = false;

let toastTimer;
function toast(text) {
  $('toast').textContent = text;
  $('toast').hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { $('toast').hidden = true; }, 3000);
}

async function get(url) {
  const r = await fetch(url, {cache: 'no-store'});
  if ((r.status === 401 || r.status === 403) && !leaving) location.replace('/login?next=/photos');
  if (!r.ok) throw new Error(r.status);
  return r;
}

async function post(url, data) {
  const options = {method: 'POST'};
  if (data) Object.assign(options, {headers: {'Content-Type': 'application/json'}, body: JSON.stringify(data)});
  try {
    const r = await fetch(url, options);
    if (!r.ok) throw new Error(r.status);
    return true;
  } catch (e) {
    toast('That didn’t work, try again');
    return false;
  }
}

let timer;
async function refresh() {
  clearTimeout(timer);
  try {
    const answer = await (await get('/api/admin/photos')).json();
    const key = JSON.stringify(answer);
    if (key !== shown) {
      shown = key;
      groups = answer.groups;
      mode = answer.mode;
      draw();
    }
  } catch (e) {
    $('summary').textContent = 'The camera phone isn’t answering, trying again…';
    shown = '';
  }
  timer = setTimeout(refresh, 5000);
}

const allPhotos = () => groups.flatMap(g => g.photos);
const listed = p => view === 'all' || p.inShow === (view === 'in');
const groupOf = id => groups.find(g => g.photos.some(p => p.id === id));
const groupTitle = g => new Date(g.startedAt).toLocaleString([], {weekday: 'short', hour: 'numeric', minute: '2-digit'});

function button(label, onclick) {
  const b = document.createElement('button');
  b.className = 'pill';
  b.textContent = label;
  b.onclick = onclick;
  return b;
}

function choose(box, key, value) {
  for (const b of $(box).children) {
    b.classList.toggle('selected', b.dataset[key] === value);
    b.setAttribute('aria-checked', b.dataset[key] === value);
  }
}

function draw() {
  const all = allPhotos();
  const ids = new Set(all.map(p => p.id));
  picked.forEach(id => { if (!ids.has(id)) picked.delete(id); });
  const inShow = all.filter(p => p.inShow).length;
  $('summary').textContent = plural(all.length) + ' · ' + groups.length + (groups.length === 1 ? ' group' : ' groups');
  $('showText').textContent = mode === 'off' ? 'Not playing' : inShow
    ? plural(inShow) + (inShow === 1 ? ' plays' : ' play') + ' when nobody’s using the booth'
    : mode === 'picked' ? 'Choose some photos to play' : 'Plays once a group has finished';
  $('play').disabled = mode === 'off' || !inShow;
  choose('mode', 'mode', mode);
  choose('view', 'view', view);

  const sections = groups.map(drawGroup).filter(Boolean);
  $('groups').replaceChildren(...sections);
  $('empty').hidden = sections.length > 0;
  $('empty').textContent = !all.length ? 'No photos yet. Each group shows up here as soon as it takes one.'
    : view === 'in' ? 'No photos in the slideshow yet.' : 'Every photo is in the slideshow.';
  drawPicked();
  if (viewer.current()) drawBig(viewer.current());
}

function drawGroup(group) {
  const photos = group.photos.filter(listed);
  if (!photos.length) return null;
  const section = document.createElement('section');
  const head = document.createElement('div');
  head.className = 'bar';
  const title = document.createElement('h2');
  title.textContent = groupTitle(group);
  const count = document.createElement('small');
  count.textContent = plural(group.photos.length) + (group.current ? ' · here now' : '');
  title.append(count);
  head.append(title);
  if (selecting) {
    head.append(button('Select all', () => {
      const every = photos.every(p => picked.has(p.id));
      photos.forEach(p => every ? picked.delete(p.id) : picked.add(p.id));
      drawPicked();
    }));
  } else if (group.url) head.append(button('QR code', () => showLink(group)));
  const grid = document.createElement('div');
  grid.className = 'grid';
  grid.append(...photos.map(drawTile));
  section.append(head, grid);
  return section;
}

function drawTile(p) {
  const tile = document.createElement('button');
  tile.className = 'shot';
  tile.dataset.id = p.id;
  tile.setAttribute('aria-label', 'Photo');
  const img = new Image();
  img.loading = 'lazy';
  img.alt = '';
  img.draggable = false;
  img.src = thumbUrl(p.id);
  img.onerror = () => { tile.hidden = true; }; // deleted from the phone
  tile.append(img);
  if (mode !== 'off') {
    const mark = document.createElement('span');
    mark.className = p.inShow ? 'mark in' : 'mark';
    mark.textContent = p.inShow ? '▶' : '';
    tile.append(mark);
  }
  const tick = document.createElement('span');
  tick.className = 'tick';
  tick.textContent = '✓';
  tile.append(tick);

  // hold a photo to start selecting, as in other galleries
  let hold;
  tile.onpointerdown = () => {
    wasHold = false;
    hold = setTimeout(() => {
      if (selecting) return;
      wasHold = true;
      picked.add(p.id);
      setSelecting(true);
      if (navigator.vibrate) navigator.vibrate(30);
    }, 450);
  };
  tile.onpointerup = tile.onpointerleave = tile.onpointercancel = () => clearTimeout(hold);
  tile.oncontextmenu = e => e.preventDefault();
  tile.onclick = () => {
    if (wasHold) return void (wasHold = false); // letting go also counts as a tap, on the redrawn tile
    if (!selecting) return openBig(p.id);
    if (!picked.delete(p.id)) picked.add(p.id);
    drawPicked();
  };
  return tile;
}

function setSelecting(on) {
  selecting = on;
  if (!on) picked.clear();
  document.body.classList.toggle('selecting', on);
  $('selecting').textContent = on ? 'Cancel' : 'Select';
  // only the headings change, so the photos stay where they are under the finger
  const y = scrollY;
  draw();
  scrollTo(0, y);
}

function drawPicked() {
  document.querySelectorAll('.shot').forEach(t => {
    t.classList.toggle('on', picked.has(t.dataset.id));
    if (selecting) t.setAttribute('aria-pressed', picked.has(t.dataset.id));
    else t.removeAttribute('aria-pressed');
  });
  $('picked').hidden = !selecting;
  $('pickedCount').textContent = picked.size ? plural(picked.size) + ' selected' : 'Tap the photos you want';
  const chosen = allPhotos().filter(p => picked.has(p.id));
  $('addShow').disabled = !chosen.some(p => !p.inShow);
  $('removeShow').disabled = !chosen.some(p => p.inShow);
  $('share').disabled = !picked.size;
}

/** Puts photos in the slideshow or takes them out. */
async function setInShow(ids, on) {
  // in parts, as the phone takes only short requests
  for (let i = 0; i < ids.length; i += 100) {
    if (!await post('/api/admin/slideshow/photos', {ids: ids.slice(i, i + 100), show: on})) return refresh();
  }
  toast((ids.length === 1 ? 'Photo ' : plural(ids.length) + ' ') + (on ? 'added to' : 'removed from') + ' the slideshow' +
    (on && mode === 'off' ? '. It’s off right now' : ''));
  await refresh();
}

$('addShow').onclick = async () => { await setInShow([...picked], true); setSelecting(false); };
$('removeShow').onclick = async () => { await setInShow([...picked], false); setSelecting(false); };
$('selecting').onclick = () => setSelecting(!selecting);
$('mode').onclick = async e => {
  const to = e.target.dataset.mode;
  if (to && to !== mode && await post('/api/admin/slideshow/' + to)) refresh();
};
$('view').onclick = e => {
  if (!e.target.dataset.view) return;
  view = e.target.dataset.view;
  draw();
};

// ---- one photo ----

const viewer = photoViewer({
  stage: $('bigStage'), url: p => photoUrl(p.id), thumb: p => thumbUrl(p.id),
  onshow: (p, at, count) => {
    $('bigCount').textContent = (at + 1) + ' of ' + count;
    document.querySelector('#bigStage .prev').hidden = at === 0;
    document.querySelector('#bigStage .next').hidden = at === count - 1;
    drawBig(p);
    for (const t of $('film').children) {
      const current = t.dataset.id === p.id;
      t.classList.toggle('current', current);
      if (current) t.scrollIntoView({block: 'nearest', inline: 'center'});
    }
  },
});

function openBig(id) {
  const photos = allPhotos().filter(listed);
  $('big').hidden = false;
  $('film').replaceChildren(...photos.map(p => {
    const t = document.createElement('button');
    t.dataset.id = p.id;
    t.setAttribute('aria-label', 'Show photo');
    const img = new Image();
    img.loading = 'lazy';
    img.alt = '';
    img.src = thumbUrl(p.id);
    t.append(img);
    t.onclick = () => viewer.jump(p.id);
    return t;
  }));
  viewer.open(photos, id);
}

/** The parts that can change while a photo is open. */
function drawBig(p) {
  const group = groupOf(p.id);
  const now = group && group.photos.find(x => x.id === p.id);
  if (!now) return closeBig(); // deleted meanwhile
  $('bigTitle').textContent = groupTitle(group);
  $('bigShow').checked = now.inShow;
  $('bigQr').hidden = !group.url;
}

function closeBig() {
  $('big').hidden = true;
  viewer.close();
  $('film').replaceChildren();
}
document.querySelector('#bigStage .prev').onclick = () => viewer.step(-1);
document.querySelector('#bigStage .next').onclick = () => viewer.step(1);
$('bigClose').onclick = closeBig;
$('bigShow').onchange = () => setInShow([viewer.current().id], $('bigShow').checked);
$('bigQr').onclick = () => showLink(groupOf(viewer.current().id));
$('bigShare').onclick = () => share([viewer.current().id], $('bigShare'));
addEventListener('keydown', e => {
  if ($('big').hidden) return;
  if (e.key === 'ArrowLeft') viewer.step(-1);
  if (e.key === 'ArrowRight') viewer.step(1);
  if (e.key === 'Escape') closeBig();
});

// ---- the guests' own link ----

function showLink(group) {
  linkUrl = group.url;
  $('linkQr').src = '/api/admin/photos/qr/' + encodeURIComponent(group.id);
  $('linkExpiry').textContent = group.expiresAt ? 'Works until ' + new Date(group.expiresAt).toLocaleString([], {dateStyle: 'medium', timeStyle: 'short'}) : '';
  $('link').hidden = false;
}
$('linkClose').onclick = () => { $('link').hidden = true; };
$('linkShare').onclick = async () => {
  if (app || phone) return (app || phone).shareText(linkUrl);
  try {
    await navigator.clipboard.writeText(linkUrl);
    toast('Link copied');
  } catch (e) {
    prompt('Copy this link', linkUrl);
  }
};

// ---- sharing ----

const base64 = blob => new Promise((resolve, reject) => {
  const reader = new FileReader();
  reader.onload = () => resolve(reader.result.slice(reader.result.indexOf(',') + 1));
  reader.onerror = () => reject(reader.error);
  reader.readAsDataURL(blob);
});

/** To the share menu: Android's in the app, the browser's own on a phone. Elsewhere it downloads them. */
async function share(ids, from) {
  if (busy || !ids.length) return;
  if (phone) return phone.sharePhotos(JSON.stringify(ids));
  busy = true;
  const label = from.textContent;
  const reset = () => { from.textContent = label; from.disabled = false; busy = false; };
  from.disabled = true;
  try {
    if (app) app.begin();
    const files = [];
    for (const id of ids) {
      from.textContent = 'Getting ' + (files.length + 1) + ' of ' + ids.length + '…';
      const file = new File([await (await get(photoUrl(id))).blob()], 'photobooth-' + id + '.jpg', {type: 'image/jpeg'});
      files.push(file);
      if (app && !app.add(file.name, await base64(file))) throw new Error('storage');
    }
    if (app) app.send();
    else if (navigator.canShare && navigator.canShare({files}) && navigator.maxTouchPoints) return offer(files, from, reset);
    else files.forEach(download);
  } catch (e) {
    toast('Couldn’t get the photos, try again');
  }
  reset();
}

/** Browsers only open their share menu right after a tap, and getting the photos took a while. */
function offer(files, from, reset) {
  const onclick = from.onclick;
  from.textContent = 'Ready, tap to send';
  from.disabled = false;
  from.onclick = async () => {
    from.onclick = onclick;
    try {
      await navigator.share({files});
    } catch (e) {
      if (e.name !== 'AbortError') files.forEach(download);
    }
    reset();
  };
}

function download(file) {
  const a = document.createElement('a');
  a.href = URL.createObjectURL(file);
  a.download = file.name;
  a.click();
  setTimeout(() => URL.revokeObjectURL(a.href), 60000);
}

$('share').onclick = async () => {
  await share(allPhotos().map(p => p.id).filter(id => picked.has(id)), $('share'));
};
$('done').onclick = () => app ? lock() : go('/admin');
$('settings').onclick = () => go('/admin');
$('settings').hidden = !app; // elsewhere, Back leads there
$('play').onclick = () => lock('/#play');
$('play').hidden = !app;

setSelecting(false);
$('summary').textContent = 'Loading…';
refresh();
