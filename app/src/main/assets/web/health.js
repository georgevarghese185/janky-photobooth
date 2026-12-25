/**
 * Every part of the booth with how it's doing, from /api/status: {id, name, ok, text}.
 * Used by the booth's lock dot, the host page and the status page, so they always agree.
 * [here] is true on the tablet itself, which can't be missing then.
 */
function boothParts(s, here) {
  const upload = s.upload || {};
  const temp = s.batteryTempC === null || s.batteryTempC === undefined ? null : Math.round(s.batteryTempC);
  const hot = temp !== null && temp >= 43;
  const low = s.batteryPercent >= 0 && s.batteryPercent <= 25 && !s.charging;
  const tablet = here || s.tabletConnected !== false;
  const stuck = upload.state === 'retrying' || upload.failed > 0;
  const waiting = upload.pending || 0;
  return [
    {id: 'camera', name: 'Camera', ok: !!s.cameraInForeground, text: s.cameraInForeground ? 'On and ready' : 'Not running'},
    {id: 'tablet', name: 'Tablet', ok: tablet, text: tablet ? 'Connected' : 'Not connected'},
    {id: 'drive', name: 'Google Drive', ok: s.driveConnected !== false, text: s.driveConnected === false ? 'Not connected' : 'Connected'},
    {id: 'uploads', name: 'Photo uploads', ok: !stuck,
      text: upload.failed ? upload.failed + ' couldn’t upload' : stuck ? 'Having trouble, still trying' : waiting ? waiting + ' on the way' : 'All uploaded'},
    {id: 'battery', name: 'Phone battery', ok: !low, text: s.batteryPercent + '%' + (s.charging ? ', charging' : ', not charging')},
    {id: 'heat', name: 'Phone temperature', ok: !hot, text: temp === null ? 'Unknown' : temp + ' °C' + (hot ? ', too hot' : '')},
  ];
}

/**
 * The booth at a glance: a coloured circle with a tick, or how many things to fix, and around it a
 * slim ring with one piece per part. Green is fine, red isn't, grey means nobody can tell.
 */
function statusDial(parts) {
  const NS = 'http://www.w3.org/2000/svg';
  const make = (name, attributes, parent) => {
    const el = document.createElementNS(NS, name);
    for (const [key, value] of Object.entries(attributes)) el.setAttribute(key, value);
    if (parent) parent.append(el);
    return el;
  };
  const bad = parts.filter(p => p.ok === false).length;
  const svg = make('svg', {viewBox: '0 0 200 200', class: 'dial ' + (bad ? 'bad' : 'good'), 'aria-hidden': 'true'});
  // soft circles that drift behind the ring
  make('circle', {cx: 100, cy: 100, r: 78, class: 'halo'}, svg);
  make('circle', {cx: 100, cy: 100, r: 78, class: 'halo late'}, svg);

  const ring = make('g', {class: 'pieces'}, svg);
  const R = 86, each = 360 / parts.length, gap = 7;
  const at = degrees => {
    const a = (degrees - 90) * Math.PI / 180;
    return (100 + R * Math.cos(a)).toFixed(2) + ' ' + (100 + R * Math.sin(a)).toFixed(2);
  };
  parts.forEach((p, i) => {
    make('path', {
      d: 'M' + at(i * each + gap / 2) + 'A' + R + ' ' + R + ' 0 0 1 ' + at((i + 1) * each - gap / 2),
      class: p.ok === null ? 'unknown' : p.ok ? 'ok' : 'bad', 'data-id': p.id || '',
    }, ring);
  });

  const orb = make('g', {class: 'orb'}, svg);
  make('circle', {cx: 100, cy: 100, r: 62}, orb);
  if (bad) make('text', {x: 100, y: 100}, orb).textContent = bad;
  else make('path', {d: 'M78 101l15 15 30-32'}, orb);
  return svg;
}
