# Phase 7 Implementation: End session + share QR

Step-by-step instructions for Phase 7 of [PLAN.md](../../PLAN.md). Read [CLAUDE.md](../../CLAUDE.md) and [PHOTOBOOTH.md](../../PHOTOBOOTH.md) first. Phases 1–6 are done; their notes are in [docs/archive/](./). Phase 6 ([phase-6-implementation.md](phase-6-implementation.md)) matters most here: this phase extends its `UploadQueue`.

**Goal:** "End session" on the tablet shows an upload progress view. When the session's uploads and deletes are done, the phone makes the session's Drive folder "anyone with the link can view" and the tablet shows a full-screen QR code of the folder link with guest instructions. A **"Let's go again"** button (locked for the first 10 s) starts a fresh session. If the uploads stall for 60 s, the tablet shows a short message and starts a fresh session on its own.

**Out of scope:** admin queue view, manual "retry failed", a list of past share links, thermal status, auto-reconnect (Phase 8). Don't add them.

## Decisions already made (don't revisit)
- **Session lifecycle:** `active` → `ending` → `shared` → ("Let's go again") → a new `active` session. The session id stays the same from End until "Let's go again". The state lives on the phone and is persisted, so a reloaded tablet or a restarted app comes back to the right screen.
- **Sharing is an op in the upload queue** (new op type `share`), enqueued by End. The queue is strictly FIFO, so it runs only after every upload and delete of that session that came before it. It gets the queue's retry, backoff, "wait for Drive" and restart handling for free. Uploads that failed permanently were already skipped, so they don't block sharing.
- **End is hidden while the strip is empty.** If an empty End still arrives (stale tablet), the phone just starts a new session: no folder, no QR.
- **Drive not connected when End is pressed:** give up at once (see next point); don't wait 60 s.
- **Give up after 60 s without progress.** "Progress" = the queue finished or failed an op (any session), or the queue is currently `working` (an upload is in flight). If neither happened for 60 s while the session is `ending`, the phone gives up: it starts a new session and attaches a short guest notice that the tablet shows for 8 s. A slow but moving upload never triggers it; a dead network or a disconnected Drive does.
- **On give-up the share op stays queued.** The old session's uploads keep draining in the background, and the folder gets shared once Drive recovers. Nobody sees that link on the tablet; the admin can find the folder in Drive by its timestamp name.
- **A share op fails permanently after 5 failed attempts** (any retryable error; "Drive not connected" doesn't count as an attempt, as in Phase 6). Otherwise a Workspace account that forbids link sharing (403) would block the FIFO queue forever. A share op that fails permanently while its session is still `ending` gives up at once (same as the 60 s give-up).
- **No way back to shooting** once End is confirmed. More photos = "Let's go again" = a new session with its own folder and QR.
- **"Let's go again"** can be pressed by anyone (guest role). It's disabled for the first 10 s after the QR appears on that tablet, with a countdown in its label. No confirm dialog. The 10 s lock is tablet-side only.
- **The QR is drawn on the phone** with zxing (already a dependency) as SVG, served by the phone. It only ever encodes the current session's share link. No QR library in the web app.
- **Link:** the folder's `webViewLink` from the Drive API, not a hand-built URL.
- **No new dependencies.** No new permissions.

## Files at a glance
All under `app/src/main/`.

| File | Change |
|---|---|
| `java/app/grapheneos/camera/photobooth/Drive.kt` | `shareFolder()` |
| `java/app/grapheneos/camera/photobooth/UploadQueue.kt` | `share` op, `shareUrl` per session, attempt cap, progress helpers |
| `java/app/grapheneos/camera/photobooth/PhotoboothSession.kt` | state machine, watchdog, notice, persistence |
| `java/app/grapheneos/camera/photobooth/RemoteCapture.kt` | `endSession()` on the main thread; refuse captures unless `active` |
| `java/app/grapheneos/camera/photobooth/PhotoboothServer.kt` | end/next/QR routes; refuse deletes unless `active` |
| `java/app/grapheneos/camera/photobooth/PhotoboothService.kt` | `PhotoboothSession.resume()` after `UploadQueue.init` |
| `java/app/grapheneos/camera/photobooth/QrSvg.kt` | **new:** text → SVG QR |
| `assets/web/index.html`, `app.js`, `app.css` | share overlay, notice, End visibility |

## Step 1: `Drive.kt`

Add one public call next to the other photo calls. It blocks; never call it on the main thread.

```kotlin
/** Makes the folder viewable by anyone with the link, and returns that link. */
fun shareFolder(folderId: String): String
```
1. `require(ID_REGEX.matches(folderId))`.
2. `POST $API/files/<folderId>/permissions?fields=id` via `driveCall` + `GoogleHttp.postJson`, body:
   ```json
   {"role": "reader", "type": "anyone", "allowFileDiscovery": false}
   ```
   - 404 → `throw DriveException(SESSION_FOLDER_MISSING, 404)` (the queue already clears the folder id and retries on that message).
   - Calling this twice is harmless: Drive keeps a single "anyone" permission. So a retry after a lost reply needs no lookup.
3. `GET $API/files/<folderId>?fields=webViewLink` via `driveCall` + `GoogleHttp.get`.
   - 404 → same `SESSION_FOLDER_MISSING` exception.
   - `r.json.optString("webViewLink")` empty → `throw DriveException("Unexpected reply from Google", 500)` (retryable).
4. Return the link.

Use `GoogleHttp.encode(folderId)` in the URL path, like `existingFolder()` does. The `drive.file` scope allows this because the app created the folder.

## Step 2: `UploadQueue.kt`

### 2a. Data
- Add `private const val SHARE = "share"`, `private const val SHARE_MAX_ATTEMPTS = 5`.
- A share op is `Op(nextSeq++, SHARE, sessionId, photoId = "", uri = null)`. `photoId` stays a non-null `String`; `""` is fine in the JSON file.
- `SessionDrive` gets `var shareUrl: String? = null`. Persist it in `json()` with `putOpt("shareUrl", …)` and read it in `load()` with `optString("shareUrl").ifEmpty { null }`. `prune()` keeps it (it only clears `files`).
- New in-memory counter, guarded by `lock`: `private var settled = 0L`, bumped whenever an op leaves the head for good (finished, removed by `photoGone`, or failed). Used by the session watchdog as a progress signal.

### 2b. Public API (new or changed)
```kotlin
fun enqueueShare(sessionId: String)
fun sessionProgress(sessionId: String): JSONObject  // replaces pendingCount()
fun progressMark(): Long                             // settled count
fun isWorking(): Boolean                             // status == "working"
```
- **`enqueueShare`**: under the lock, if no `SHARE` op for that session exists, add one and `save()`. Then `wake()` (outside the lock, like `enqueueUpload`). Idempotent, because `PhotoboothSession.resume()` may call it again after a restart.
- **`sessionProgress`**: under the lock, ops of that session with `type != SHARE`:
  `{"left": <not failed>, "failed": <failed>}`.
- **`pendingCount()`**: delete it (nothing uses it; `sessionProgress` replaces it).
- **`progressMark()`** / **`isWorking()`**: read under the lock.
- `photoStatus()` and `statusJson()` stay as they are (`statusJson` counting share ops is fine).

### 2c. Worker
- `process(op)`: dispatch `UPLOAD` → `upload`, `DELETE` → `delete`, `SHARE` → `share`. Keep the existing `catch` blocks.
- `takeNext()`: unchanged. A share op stays `pending` while it runs (only uploads become `uploading`).
- New:
  ```kotlin
  private fun share(op: Op) {
      val folderId = lock.withLock { sessions[op.sessionId]?.folderId }
          ?: sessionFolder(op.sessionId) // finds or creates; an all-failed session gets an empty folder
      val url = Drive.shareFolder(folderId)
      finish(op) { it.shareUrl = url }
      PhotoboothSession.shareReady(op.sessionId, url) // outside the queue lock
  }
  ```
- `finish()`: also `settled++` (under the lock).
- `photoGone()`: when it removes the op, also `settled++`.
- `retry()`: at the very top:
  ```kotlin
  if (op.type == SHARE && op.attempts + 1 >= SHARE_MAX_ATTEMPTS) {
      fail(op, message)
      return
  }
  ```
- `fail()`: also `settled++` under the lock. After leaving the lock (next to `uploadStatusChanged()`), if `op.type == SHARE`, call `PhotoboothSession.shareFailed(op.sessionId, message)`.
- `handle()`: no change. The "not connected" branch doesn't increase `attempts`, so a disconnected Drive never fails a share op.
- Log lines use `op.photoId`; for share ops log the session id instead (e.g. `"${op.type} of ${op.photoId.ifEmpty { op.sessionId }}"`).

### 2d. Lock order (unchanged rule, check it)
`PhotoboothSession` → `UploadQueue`. `shareReady()` and `shareFailed()` take the session lock, so call them **only after** leaving the queue lock, exactly like `uploadStatusChanged()`.

## Step 3: `PhotoboothSession.kt`

### 3a. State
```kotlin
const val ACTIVE = "active"   // public: the server compares against them
const val ENDING = "ending"
const val SHARED = "shared"
private const val STALL_MS = 60_000L
private const val WATCH_EVERY_MS = 2_000L
private const val NOTICE_MS = 8_000L
const val GIVE_UP_NOTICE = "We couldn't put your photos online just now. They're safe on the booth " +
    "and will upload later. Ask the host for the link."

private var state = ACTIVE
private var shareUrl: String? = null
private var notice: String? = null       // in memory only
private var noticeAt = 0L                // elapsedRealtime
private var lastMark = -1L               // watchdog
private var lastProgressAt = 0L          // elapsedRealtime
private val watchdog = Executors.newSingleThreadScheduledExecutor()
private var watch: ScheduledFuture<*>? = null
```
Keep using the object's monitor (`@Synchronized` / `synchronized(this)`) like the rest of the file.

### 3b. Persistence
- `json(withUri = true)` (the saved version) adds `"state"` and `putOpt("shareUrl", shareUrl)`.
- `load()`: `state = saved.optString("state", ACTIVE)`, `shareUrl = saved.optString("shareUrl").ifEmpty { null }`. If `state == SHARED && shareUrl == null`, set `state = ENDING`. Unknown values → `ACTIVE`.
- `newSession()` also sets `state = ACTIVE`, `shareUrl = null`. It must **not** clear `notice`.

### 3c. New and changed functions
**`@Synchronized fun isActive(): Boolean = state == ACTIVE`**
**`@Synchronized fun state(): String`**
**`@Synchronized fun shareUrl(): String? = shareUrl.takeIf { state == SHARED }`**

**`fun end(): JSONObject`** (called on the main thread by `RemoteCapture.endSession()`, Step 4):
```kotlin
fun end(): JSONObject {
    val connected = Drive.isConnected() // before taking the session lock
    val share: String?
    synchronized(this) {
        if (state != ACTIVE) return toJson() // already ending or shared: nothing to do
        if (photos.isEmpty()) {
            newSession()
            changed()
            return toJson()
        }
        share = id
        if (connected) {
            state = ENDING
            changed()
            startWatch()
        } else {
            giveUp("Drive not connected")
        }
    }
    UploadQueue.enqueueShare(share) // also when giving up: the folder gets shared once Drive is back
    return toJson()
}
```
(`toJson()` is `@Synchronized`; re-entering the monitor is fine.)

**`@Synchronized fun next(): JSONObject`**: if `state == SHARED`, `newSession()` and `changed()`. Return `toJson()`. (`ACTIVE` → no-op, so two tablets pressing it is harmless. The server refuses `ENDING`, Step 5.)

**`@Synchronized fun shareReady(sessionId: String, url: String)`**: if `sessionId == id && state == ENDING`: `state = SHARED`, `shareUrl = url`, `stopWatch()`, `changed()`. Otherwise ignore (a past session that was given up on; the URL is still recorded in the queue file).

**`@Synchronized fun shareFailed(sessionId: String, message: String)`**: if `sessionId == id && state == ENDING`: `giveUp("Sharing failed: $message")`.

**`fun resume()`**: called once by the service after `UploadQueue.init` (Step 6). If `state == ENDING`: `UploadQueue.enqueueShare(id)` (read `id` under the lock, call the queue after) and `startWatch()`.

**`private fun giveUp(reason: String)`** (lock held):
```kotlin
Log.w(TAG, "Giving up on sharing session $id: $reason")
notice = GIVE_UP_NOTICE
noticeAt = SystemClock.elapsedRealtime()
stopWatch()
newSession()
changed()
```

**Watchdog** (lock held for start/stop):
```kotlin
private fun startWatch() {
    stopWatch()
    lastMark = -1 // the first check counts as progress and resets the clock
    lastProgressAt = SystemClock.elapsedRealtime()
    watch = watchdog.scheduleWithFixedDelay(::checkEnding, WATCH_EVERY_MS, WATCH_EVERY_MS, TimeUnit.MILLISECONDS)
}

private fun stopWatch() {
    watch?.cancel(false)
    watch = null
}

private fun checkEnding() {
    try {
        val mark = UploadQueue.progressMark() // queue first, then the session lock
        val working = UploadQueue.isWorking()
        synchronized(this) {
            if (state != ENDING) return stopWatch()
            val now = SystemClock.elapsedRealtime()
            if (mark != lastMark || working) {
                lastMark = mark
                lastProgressAt = now
            } else if (now - lastProgressAt >= STALL_MS) {
                giveUp("No upload progress for ${STALL_MS / 1000} s")
            }
        }
    } catch (t: Throwable) {
        Log.e(TAG, "Watchdog failed", t) // an exception would cancel the schedule
    }
}
```
(Calling the queue first and the session lock second is fine: the queue never holds its lock while calling the session.)

### 3d. JSON for the tablet
`toJson()` becomes:
```kotlin
@Synchronized
fun toJson(): JSONObject {
    val o = json(withUri = false).put("revision", revision).put("state", state)
    if (state != ACTIVE) {
        val share = UploadQueue.sessionProgress(id) // allowed: session lock, then queue lock
        if (state == SHARED) share.put("url", shareUrl)
        o.put("share", share)
    }
    val age = SystemClock.elapsedRealtime() - noticeAt
    if (notice != null && age < NOTICE_MS) {
        o.put("notice", JSONObject().put("text", notice).put("remainingMs", NOTICE_MS - age))
    }
    return o
}
```
Every queue change already bumps `revision` (`uploadStatusChanged()`), so the tablet's progress view updates without extra work. `summaryJson()` doesn't change.

## Step 4: `RemoteCapture.kt`

### 4a. End runs on the main thread
`start()` checks and sets `inFlight` on the main thread. Running End there too means a capture can't sneak into a session that's ending.
```kotlin
/** Called from a server thread. */
fun endSession(): JSONObject {
    val future = CompletableFuture<JSONObject>()
    main.post {
        if (inFlight) {
            future.completeExceptionally(CaptureFailure(409, "A photo is being taken, try again"))
        } else {
            try {
                future.complete(PhotoboothSession.end())
            } catch (e: Exception) {
                future.completeExceptionally(e)
            }
        }
    }
    try {
        return future.get(5, TimeUnit.SECONDS)
    } catch (e: TimeoutException) {
        throw CaptureFailure(504, "The phone is busy, try again")
    } catch (e: ExecutionException) {
        throw e.cause as? CaptureFailure ?: CaptureFailure(500, "Could not end the session")
    }
}
```
(`PhotoboothSession.end()` writes two small JSON files on the main thread. `finish()` already does the same for captures, so this is accepted.)

### 4b. Refuse captures unless active
In `start()`, right after the `inFlight` check:
```kotlin
if (!PhotoboothSession.isActive()) {
    future.completeExceptionally(CaptureFailure(409, "This session has ended"))
    return
}
```

## Step 5: `PhotoboothServer.kt`

Routes (all `Role.GUEST`):
```kotlin
post("/api/session/end", Role.GUEST) { endSession() },      // replaces the current handler
post("/api/session/next", Role.GUEST) { nextSession() },
get("/api/session/share-qr\\.svg", Role.GUEST) { shareQr() },
```
- **`endSession()`**: `try { json(RemoteCapture.endSession()) } catch (e: CaptureFailure) { error(statusFor(e.httpStatus), e.message ?: "Could not end the session") }`.
- **`nextSession()`**: if `PhotoboothSession.state() == PhotoboothSession.ENDING` → `error(CONFLICT, "Still uploading")`. Else `json(PhotoboothSession.next())`.
- **`shareQr()`**: `val url = PhotoboothSession.shareUrl() ?: return notFound()`. Respond `newFixedLengthResponse(OK, "image/svg+xml", QrSvg.of(url))` with `Cache-Control: no-store`. Never take the text from the request.
- **`deletePhoto()`**: first line: `if (!PhotoboothSession.isActive()) return error(CONFLICT, "This session has ended")`.
- Nothing else changes. `/api/status` already carries `upload` (queue state and last error), which the tablet uses for its "waiting" hint.

## Step 6: `PhotoboothService.kt`
After `UploadQueue.init(applicationContext)`, add `PhotoboothSession.resume()` with a comment: needs the queue.

## Step 7: `QrSvg.kt` (new)
```kotlin
package app.grapheneos.camera.photobooth

/** A QR code as a small SVG, one path for all dark modules. */
object QrSvg {
    fun of(text: String): String {
        val m = QRCodeWriter().encode(
            text, BarcodeFormat.QR_CODE, 0, 0, // 0 = one unit per module
            mapOf(EncodeHintType.MARGIN to 2, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M),
        )
        val path = StringBuilder()
        for (y in 0 until m.height) for (x in 0 until m.width) {
            if (m[x, y]) path.append("M${x} ${y}h1v1h-1z")
        }
        return """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${m.width} ${m.height}" """ +
            """shape-rendering="crispEdges"><rect width="100%" height="100%" fill="#fff"/>""" +
            """<path d="$path" fill="#000"/></svg>"""
    }
}
```
Imports from `com.google.zxing` (see `PhotoboothQrDialog.kt` for the ones already used, plus `com.google.zxing.qrcode.decoder.ErrorCorrectionLevel`). The text is a Drive URL inside an attribute-free path, so no escaping is needed.

## Step 8: Controller (`index.html`, `app.js`, `app.css`)

### 8a. `index.html`
Add before `<div id="toast" …>`:
```html
<div id="share" hidden>
  <div id="ending">
    <div class="spinner"></div>
    <h1>Uploading your photos…</h1>
    <p id="left"></p>
    <p id="endingHint"></p>
  </div>
  <div id="shared">
    <img id="shareQr" alt="QR code for your photos">
    <div>
      <h1>Your photos are ready!</h1>
      <ol>
        <li>Take a photo of this QR code so you keep the link.</li>
        <li>Download your pictures soon: they'll be deleted after a while.</li>
      </ol>
      <p id="sharedWarning"></p>
      <button id="again">Let's go again</button>
    </div>
  </div>
</div>
<div id="notice" class="center" hidden></div>
```

### 8b. `app.js`
New state near the session section:
```js
let sessionState = 'active';
let shownShareId = null;   // session whose QR is on screen
let againTimer, noticeTimer, shownNotice = null;
```

**`refreshSession()`**: after `drawStrip(data.photos)`, call `drawSession(data)`.

**`drawSession(data)`**:
1. `sessionState = data.state || 'active'`.
2. `$('end').hidden = sessionState !== 'active' || data.photos.length === 0;`
3. If `sessionState !== 'active'`: `closeViewer()`; if `phase === 'countdown'`, `stopCountdown(); setPhase('idle')` (another tablet ended the session).
4. `$('share').hidden = sessionState === 'active'`; `$('ending').hidden = sessionState !== 'ending'`; `$('shared').hidden = sessionState !== 'shared'`.
5. Ending: `const left = data.share.left;` → `$('left').textContent = left > 0 ? left + (left === 1 ? ' photo' : ' photos') + ' to go' : 'Almost done…'`.
6. Shared, and `shownShareId !== data.id`: `shownShareId = data.id`; `$('shareQr').src = '/api/session/share-qr.svg?s=' + encodeURIComponent(data.id)`; `lockAgain()`.
   `$('sharedWarning').textContent = data.share.failed ? data.share.failed + " photo(s) couldn't be uploaded." : ''`.
7. Active: `shownShareId = null; clearInterval(againTimer)`.
8. Notice: if `data.notice` and `data.notice.text + data.id !== shownNotice`: `shownNotice = data.notice.text + data.id`; show `$('notice')` with the text; `clearTimeout(noticeTimer); noticeTimer = setTimeout(() => { $('notice').hidden = true; }, data.notice.remainingMs)`. Tapping `#notice` hides it.

**`lockAgain()`**:
```js
function lockAgain() {
  const button = $('again');
  let n = 10;
  const tick = () => {
    button.disabled = n > 0;
    button.textContent = n > 0 ? "Let's go again (" + n + ')' : "Let's go again";
    if (n-- <= 0) clearInterval(againTimer);
  };
  clearInterval(againTimer);
  tick();
  againTimer = setInterval(tick, 1000);
}
```

**`again()`**: `$('again').disabled = true; if (await send('POST', '/api/session/next', 'Could not start a new session')) refreshSession(); else $('again').disabled = false;`. Wire `$('again').onclick = again;`.

**`endSession()`**: change the confirm text to `'End this session and get the link to your photos?'`. Rest unchanged; `refreshSession()` then shows the overlay.

**`poll()`**: after the existing lines, set the ending hint from the status the poll already has:
```js
const u = s.upload || {};
$('endingHint').textContent =
  u.state === 'waiting_for_drive' ? 'Waiting for Google Drive…' :
  u.state === 'retrying' ? 'Connection trouble, still trying…' : '';
```
Don't show `lastError` to guests.

**`onCapture()`**: return early if `sessionState !== 'active'` (the overlay covers the button, this is a safety net).

### 8c. `app.css`
```css
#share { position: fixed; inset: 0; z-index: 1; display: flex; align-items: center; justify-content: center; padding: 24px; box-sizing: border-box; background: #111; text-align: center; }
#share h1 { font-size: 40px; margin: 0 0 16px; }
#share p { font-size: 24px; margin: 8px 0; }
#shared { display: flex; align-items: center; gap: 48px; }
#shared ol { text-align: left; font-size: 26px; line-height: 1.5; margin: 0 0 24px; padding-left: 1.2em; }
#shareQr { width: min(70vh, 45vw); aspect-ratio: 1; background: #fff; border-radius: 12px; }
#sharedWarning:empty { display: none; }
#sharedWarning { color: #ffb4ab; }
#again { font-size: 32px; padding: 20px 48px; background: #188038; }
#again:disabled { background: rgba(60, 60, 60, 0.75); }
@media (orientation: portrait) {
  #shared { flex-direction: column; gap: 24px; }
  #shareQr { width: min(80vw, 50vh); }
}
.spinner { width: 64px; height: 64px; margin: 0 auto 24px; border: 6px solid #444; border-top-color: #eee; border-radius: 50%; animation: spin 1s linear infinite; }
@keyframes spin { to { transform: rotate(360deg); } }
#notice { z-index: 2; background: rgba(30, 30, 30, 0.95); }
```
The toast (z-index 2) still shows above the overlay, so errors from "Let's go again" are visible.

## Step 9: Docs
- Fill in **Verification** below with what you actually ran.
- When done, move this file to `docs/archive/` and update the link in [PLAN.md](../../PLAN.md) (Phase 7) to point there, like earlier phases. Fix this file's relative links after the move (`../PLAN.md` → `../../PLAN.md`, `archive/…` → `…`).

## Verification
- `assembleDebug` and `lintDebug` pass; no dependency changes.
- Emulator (API 37) with a temporary local fake Google (not committed), all passing:
  - End with uploads queued → progress counts down → QR; permission body right; the SVG decodes to the `webViewLink`.
  - Lost reply on the permission call → retried, QR shown.
  - End while a capture is in flight → 409; capture, delete and next during `ending` → 409.
  - App killed during `ending` → comes back and finishes; killed during `shared` → QR again.
  - 403 on the permission call → notice at 63 s, share op fails after 5 attempts, later uploads run.
  - 500 forever → notice and new session; the share op stays queued and succeeds once the fake recovers.
  - Drive disconnected, End → notice at once; the queue drains after reconnecting.
  - Controller (via a local proxy, no live preview): End hidden on an empty strip, shown after a photo,
    hidden after deleting it; second tab shows the overlay; "Let's go again" 10 s lock; portrait layout.
- **Changed after the first test round** (overrides the decisions and steps above):
  - Only an op's first try counts as `working` progress (`isWorkingOnFirstTry()`), so retries can't delay
    the give-up. A slow upload on a retry can now be given up on; it still uploads in the background.
  - "Could not reach Google" doesn't count toward a share op's 5 attempts (`refusals`), so an offline
    spell can't leave a folder unshared. Errors Google returns still count.
- **Re-test of those two changes:** only partly run. Offline at share time gave up after 63 s; the recovery,
  500, 403 and slow-upload cases were stopped before finishing.
- The user tested the app and reported that it works.
