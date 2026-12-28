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
  // the phone asks Google every half a minute, so this isn't just whether it has signed in once
  const drive = s.driveConnected === false ? 'Not connected'
    : {full: 'No space left', refused: 'Signed in, but not working', offline: 'Can’t reach Google'}[s.driveProblem];
  return [
    {id: 'camera', name: 'Camera', ok: !!s.cameraInForeground, text: s.cameraInForeground ? 'On and ready' : 'Not running'},
    {id: 'tablet', name: 'Tablet', ok: tablet, text: tablet ? 'Connected' : 'Not connected'},
    {id: 'drive', name: 'Google Drive', ok: !drive, text: drive || (s.driveChecked === false ? 'Checking…' : 'Working')},
    {id: 'uploads', name: 'Photo uploads', ok: !stuck,
      text: upload.failed ? upload.failed + ' couldn’t upload' : stuck ? 'Having trouble, still trying' : waiting ? waiting + ' on the way' : 'All uploaded'},
    {id: 'battery', name: 'Phone battery', ok: !low, text: s.batteryPercent + '%' + (s.charging ? ', charging' : ', not charging')},
    {id: 'heat', name: 'Phone temperature', ok: !hot, text: temp === null ? 'Unknown' : temp + ' °C' + (hot ? ', too hot' : '')},
  ];
}
