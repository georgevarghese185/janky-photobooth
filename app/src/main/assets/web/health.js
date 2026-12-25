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

/** A ring with one piece per part: green if it's fine, red if not, grey if nobody can tell. */
function statusRing(parts) {
  const NS = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(NS, 'svg');
  svg.setAttribute('viewBox', '0 0 100 100');
  svg.setAttribute('class', 'parts-ring');
  svg.setAttribute('aria-hidden', 'true');
  const gap = 9; // degrees, which the round ends mostly fill
  const each = 360 / parts.length;
  const at = degrees => {
    const a = (degrees - 90) * Math.PI / 180;
    return (50 + 44 * Math.cos(a)).toFixed(2) + ' ' + (50 + 44 * Math.sin(a)).toFixed(2);
  };
  parts.forEach((p, i) => {
    const path = document.createElementNS(NS, 'path');
    path.setAttribute('d', 'M' + at(i * each + gap / 2) + 'A44 44 0 ' + (each - gap > 180 ? 1 : 0) + ' 1 ' + at((i + 1) * each - gap / 2));
    path.setAttribute('class', p.ok === null ? 'unknown' : p.ok ? 'ok' : 'bad');
    path.dataset.id = p.id;
    svg.append(path);
  });
  return svg;
}
