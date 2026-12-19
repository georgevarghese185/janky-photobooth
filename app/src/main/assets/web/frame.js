/**
 * Draws the photo frame over the live preview. The preview takes the frame's shape and the video is
 * center-cropped to fill it, which is what the phone does to the photo.
 * Without a frame the preview has the video's shape.
 */
/** Flips the preview and its frame together, so guests see themselves as in a mirror. */
function showMirrored(on) {
  const t = on ? 'scaleX(-1)' : '';
  document.getElementById('live').style.transform = t;
  document.getElementById('overlay').style.transform = t;
}

function showFrame(frame, width, height) {
  const box = document.getElementById('frame');
  const overlay = document.getElementById('overlay');
  const src = frame ? '/api/overlay/' + frame.name : null;
  if (overlay.getAttribute('src') !== src) {
    if (src) overlay.src = src;
    else overlay.removeAttribute('src');
  }
  overlay.hidden = !frame;
  document.body.classList.toggle('framed', !!frame);
  const shape = frame || (width && height ? {width, height} : null);
  if (shape) box.style.setProperty('--ar', shape.width / shape.height);
}
