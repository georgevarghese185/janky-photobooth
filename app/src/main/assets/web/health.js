/** What the host should look at, from /api/status. Empty if all is well. Used by the booth and the gallery. */
function boothProblems(s) {
  const list = [];
  const upload = s.upload || {};
  if (s.driveConnected === false) list.push('Google Drive isn’t connected');
  else if (upload.state === 'retrying') list.push('Uploads are having trouble');
  if (upload.failed) list.push(upload.failed + (upload.failed === 1 ? ' upload failed' : ' uploads failed'));
  if (s.batteryPercent >= 0 && s.batteryPercent <= 25 && !s.charging) list.push('Phone battery is at ' + s.batteryPercent + '%');
  if (s.batteryTempC >= 43) list.push('The phone is hot (' + Math.round(s.batteryTempC) + ' °C)');
  return list;
}
