/**
 * Every part of the booth with how it's doing, from /api/status: {id, name, ok, text, fix}.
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
    {id: 'camera', name: 'Camera', ok: !!s.cameraInForeground, text: s.cameraInForeground ? 'On and ready' : 'Not running',
      fix: 'Open the booth app on the camera phone.'},
    {id: 'tablet', name: 'Tablet', ok: tablet, text: tablet ? 'Connected' : 'Not connected',
      fix: 'Open Booth Controller on the tablet, on the same Wi-Fi.'},
    {id: 'drive', name: 'Google Drive', ok: s.driveConnected !== false, text: s.driveConnected === false ? 'Not connected' : 'Connected',
      fix: 'On the camera phone, open Booth setup and tap Connect Google Drive.'},
    {id: 'uploads', name: 'Photo uploads', ok: !stuck,
      text: upload.failed ? upload.failed + ' couldn’t upload' : stuck ? 'Having trouble, still trying' : waiting ? waiting + ' on the way' : 'All uploaded',
      fix: upload.failed ? 'They’re safe on the phone. Share them from All photos.' : 'Usually the internet. Photos are safe and go up once it’s back.'},
    {id: 'battery', name: 'Phone battery', ok: !low, text: s.batteryPercent + '%' + (s.charging ? ', charging' : ', not charging'),
      fix: 'Plug in the camera phone.'},
    {id: 'heat', name: 'Phone temperature', ok: !hot, text: temp === null ? 'Unknown' : temp + ' °C' + (hot ? ', too hot' : ''),
      fix: 'Move it out of the sun or away from lights, and take off its case.'},
  ];
}
