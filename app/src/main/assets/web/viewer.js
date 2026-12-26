/**
 * A full-screen photo viewer: swipe to the next photo, pinch or double-tap to zoom. The same
 * gestures as the guests' own download page. Three images take turns, so nothing flickers.
 *
 * options: stage (element), url(item), thumb(item), onshow(item).
 */
function photoViewer({stage, url, thumb, onshow}) {
  const SLIDE_MS = 230;
  const MAX_ZOOM = 5;
  const slides = [0, 1, 2].map(() => {
    const img = document.createElement('img');
    img.alt = '';
    img.draggable = false;
    stage.append(img);
    return img;
  });
  const pointers = new Map(); // fingers on the photo, by pointerId
  const zoom = {scale: 1, x: 0, y: 0};
  let list = [];
  let at = -1;
  let swipe = null; // where a one-finger swipe started
  let sliding = 0;
  let lastTap = null;

  function fill(img, item) {
    if (!item) {
      img.removeAttribute('src');
      img.style.backgroundImage = '';
      img.dataset.id = '';
    } else if (img.dataset.id !== item.id) {
      img.dataset.id = item.id;
      img.style.backgroundImage = 'url("' + thumb(item) + '")'; // until the big one is there
      img.src = url(item);
    }
  }

  function draw(drag = 0) {
    slides[0].style.transform = 'translateX(calc(-100% - 16px + ' + drag + 'px))';
    slides[1].style.transform = 'translate(' + (zoom.x + drag) + 'px, ' + zoom.y + 'px) scale(' + zoom.scale + ')';
    slides[2].style.transform = 'translateX(calc(100% + 16px + ' + drag + 'px))';
  }

  function show(index) {
    at = index;
    swipe = null;
    Object.assign(zoom, {scale: 1, x: 0, y: 0});
    slides.forEach((img, i) => {
      img.style.transition = '';
      fill(img, list[at + i - 1]);
    });
    draw();
    onshow(list[at], at, list.length);
  }

  function slide(by) {
    for (const img of slides) img.style.transition = 'transform ' + SLIDE_MS + 'ms ease-out';
    draw(-by * (stage.clientWidth + 16));
    sliding = setTimeout(() => settle(by), SLIDE_MS);
  }

  function settle(by) {
    clearTimeout(sliding);
    sliding = 0;
    if (!list[at + by]) by = 0;
    if (by > 0) slides.push(slides.shift());
    if (by < 0) slides.unshift(slides.pop());
    show(at + by);
  }

  function step(by) {
    if (sliding || at < 0) return;
    Object.assign(zoom, {scale: 1, x: 0, y: 0});
    slide(list[at + by] ? by : 0);
  }

  function clamp() {
    const img = slides[1];
    const fit = Math.min(img.clientWidth / img.naturalWidth, img.clientHeight / img.naturalHeight) || 0;
    const limit = (natural, box) => Math.max(0, (natural * fit * zoom.scale - box) / 2);
    const x = limit(img.naturalWidth, img.clientWidth);
    const y = limit(img.naturalHeight, img.clientHeight);
    zoom.x = Math.min(x, Math.max(-x, zoom.x));
    zoom.y = Math.min(y, Math.max(-y, zoom.y));
  }

  const fromCentre = (x, y) => {
    const box = stage.getBoundingClientRect();
    return {x: x - box.left - box.width / 2, y: y - box.top - box.height / 2};
  };

  function zoomTo(scale, before, after = before) {
    scale = Math.min(MAX_ZOOM, Math.max(1, scale));
    const ratio = scale / zoom.scale;
    zoom.x = after.x - (before.x - zoom.x) * ratio;
    zoom.y = after.y - (before.y - zoom.y) * ratio;
    zoom.scale = scale;
    clamp();
    draw();
  }

  function pinch() {
    const [a, b] = [...pointers.values()];
    return {...fromCentre((a.x + b.x) / 2, (a.y + b.y) / 2), apart: Math.hypot(a.x - b.x, a.y - b.y) || 1};
  }

  stage.onpointerdown = e => {
    if (e.button || e.target.closest('button')) return;
    if (sliding) { // a quick second swipe doesn't wait for the first to finish
      const shift = new DOMMatrix(getComputedStyle(slides[1]).transform).m41;
      settle(Math.abs(shift) < stage.clientWidth / 8 ? 0 : -Math.sign(shift));
    }
    try { stage.setPointerCapture(e.pointerId); } catch (x) { /* the finger is already up */ }
    pointers.set(e.pointerId, {x: e.clientX, y: e.clientY});
    swipe = pointers.size === 1 && zoom.scale === 1 ? {x: e.clientX, y: e.clientY} : null;
    if (pointers.size > 1) {
      lastTap = null;
      draw();
    }
  };

  // no browser gesture of its own, or it would swallow a tap right after a swipe
  stage.addEventListener('touchstart', e => { if (!e.target.closest('button')) e.preventDefault(); }, {passive: false});

  stage.onpointermove = e => {
    const last = pointers.get(e.pointerId);
    if (!last) return;
    const before = pointers.size === 2 && pinch();
    const now = {x: e.clientX, y: e.clientY};
    pointers.set(e.pointerId, now);
    if (before) {
      const after = pinch();
      zoomTo(zoom.scale * after.apart / before.apart, before, after);
    } else if (swipe) {
      const dx = now.x - swipe.x;
      draw(list[at + (dx > 0 ? -1 : 1)] ? dx : dx / 3); // resists at both ends
    } else if (zoom.scale > 1 && pointers.size === 1) {
      zoom.x += now.x - last.x;
      zoom.y += now.y - last.y;
      clamp();
      draw();
    }
  };

  stage.onpointerup = stage.onpointercancel = e => {
    if (!pointers.delete(e.pointerId)) return;
    const from = swipe;
    swipe = null;
    if (e.type === 'pointercancel') return void (from && slide(0));
    const dx = from ? e.clientX - from.x : 0;
    const dy = from ? e.clientY - from.y : 0;
    if (Math.abs(dx) >= 45 && Math.abs(dx) > Math.abs(dy)) return step(dx < 0 ? 1 : -1);
    if (from && Math.abs(dx) > 8) return slide(0);
    if (pointers.size) return;
    draw();
    const quick = lastTap && e.timeStamp - lastTap.time < 300 && Math.hypot(e.clientX - lastTap.x, e.clientY - lastTap.y) < 30;
    lastTap = quick ? null : {time: e.timeStamp, x: e.clientX, y: e.clientY};
    if (quick) zoomTo(zoom.scale > 1 ? 1 : 2.5, fromCentre(e.clientX, e.clientY));
  };

  return {
    step,
    current: () => list[at],
    open(items, id) {
      list = items;
      show(Math.max(0, items.findIndex(i => i.id === id)));
    },
    jump: id => { if (!sliding) show(list.findIndex(i => i.id === id)); },
    close() {
      clearTimeout(sliding);
      sliding = 0;
      pointers.clear();
      slides.forEach(img => fill(img, null));
      list = [];
      at = -1;
    },
  };
}
