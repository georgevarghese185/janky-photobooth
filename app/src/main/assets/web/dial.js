/**
 * The health indicator, the same on the host and the status page: a tinted circle with a tick or the
 * number of things to fix, and around it a ring with one segment per part of the booth.
 *
 * Everything is drawn in a 200 x 200 box around one centre. The gap is measured between the rounded
 * ends that are seen, not between the arcs under them, so it's even at any stroke width.
 *
 * [stroke] and [gap] are in that box's units: a small dial needs more of both to look the same.
 */
function healthDial({stroke = 7, gap = 8, segments = 7} = {}) {
  const NS = 'http://www.w3.org/2000/svg';
  const C = 100;
  const R = C - stroke / 2 - 1; // the ring touches the edge of the box
  const INNER = R - stroke / 2 - 15;
  const make = (name, attributes, parent) => {
    const el = document.createElementNS(NS, name);
    for (const [key, value] of Object.entries(attributes)) el.setAttribute(key, value);
    if (parent) parent.append(el);
    return el;
  };
  const el = make('svg', {viewBox: '0 0 200 200', class: 'dial waiting', role: 'img', 'aria-label': 'Checking the booth'});
  const ring = make('g', {class: 'dial-ring'}, el);
  const middle = make('g', {class: 'dial-middle'}, el);
  make('circle', {cx: C, cy: C, r: INNER, class: 'dial-face'}, middle);
  // both strokes at 45 degrees, in a box centred on 100,100
  make('path', {d: 'M76.500 98.750L93.250 115.500L123.500 85.250', pathLength: 1, class: 'dial-tick', transform: 'translate(0 -.375)'}, middle);
  // digits are 0.7 em tall in Outfit, so this baseline centres them
  const SIZE = 64;
  const count = make('text', {x: C, y: C + SIZE * 0.35, 'font-size': SIZE, class: 'dial-count'}, middle);

  const point = degrees => {
    const a = (degrees - 90) * Math.PI / 180;
    return (C + R * Math.cos(a)).toFixed(3) + ' ' + (C + R * Math.sin(a)).toFixed(3);
  };

  function build(n) {
    const each = 360 / n;
    const inset = (gap + stroke) / R * 180 / Math.PI / 2; // half the gap, plus a rounded end
    ring.replaceChildren();
    for (let i = 0; i < n; i++) {
      const d = 'M' + point(i * each + inset) + 'A' + R + ' ' + R + ' 0 ' + (each - 2 * inset > 180 ? 1 : 0) + ' 1 ' + point((i + 1) * each - inset);
      make('path', {d, class: 'dial-segment', 'stroke-width': stroke}, ring);
      make('path', {d, class: 'dial-touch'}, ring); // easier to hit than the slim one
    }
  }
  build(segments);

  let shown = null;
  return {
    el,
    /** parts: [{id, ok}], where ok is true, false, or null if nobody can tell. */
    update(parts) {
      if (ring.children.length !== parts.length * 2) build(parts.length);
      parts.forEach((p, i) => {
        const state = p.ok === null || p.ok === undefined ? 'unknown' : p.ok ? 'fine' : 'broken';
        ring.children[i * 2].setAttribute('class', 'dial-segment ' + state);
        ring.children[i * 2 + 1].dataset.id = p.id || '';
      });
      const broken = parts.filter(p => p.ok === false).length;
      el.setAttribute('class', 'dial ' + (broken ? 'broken' : 'fine'));
      el.setAttribute('aria-label', !broken ? 'Everything’s working' : broken === 1 ? '1 thing to fix' : broken + ' things to fix');
      if (broken) { // else the last number fades out as it is
        count.textContent = broken;
        count.setAttribute('x', broken === 1 ? C + 1.5 : C); // the 1 has its ink on the left
      }
      if (shown !== null && shown !== broken && !matchMedia('(prefers-reduced-motion: reduce)').matches) {
        middle.animate([{transform: 'scale(1)'}, {transform: 'scale(0.94)', offset: 0.35}, {transform: 'scale(1)'}],
          {duration: 520, easing: 'cubic-bezier(0.3, 0, 0.2, 1)'});
      }
      shown = broken;
    },
  };
}
