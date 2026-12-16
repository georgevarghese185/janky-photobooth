# Phase 6 Implementation: Upload queue

Step-by-step instructions for Phase 6 of [PLAN.md](../../PLAN.md). Read [CLAUDE.md](../../CLAUDE.md) and [PHOTOBOOTH.md](../../PHOTOBOOTH.md) first. Phases 1–5 are done; their notes are in this folder. Phase 5 ([phase-5-implementation.md](phase-5-implementation.md)) matters most here: it built `Drive.kt` and `GoogleHttp.kt`.

**Goal:** every photo taken from the tablet uploads to `<Photobooth root>/<session id>` on Drive as soon as it's taken. Deleting a photo from the tablet deletes it from Drive. Uploads and deletes go through one persisted, ordered queue that retries until it succeeds and survives app restarts. The tablet's thumbnail strip shows each photo's upload state.

**Out of scope:** the "End session" progress view, sharing the folder, the share QR (Phase 7). Admin queue view, "retry failed" button, thermal status (Phase 8). Don't add them. "End session" keeps working as it does today: it starts a new session at once, and the old session's ops keep draining in the background.

## Decisions already made (don't revisit)
- **Nothing waits for uploads.** Capture and delete requests only add an op to the queue and return. All Drive work runs on the queue's own worker thread.
- **One strict FIFO queue** for uploads and deletes, across sessions. The worker always works on the oldest op that isn't `failed`. While that op is in backoff, everything behind it waits.
- **Retryable errors retry forever.** Permanent errors mark the op `failed` and the worker moves on (Phase 8 adds a manual retry).
- **Backoff:** 5 s, 10 s, 20 s, 40 s, then 60 s max, ±20 % jitter. No network listener: the manifest deliberately removes `ACCESS_NETWORK_STATE` (see the comment there), so don't add it. Instead, every new enqueue (a capture or delete from the tablet) cuts the head op's wait short and retries it at once. After a Wi-Fi drop, the queue catches up within 60 s, or at once on the next capture.
- **Drive not connected:** the worker pauses (nothing is dropped, `attempts` isn't increased). It resumes when `Drive` finishes connecting.
- **Upload the full-resolution original**, byte for byte, with Drive's **resumable upload** in a single PUT. Don't use `uploadType=multipart`: Google documents it for files of 5 MB or less, and full-res photos can be bigger.
- **Delete on Drive is permanent** (`files.delete`), not trash. A 404 counts as success.
- **No duplicates after a lost reply.** Every folder and file the app creates gets `appProperties`: `pbSession=<sessionId>` on session folders, `pbPhoto=<photoId>` on photos. Before re-creating something that may already exist (any retry, or after a restart mid-upload), look it up by that property first.
- **Session folder name** = session id (`yyyy-MM-dd_HH-mm-ss`), created lazily on the first upload of the session, inside `Drive.rootFolderId()`.
- **Only tablet captures are queued.** The phone's own shutter never reaches `RemoteCapture`, so it never reaches the queue. Don't add hooks anywhere else.
- **Persistence:** `filesDir/photobooth/queue.json` via `android.util.AtomicFile`, rewritten on every change (same pattern as `PhotoboothSession`).
- **The worker is process-wide.** It starts in `UploadQueue.init()` (called from `PhotoboothService.onCreate`) and is never stopped. It's idle when there's nothing to do.
- **No new dependencies.** `HttpURLConnection` + `org.json` only.

## Files at a glance
All under `app/src/main/`.

| File | Change |
|---|---|
| `java/app/grapheneos/camera/photobooth/GoogleHttp.kt` | extra request headers, `Location` header in the response, `delete()`, `putStream()` |
| `java/app/grapheneos/camera/photobooth/Drive.kt` | HTTP code on `DriveException`; session folder, photo upload, find and delete calls; wake the queue after connecting |
| `java/app/grapheneos/camera/photobooth/UploadQueue.kt` | **new:** ops, persistence, worker, status |
| `java/app/grapheneos/camera/photobooth/PhotoboothSession.kt` | `upload` field per photo; `uploadStatusChanged()` |
| `java/app/grapheneos/camera/photobooth/RemoteCapture.kt` | enqueue an upload after a capture joins the session |
| `java/app/grapheneos/camera/photobooth/PhotoboothServer.kt` | enqueue a delete after a delete; `upload` block in `/api/status` |
| `java/app/grapheneos/camera/photobooth/PhotoboothService.kt` | `UploadQueue.init` |
| `assets/web/app.js`, `assets/web/app.css` | thumbnail wrapper with a status badge |

## Step 1: `GoogleHttp.kt`

1. **Response headers.** Add a `location: String? = null` property to `GoogleResponse` (constructor parameter with a default, so existing callers compile). In `request()`, set it from `connection.getHeaderField("Location")`.
2. **Extra request headers.** Give the private `request()` a `headers: Map<String, String> = emptyMap()` parameter and set each one with `setRequestProperty` before writing the body. Add a public overload:
   ```kotlin
   fun postJson(url: String, accessToken: String, json: JSONObject, headers: Map<String, String>): GoogleResponse
   ```
3. **`delete(url, accessToken)`**: `request("DELETE", url, accessToken, null, null)`. Drive answers 204 with an empty body; the existing parsing turns that into an empty `JSONObject`, which is fine.
4. **`putStream(url, accessToken, contentType, stream: InputStream, length: Long)`**: a separate function (don't bend `request()`, which takes a `String` body).
   - Same setup as `request()` (method `PUT`, connect timeout 15 s, no redirects, `Authorization` header), but **read timeout 60 s**, because Google processes the file after the last byte.
   - `doOutput = true`, `Content-Type` = `contentType`, `setFixedLengthStreamingMode(length)`. `length` must be known (≥ 0): the caller guarantees it.
   - Copy with `stream.copyTo(connection.outputStream)` inside `use {}` on both. Close the input stream in all cases.
   - Read the response exactly like `request()` does. Move that shared "read code, body, parse JSON, build `GoogleResponse`" part into one private helper so it isn't duplicated.

## Step 2: `Drive.kt`

### 2a. HTTP code on errors
Change `class DriveException(message: String)` to:
```kotlin
class DriveException(message: String, val code: Int = 0) : Exception(message)
```
`code` is the HTTP status, or `0` when there's none (network error, not connected, connection changed). Existing `throw` sites keep compiling. In `driveCall`:
- the `IOException` branch stays `DriveException(..., 0)`;
- the "not ok and not 404" branch passes `r.code`.

`accessToken()` can also throw (not connected, `invalid_grant`, "connection changed", refresh refused); those keep `code = 0`, except "Google refused" which should pass `r.code`.

### 2b. Wake the queue after connecting
At the end of `poll()`, after the refresh token is stored and `finishSetup()` was attempted, call `UploadQueue.wake()`. Also call it at the end of a successful `finishSetup()` (the admin's "Check folder" button), so a reconnect resumes uploads immediately.

### 2c. New public calls
All block, all go through `driveCall`, never call them on the main thread. Constants to add:
```kotlin
private const val UPLOAD_API = "https://www.googleapis.com/upload/drive/v3"
```

**`fun findSessionFolder(rootId: String, sessionId: String): String?`**
Query (encode with `GoogleHttp.encode`):
```
'<rootId>' in parents and mimeType = 'application/vnd.google-apps.folder' and trashed = false
and appProperties has { key='pbSession' and value='<sessionId>' }
```
`GET $API/files?q=…&fields=files(id)` → first id, or null. Session ids and Drive ids are `[A-Za-z0-9_-]`, so no quote escaping is needed, but `require()` that they match `[A-Za-z0-9_-]+` before building the query.

**`fun createSessionFolder(rootId: String, sessionId: String): String`**
`POST $API/files?fields=id` with:
```json
{"name": "<sessionId>", "mimeType": "application/vnd.google-apps.folder",
 "parents": ["<rootId>"], "appProperties": {"pbSession": "<sessionId>"}}
```
Return the id; empty id → throw like `createFolder()` does. A 404 here means the root folder is gone: throw `DriveException("Photobooth folder is missing", 404)`.

**`fun findPhoto(photoId: String): String?`**
Same as `findSessionFolder` with `appProperties has { key='pbPhoto' and value='<photoId>' } and trashed = false` (no parent clause). Photo ids match `PhotoboothSession.PHOTO_ID_REGEX`.

**`fun uploadPhoto(context: Context, folderId: String, sessionId: String, photo: SessionPhoto): String`**
Returns the new Drive file id.
1. Mime type: `context.contentResolver.getType(photo.uri) ?: "image/jpeg"`. File name: `photo.id + "." + (MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "jpg")`.
2. Length: open `SessionPhotos.open(context, photo)` once just to read the length, close it. If the length is `AssetFileDescriptor.UNKNOWN_LENGTH`, read the whole file into a `ByteArray` and use that (rare: only some SAF providers). A `FileNotFoundException` propagates unchanged; the queue treats it as "photo gone".
3. **Start the resumable session:**
   `POST $UPLOAD_API/files?uploadType=resumable&fields=id` via `driveCall` with the new `postJson` overload, headers `X-Upload-Content-Type: <mime>` and `X-Upload-Content-Length: <length>`, body:
   ```json
   {"name": "<file name>", "parents": ["<folderId>"],
    "appProperties": {"pbPhoto": "<photo id>", "pbSession": "<sessionId>"}}
   ```
   - 404 → the session folder is gone: throw `DriveException("Session folder is missing", 404)`.
   - No `location` on a 2xx → throw `DriveException("Unexpected reply from Google", 500)` (retryable).
4. **Send the bytes:** `driveCall { token -> GoogleHttp.putStream(location, token, mime, <fresh stream>, length) }`. Open the stream **inside** the lambda, because `driveCall` may run the lambda twice (retry on 401). Use `SessionPhotos.open(...).first`, or `ByteArrayInputStream` for the in-memory case.
   - 404 here means the upload session expired: throw `DriveException("Upload expired", 404)`. The queue retries the whole upload (with the duplicate check).
   - Return `r.json.optString("id")`, or throw if empty.

**`fun deleteFile(fileId: String)`**
`driveCall { GoogleHttp.delete("$API/files/${GoogleHttp.encode(fileId)}", it) }`. `driveCall` already returns 404 instead of throwing; treat it as success.

## Step 3: `UploadQueue.kt` (new)

An `object UploadQueue` in the `photobooth` package.

### 3a. Data
```kotlin
private class Op(
    val seq: Long,
    val type: String,          // "upload" or "delete"
    val sessionId: String,
    val photoId: String,
    val uri: String?,          // uploads only
    var state: String,         // "pending", "uploading" (uploads only, shown to the tablet), "failed"
    var attempts: Int,         // failed tries so far
    var started: Boolean,      // a Drive create may have reached Google: check for a duplicate first
    var lastError: String?,
) { var nextAttemptAt = 0L }   // SystemClock.elapsedRealtime(), in memory only
```
State besides the op list, all persisted:
- `nextSeq: Long`
- `sessions: MutableMap<String, SessionDrive>` where `class SessionDrive(var folderId: String?, val files: MutableMap<String, String>)` maps photo id → Drive file id for uploads that finished.

In memory only: `status` (`"idle"`, `"working"`, `"waiting_for_drive"`, `"retrying"`), `lastError: String?`.

### 3b. Persistence
File `photobooth/queue.json`, written with `AtomicFile` exactly like `PhotoboothSession.save()` (catch everything, log, never crash). Format:
```json
{"nextSeq": 12,
 "ops": [{"seq": 10, "type": "upload", "sessionId": "...", "photoId": "...", "uri": "content://...",
          "state": "pending", "attempts": 2, "started": true, "lastError": "..."}],
 "sessions": {"2026-12-16_14-00-00": {"folderId": "abc", "files": {"20261216_140102_123": "xyz"}}}}
```
- `save()` after **every** change to ops or sessions, while holding the lock.
- `load()` in `init()`. Missing file → empty queue. Unreadable file → log a warning and start empty.
- On load, every op in state `uploading` becomes `pending` with `started = true`. `nextAttemptAt` starts at 0 (retry at once).
- **Pruning:** whenever an op finishes, if its session isn't the current session (`PhotoboothSession` id; add a `currentId()` getter, see Step 4) and no ops for it remain, clear that session's `files` map but keep `folderId` (Phase 7 needs the folder). This keeps the file small.

### 3c. Locking (important)
- One lock: the `UploadQueue` object itself (`@Synchronized` / `synchronized(this)`).
- **Never call Drive or any network code while holding the lock.** The worker copies what it needs under the lock, releases it, does the call, then takes the lock again to record the result.
- **Lock order:** `PhotoboothSession` → `UploadQueue`. `PhotoboothSession.toJson()` calls `UploadQueue.photoStatus()` while holding the session lock, so `UploadQueue` must **never** call into `PhotoboothSession` while holding its own lock. When the queue needs to tell the session something changed, it calls `PhotoboothSession.uploadStatusChanged()` **after** leaving its `synchronized` block. Likewise, read `PhotoboothSession.currentId()` before entering the queue lock.

### 3d. Public API
```kotlin
fun init(context: Context)                       // once; loads the file, starts the worker thread
fun enqueueUpload(sessionId: String, photo: SessionPhoto)
fun enqueueDelete(sessionId: String, photoId: String)
fun wake()                                        // retry the head op now, e.g. after Drive connects
fun photoStatus(photoId: String): String          // "pending" | "uploading" | "done" | "failed"
fun statusJson(): JSONObject                      // for /api/status
fun pendingCount(sessionId: String): Int          // ops not failed for that session; Phase 7 uses it
```

**`enqueueUpload`**: append `Op(seq = nextSeq++, "upload", …, state = "pending", attempts = 0, started = false)`, save, then `wake()`.

**`enqueueDelete`**: under the lock:
1. Find an upload op for that photo.
   - It exists and is `pending` or `failed`, and `started == false` → remove it. Nothing reached Drive, so don't add a delete op. Save, notify, done.
   - It exists and is `pending`/`failed` with `started == true` → remove it, then add the delete op (the file may exist on Drive).
   - It's `uploading` → keep it, add the delete op behind it.
2. No upload op: if `sessions[sessionId].files` has the photo, or you can't tell (no session entry), add the delete op.
3. Save, then `wake()`.

**`wake()`**: under the lock, set `nextAttemptAt = 0` on the head op (the first op not `failed`) and `notifyAll()`.

**`photoStatus(photoId)`**: the state of an upload op for that photo if there is one (`pending`, `uploading`, `failed`). Otherwise `"done"` if any session's `files` has it, else `"pending"`.

**`statusJson()`**: `{"state": status, "pending": <ops not failed>, "failed": <failed ops>, "lastError": lastError or null}`.

### 3e. Worker thread
A single `Thread(name = "UploadQueue")`, `isDaemon = true`, started in `init()`. Loop:
```kotlin
private fun runWorker() {
    while (true) {
        val op = takeNext()
        PhotoboothSession.uploadStatusChanged() // outside the queue lock
        try {
            process(op)
        } catch (t: Throwable) {
            Log.e(TAG, "Unexpected error", t)
            retry(op, t.message ?: "Unexpected error")
        }
    }
}

/** Blocks until the head op is due, marks it started, and returns it. */
@Synchronized
private fun takeNext(): Op {
    while (true) {
        val head = ops.firstOrNull { it.state != "failed" }
        if (head == null) {
            status = "idle"; (this as Object).wait(); continue
        }
        if (!Drive.isConnected()) {
            status = "waiting_for_drive"; (this as Object).wait(30_000); continue
        }
        val delay = head.nextAttemptAt - SystemClock.elapsedRealtime()
        if (delay > 0) {
            status = "retrying"; (this as Object).wait(delay); continue
        }
        if (head.type == "upload") head.state = "uploading"
        status = "working"
        save()
        return head
    }
}
```
(In Kotlin, `wait`/`notifyAll` need the `(this as Object)` cast, or use a private `val lock = Object()` everywhere instead of `this`; pick one and use it consistently.) Keep these rules:
- `Drive.isConnected()` is `@Synchronized` on `Drive`. Calling it while holding the queue lock is fine because `Drive` never calls into `UploadQueue` while holding its own lock: `UploadQueue.wake()` is called from `Drive` **outside** any `synchronized(this)` block. Check this when you add the calls in Step 2b.
- The 30 s wait while not connected is a safety net; `Drive` calls `wake()` on connect.
- Catch `Throwable` around `process(op)` so the thread never dies. Unexpected exceptions count as retryable.

### 3f. `process(op)`
Everything below runs **without** the queue lock, except where it says "under the lock". `context` is the application context saved in `init()`.

**Upload:**
1. Under the lock, read `sessions[op.sessionId]?.folderId`.
2. Folder id missing → `root = Drive.rootFolderId()`, then `Drive.findSessionFolder(root, sessionId) ?: Drive.createSessionFolder(root, sessionId)`. Under the lock, store it in `sessions`, save.
3. If `op.started`: `Drive.findPhoto(op.photoId)` → if found, go to step 5 with that id.
4. Under the lock, set `op.started = true` and save. Then `id = Drive.uploadPhoto(context, folderId, op.sessionId, SessionPhoto(op.photoId, Uri.parse(op.uri), 0))`.
5. Under the lock: store `sessions[sessionId].files[photoId] = id`, remove the op, reset `lastError`, prune (3b), save. Notify the session afterwards.

**Delete:**
1. Under the lock, `id = sessions[op.sessionId]?.files?.get(op.photoId)`.
2. If `id == null`: `id = Drive.findPhoto(op.photoId)`. Still null → nothing on Drive, go to step 4.
3. `Drive.deleteFile(id)`.
4. Under the lock: remove the photo from `files`, remove the op, prune, save.

**Errors** (catch around the whole upload or delete):

| Exception | Meaning | Do |
|---|---|---|
| `FileNotFoundException` (upload) | the local photo is gone | if a delete op for this photo is queued, just remove the upload op; else mark it `failed` with "Photo no longer on the phone" |
| `DriveException` with `code == 404` and message "Session folder is missing" | session folder deleted or belongs to another account | clear `sessions[sid].folderId`, retry (backoff) |
| `DriveException` with `code == 404` "Photobooth folder is missing" | root folder gone | retry; `Drive.rootFolderId()` recreates the root next time |
| `DriveException` with `code == 404` "Upload expired" | upload session timed out | retry |
| `DriveException`, `code == 0`, while `!Drive.isConnected()` | disconnected or `invalid_grant` | set the op back to `pending` **without** increasing `attempts`; the loop then waits for Drive |
| `DriveException` with `code` 0, 403, 408, 429 or ≥ 500 | network, quota, rate limit, server | retry |
| `DriveException` with any other code (400, 401 after refresh, 409 …) | permanent | mark `failed` |
| any other exception | unexpected | log it, retry |

- **Retry** = under the lock: `attempts++`, `state = "pending"` (uploads), `lastError = message`, `nextAttemptAt = now + backoff(attempts)`, save; notify the session afterwards.
- **Failed** = `state = "failed"`, `lastError = message`, save, notify. The worker moves to the next op.
- `backoff(n) = min(5_000L shl (n - 1), 60_000L)`, times a random factor in `0.8..1.2`.
- Log every failure with `Log.w(TAG, …)`, never the token.

## Step 4: `PhotoboothSession.kt`
- Add `@Synchronized fun currentId(): String = id`.
- Add `fun uploadStatusChanged() { revision++ }` (`@Synchronized`, **no** `save()`: upload states aren't stored in `session.json`).
- In `json(withUri = false)` (the tablet's version), add `"upload": UploadQueue.photoStatus(p.id)` to each photo. Leave the `withUri = true` version (the one saved to disk) unchanged.
- `toJson()` is called with the session lock held and calls into `UploadQueue`: that's the allowed lock order (3c).

## Step 5: Hooks
**`RemoteCapture.finish()`**: after `PhotoboothSession.add(item)` returns the `SessionPhoto`, call `UploadQueue.enqueueUpload(sessionId, photo)`, then complete the future. Get the session id with `PhotoboothSession.currentId()` right after `add()` (outside the session lock). If enqueueing throws, log it and still complete the future successfully: the photo is saved and in the strip.

**`PhotoboothServer.deletePhoto()`**: read `PhotoboothSession.currentId()` first. After `SessionPhotos.delete(context, photo)` succeeds, call `UploadQueue.enqueueDelete(sessionId, photo.id)`. Don't enqueue when it throws `SecurityException` (the photo stays in the strip).

**`PhotoboothServer.withPhoto()`**: in the `FileNotFoundException` branch (deleted outside the app), also call `UploadQueue.enqueueDelete(PhotoboothSession.currentId(), id)` after `PhotoboothSession.remove(id)`. The strip and Drive stay in step.

**`PhotoboothServer.status()`**: add `put("upload", UploadQueue.statusJson())` next to `session`.

**`PhotoboothService.onCreate()`**: add `UploadQueue.init(applicationContext)` **after** `Drive.init(...)` and `PhotoboothSession.init(...)`.

## Step 6: Controller (`app.js`, `app.css`)
The strip's children are `<img>` elements today. Wrap each one so it can carry a badge.

**`drawStrip(photos)`:**
- Each item becomes:
  ```html
  <div class="thumb" data-id="…" data-upload="pending"><img …><span class="badge"></span></div>
  ```
  Keep every current `img` property (`loading`, `alt`, `src`, `onload = scrollToEnd`), and move `onclick` to the wrapper.
- `shown` maps id → wrapper (`[...strip.children]` are now wrappers; read `el.dataset.id`).
- For **every** photo, new or already shown, set `wrapper.dataset.upload = p.upload || 'pending'`. Today's loop `continue`s for shown items; update the badge before that `continue`.
- Removing deleted ones stays the same, on wrappers.

**`app.css`:**
- Change the `#strip img` rules to `#strip .thumb` for layout (`flex: none`, `:first-child { margin-left: auto }`), and give `.thumb` `position: relative`. Keep the image's size, border and radius on `#strip .thumb img`.
- `.badge`: absolutely positioned bottom-right, 20 px circle, white bold text, centred, `pointer-events: none`.
- Per state (`.thumb[data-upload="…"] .badge`):
  - `pending`: grey background, `content: '↑'` (use `::after` for the glyph);
  - `uploading`: blue, `↑`, a gentle pulsing opacity animation;
  - `done`: green, `✓`;
  - `failed`: red, `!`.
- Nothing else in the page changes. The status poll already reloads the session when `revision` changes, and every state change bumps it.

## Step 7: Docs
- Fill in **Verification** below with what you actually ran.
- When done, move this file to `docs/archive/` and update the link in [PLAN.md](../../PLAN.md) (Phase 6) to point there, like earlier phases.

## Verification
- `assembleDebug` and `lintDebug` pass; no dependency changes.
- Emulator with a temporary local fake Google (not committed), all passing:
  - Uploaded bytes match the original; session folder sits under `Photobooth`.
  - Lost reply → one file. 500 and 429 → `retrying`, then success.
  - 400 → `failed`, the next op still goes through.
  - Delete before the upload starts (never uploaded), during it, after it, and of a failed one.
  - App killed mid-upload → no duplicate; a queued op survives a restart.
  - Not connected → `waiting_for_drive`; connecting drains the queue.
  - End session with ops pending → the old session's folder still fills.
  - Session folder deleted on Drive → recreated.
  - Controller: all four badge states, updating without a reload.
- **Not done yet:** the real phone and real Drive check (PLAN.md), including airplane mode and preview smoothness while uploading.
