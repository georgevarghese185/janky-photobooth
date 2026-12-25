// The host's gallery. In the tablet app, window.BoothApp (see hostlock.js) shares through Android.
const $ = id => document.getElementById(id);
const photoUrl = id => '/api/admin/photos/' + id;
const plural = n => n + (n === 1 ? ' photo' : ' photos');
const picked = new Set();
let groups = [];
let shown = '';
let bigGroup = null;
let linkUrl = '';
let busy = false;
let slideshow = true;

let toastTimer;
function toast(text) {
  $('toast').textContent = text;
  $('toast').hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { $('toast').hidden = true; }, 4000);
}

async function get(url) {
  const r = await fetch(url, {cache: 'no-store'});
  if ((r.status === 401 || r.status === 403) && !leaving) location.replace('/login?next=/photos');
  if (!r.ok) throw new Error(r.status);
  return r;
}

const button = (label, onclick) => {
  const b = document.createElement('button');
  b.className = 'pill';
  b.textContent = label;
  b.onclick = onclick;
  return b;
};

let timer;
async function refresh() {
  clearTimeout(timer);
  try {
    const s = await (await get('/api/status')).json();
    const problems = boothProblems(s);
    $('health').classList.toggle('error', problems.length > 0);
    $('health').textContent = problems.join(' · ') || 'All good · phone at ' + s.batteryPercent + '%' + (s.charging ? ', charging' : '');
    const answer = await (await get('/api/admin/photos')).json();
    const data = answer.groups;
    slideshow = answer.slideshow;
    $('slideshow').textContent = 'Slideshow: ' + (slideshow ? 'on' : 'off');
    $('slideshow').setAttribute('aria-pressed', slideshow);
    const key = JSON.stringify(data);
    if (key !== shown) {
      shown = key;
      groups = data;
      draw();
    }
  } catch (e) {
    $('health').classList.add('error');
    $('health').textContent = 'Phone unreachable, retrying…';
  }
  timer = setTimeout(refresh, 5000);
}

function draw() {
  const ids = new Set(groups.flatMap(g => g.photos.map(p => p.id)));
  picked.forEach(id => { if (!ids.has(id)) picked.delete(id); });
  $('empty').hidden = groups.length > 0;
  $('groups').replaceChildren(...groups.map(group => {
    const section = document.createElement('section');
    const head = document.createElement('div');
    head.className = 'bar';
    const title = document.createElement('h2');
    title.textContent = new Date(group.startedAt).toLocaleString([], {weekday: 'short', hour: 'numeric', minute: '2-digit'});
    const count = document.createElement('small');
    count.textContent = plural(group.photos.length) + (group.current ? ' · taking photos now' : '');
    title.append(count);
    head.append(title);
    if (group.url) head.append(button('QR code', () => showLink(group)));
    head.append(button('Select all', () => {
      const all = group.photos.every(p => picked.has(p.id));
      group.photos.forEach(p => all ? picked.delete(p.id) : picked.add(p.id));
      drawPicked();
    }));
    const grid = document.createElement('div');
    grid.className = 'grid';
    for (const p of group.photos) {
      const tile = document.createElement('div');
      tile.className = p.hidden ? 'shot off' : 'shot';
      tile.dataset.id = p.id;
      const open = document.createElement('button');
      open.setAttribute('aria-label', 'Open photo');
      const img = new Image();
      img.loading = 'lazy';
      img.alt = '';
      img.src = photoUrl(p.id) + '/thumb';
      img.onerror = () => { tile.classList.add('gone'); };
      open.append(img);
      open.onclick = () => showBig(group, p.id);
      const pick = document.createElement('button');
      pick.className = 'pick';
      pick.setAttribute('aria-label', 'Select photo');
      pick.textContent = '✓';
      pick.onclick = () => {
        if (!picked.delete(p.id)) picked.add(p.id);
        drawPicked();
      };
      tile.append(open, pick);
      grid.append(tile);
    }
    section.append(head, grid);
    return section;
  }));
  drawPicked();
}

const allHidden = () => groups.every(g => g.photos.every(p => p.hidden || !picked.has(p.id)));

function drawPicked() {
  document.querySelectorAll('.shot').forEach(t => {
    const on = picked.has(t.dataset.id);
    t.classList.toggle('on', on);
    t.lastChild.setAttribute('aria-pressed', on);
  });
  $('picked').hidden = !picked.size;
  $('pickedCount').textContent = plural(picked.size) + ' selected';
  $('hide').textContent = allHidden() ? 'Show in slideshow' : 'Hide from slideshow';
}

// ---- one photo, swiping through its group ----

function showBig(group, id) {
  bigGroup = group;
  $('strip').replaceChildren(...group.photos.map(p => {
    const img = new Image();
    img.loading = 'lazy';
    img.alt = '';
    img.src = photoUrl(p.id);
    return img;
  }));
  $('big').hidden = false;
  $('strip').scrollLeft = group.photos.findIndex(p => p.id === id) * $('strip').clientWidth;
  drawBig();
}

const bigIndex = () => Math.round($('strip').scrollLeft / ($('strip').clientWidth || 1));
function drawBig() {
  if (bigGroup) $('bigTitle').textContent = 'Photo ' + (bigIndex() + 1) + ' of ' + bigGroup.photos.length;
}
function closeBig() {
  $('big').hidden = true;
  $('strip').replaceChildren();
  bigGroup = null;
}
$('strip').onscroll = drawBig;
$('bigClose').onclick = closeBig;
$('bigShare').onclick = () => share([bigGroup.photos[bigIndex()].id], $('bigShare'));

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

$('share').onclick = () => share(groups.flatMap(g => g.photos.map(p => p.id)).filter(id => picked.has(id)), $('share'));
async function post(url) {
  try {
    const r = await fetch(url, {method: 'POST'});
    if (!r.ok) throw new Error(r.status);
  } catch (e) {
    toast('That didn’t work, try again');
  }
}
$('slideshow').onclick = async () => {
  await post('/api/admin/slideshow/' + (slideshow ? 'off' : 'on'));
  refresh();
};
$('hide').onclick = async () => {
  const to = allHidden() ? 'show' : 'hide';
  for (const id of picked) await post('/api/admin/slideshow/' + to + '/' + id);
  picked.clear();
  refresh();
};
$('clear').onclick = () => { if (!busy) { picked.clear(); drawPicked(); } };
$('done').onclick = () => app ? lock() : go('/admin');
$('settings').onclick = () => go('/admin');
$('settings').hidden = !app; // elsewhere, Done leads there
$('play').onclick = () => {
  if (!slideshow) return toast('Turn the slideshow on first');
  lock('/#play');
};
$('play').hidden = !app;

refresh();
