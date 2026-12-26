/**
 * For the host's pages. In the tablet app (window.BoothApp) guests use the same screen, so leaving
 * these pages, or forgetting them, locks them again. On the host's own phone they stay open.
 */
const app = window.BoothApp;
const phone = window.BoothHost; // these pages opened on the camera phone itself
let leaving = false; // answers that come in now must not send us to the login page
let moving = false; // to another of the host's pages

/** To another host page. Replaces this one, so Back always leads to the booth. */
function go(url) {
  moving = true;
  location.replace(url);
}

/** Signs the host out before the guests get the tablet back. */
async function lock(to = '/') {
  leaving = true;
  if (app && app.park) {
    app.park(); // keeps the login behind the tablet's fingerprint lock
  } else {
    try {
      await fetch('/api/logout', {method: 'POST'});
    } catch (e) { /* pagehide tries once more */ }
  }
  location.replace(to);
}

if (app) {
  addEventListener('pagehide', () => {
    if (moving) return;
    leaving = true;
    if (app.park) app.park();
    else fetch('/api/logout', {method: 'POST', keepalive: true});
  });
  let idle;
  const wait = () => {
    clearTimeout(idle);
    idle = setTimeout(() => lock(), 3 * 60 * 1000);
  };
  addEventListener('pointerdown', wait);
  addEventListener('keydown', wait);
  wait();
}
