# Phase 4 Implementation: HTTPS + auth

Step-by-step instructions for Phase 4 of [PLAN.md](../../PLAN.md). Read [CLAUDE.md](../../CLAUDE.md) and [PHOTOBOOTH.md](../../PHOTOBOOTH.md) first. Phases 1–3 are done: see [archive/phase-1-implementation.md](phase-1-implementation.md), [archive/phase-2-implementation.md](phase-2-implementation.md) and [archive/phase-3-implementation.md](phase-3-implementation.md) for what already exists (the `photobooth/` package, the NanoHTTPD server in a foreground service, MJPEG `/stream`, remote capture and the session gallery).

**Goal:** the server speaks only HTTPS, using a self-signed certificate made on the phone. Every page and API needs a login. The admin sets a password on the phone; the tablet enters it once and then keeps a long-lived guest token. Admins get an admin page where they can revoke guest tokens and change the password.

**Out of scope for Phase 4:** Google Drive, the upload queue, thermal status, kiosk instructions. Don't add them yet. The admin page only gets the token list, password change and a link to the status page; Phases 5 and 8 add to it.

## Decisions already made (don't revisit)
- **Certificate:** an EC P-256 key generated in the **Android Keystore** with a self-signed certificate (`CN=Janky Photobooth`, valid 10 years). No new dependencies. Made on first run, reused for good. Lost only when app data is cleared; then a new one is made and the tablet accepts the warning again.
- **HTTPS only.** No plain-HTTP listener and no redirect (both can't share one port). The port logic from Phase 1 is unchanged, so the tablet keeps its certificate exception across restarts. The browser warns again only when the IP changes, or when Chrome forgets the exception (about a week).
- **First password is set on the phone,** never over the network. The photobooth QR dialog asks for it when none exists, and the QR code isn't shown until it's set. Until then the server answers every request with **503** "Finish setup on the phone".
- **Password storage:** never the password itself. PBKDF2-HMAC-SHA256, 16-byte random salt, 120 000 iterations, 32-byte output, in the private prefs file `photobooth_auth`. SharedPrefs are already excluded from cloud backup and device transfer (`res/xml/data_extraction_rules.xml`, `full_backup_content.xml`), so nothing new is needed there.
- **Reset:** a "Reset admin password" button on the phone (in the QR dialog, behind a confirmation) clears the password **and every token**. Whoever holds the phone is trusted.
- **Tokens:** 32 random bytes (`SecureRandom`), base64url. Only `SHA-256(token)` is stored. Two roles:
  - `guest`: no server-side expiry. Used by the controller.
  - `admin`: expires 12 h after login. Can do everything a guest can. Logout deletes it.
- **Tokens travel in cookies,** not headers, because `<img src="/stream">` and `<img src="/api/photos/…">` can't send headers. Cookies `pb_guest` and `pb_admin`, each `HttpOnly; Secure; SameSite=Strict; Path=/`. `pb_guest` has `Max-Age` 400 days (Chrome's cap); `pb_admin` has `Max-Age` 12 h.
- **CSRF:** `SameSite=Strict`, plus every POST/DELETE must carry an `Origin` header equal to `https://<Host header>`. Missing or different → **403**.
- **Login throttling:** per client IP. After 5 failures in a row, locked for 30 s, doubling on each further failure, capped at 15 min. A success resets it. A locked IP gets **429** with `retryAfterSec`. Also, PBKDF2 itself makes each guess slow.
- **Unauthenticated requests:** HTML pages → **302** to `/login?next=<path>`; everything else → **401** JSON. A valid guest token on an admin route → **403**.
- **Revoking kills the live stream** if that token owns it, so a revoked tablet loses the preview immediately and not on its next reconnect.
- **Password change** (admin page) needs the current password. It doesn't revoke tokens unless "Also sign out all tablets" is ticked.
- **`/status.html` becomes admin-only.** It's a debug page.

## Files at a glance
| File | Change |
|---|---|
| `app/src/main/java/app/grapheneos/camera/photobooth/TlsCert.kt` | new: Keystore key + self-signed cert, `SSLServerSocketFactory` |
| `app/src/main/java/app/grapheneos/camera/photobooth/Auth.kt` | new: password hash, token store, login throttling |
| `app/src/main/java/app/grapheneos/camera/photobooth/PhotoboothServer.kt` | auth checks on every route, cookies, login/logout/admin APIs, JSON bodies |
| `app/src/main/java/app/grapheneos/camera/photobooth/PhotoboothService.kt` | `Auth.init`, `makeSecure` before `start()` |
| `app/src/main/java/app/grapheneos/camera/photobooth/NetworkInfo.kt` | `serverUrl` returns `https://` |
| `app/src/main/java/app/grapheneos/camera/photobooth/PhotoboothQrDialog.kt` | set-password form, reset button |
| `app/src/main/java/app/grapheneos/camera/photobooth/FrameBus.kt` | remember which auth token owns the stream |
| `app/src/main/res/values/strings.xml` | strings for the password dialogs |
| `app/src/main/assets/web/login.html`, `login.js` | new: login page |
| `app/src/main/assets/web/admin.html`, `admin.js` | new: admin page |
| `app/src/main/assets/web/app.js` | handle 401 (go to login) |

No upstream files change in this phase: everything is in the `photobooth` package, its strings and the web assets. No new dependencies.

## How the pieces fit
```
PhotoboothService.startServer()
  └─ server.makeSecure(TlsCert.serverSocketFactory(), ["TLSv1.3","TLSv1.2"]) → start()

PhotoboothServer.serve(request)
  1. Auth.hasPassword? no → 503 setup page
  2. find route → required role (PUBLIC / GUEST / ADMIN)
  3. POST/DELETE → Origin check
  4. cookie → Auth.lookup(token) → caller role (or none)
  5. role too low → 302 / 401 / 403
  6. run handler

PhotoboothQrDialog.show()
  └─ no password → set-password form → Auth.setPassword → QR (https://…)
```

## Step 1: `TlsCert.kt`

### 1a. Key and certificate
- `object TlsCert`, alias `photobooth_tls`, `KeyStore.getInstance("AndroidKeyStore").apply { load(null) }`.
- If the alias is missing, generate with `KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")` and a `KeyGenParameterSpec`:
  - purpose `PURPOSE_SIGN`
  - `setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))`
  - digests `DIGEST_NONE, DIGEST_SHA256, DIGEST_SHA384, DIGEST_SHA512` (**`NONE` is required**: Conscrypt signs a precomputed TLS hash with `NONEwithECDSA`)
  - `setCertificateSubject(X500Principal("CN=Janky Photobooth"))`
  - `setCertificateSerialNumber(BigInteger(64, SecureRandom()))`
  - `setCertificateNotBefore(now − 1 day)` (tablet clock skew), `setCertificateNotAfter(now + 10 years)`
  - no user authentication, no StrongBox (too slow for handshakes)
- `synchronized`: only one thread ever generates.

### 1b. `serverSocketFactory(): SSLServerSocketFactory`
- Build a small `X509ExtendedKeyManager` that always returns alias `photobooth_tls`: `getPrivateKey` → `ks.getKey(alias, null) as PrivateKey`, `getCertificateChain` → `arrayOf(ks.getCertificate(alias) as X509Certificate)`, `chooseServerAlias`/`chooseEngineServerAlias` → the alias, client methods → null. Don't rely on `KeyManagerFactory.init(androidKeyStore, null)`: its behaviour with Keystore keys varies by Android version.
- `SSLContext.getInstance("TLS").apply { init(arrayOf(km), null, null) }.serverSocketFactory`.
- Also expose `fingerprint(): String` (SHA-256 of the cert, colon hex) for the admin page, so the admin can compare it with what the browser shows.

### 1c. Spike first
Before anything else, wire only 1a/1b into the service and check on a **real phone** (not only the emulator): `curl -kv https://<ip>:<port>/api/status` completes a TLS 1.3 handshake, and Chrome on the tablet loads the page after the warning. Time a cold handshake (expect tens of ms). If the Keystore key can't do server-side TLS on the phone, stop and report: the fallback (a software key in a file) needs hand-written certificate code and is a separate decision.

## Step 2: `Auth.kt`

### 2a. State
- `object Auth`, `fun init(context: Context)` (idempotent, stores `applicationContext`, loads prefs `photobooth_auth`). Every public function is `synchronized`.
- Prefs keys: `pw_salt`, `pw_hash` (base64), `pw_iterations` (int), `tokens` (JSON array string).
- Token record: `data class Token(id: String, hash: String, role: Role, createdAt: Long, expiresAt: Long?, lastSeen: Long, label: String)`. `id` = 8 random bytes hex (shown in the admin page and used in URLs; never the hash). `label` = the login request's `User-Agent`, cut to 120 chars.
- `enum class Role { GUEST, ADMIN }` with `fun allows(required: Role)` (admin allows guest).

### 2b. Password
- `hasPassword(): Boolean`.
- `setPassword(pw: String)`: new salt, hash, `commit()` (synchronous: the dialog must not show the QR before it's stored). Minimum 6 characters, enforced in the dialog and the API.
- `checkPassword(pw): Boolean`: recompute with the stored salt and iterations, compare with `MessageDigest.isEqual`.
- `changePassword(current, new, revokeGuests)`.
- `reset()`: removes the password and all tokens (`commit()`).
- PBKDF2: `SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(pw.toCharArray(), salt, iterations, 256))`. Clear the spec's password afterwards.

### 2c. Tokens
- `issue(role, label): Pair<String, Token>`: returns the raw token (for the cookie) and the record. Persist with `commit()`, here and on revoke: `apply()` lost the write when the app was force-stopped right after. `apply()` is only for `lastSeen`.
- `lookup(raw: String): Token?`: hash it, find it, drop it and return null if expired. Updates `lastSeen` in memory; persist at most once a minute (don't write prefs on every thumbnail request).
- `list(): List<Token>`, `revoke(id): Token?`, `revokeAll(role)`.
- On revoke, call `FrameBus.disconnectAuth(id)` (Step 6).

### 2d. Throttling
- `Map<String, Attempts>` keyed by client IP (`session.remoteIpAddress`), in memory only.
- `fun loginAllowed(ip): Long?` returns seconds left on the lock, or null.
- `fun loginFailed(ip)`, `fun loginSucceeded(ip)`. Rules as in the decisions above.

## Step 3: Server (`PhotoboothServer.kt`)

### 3a. Routes and roles
Replace the `when` chain with a small route table: `(method, path or regex) → (required role, handler)`. Keep `knownPaths`/405 behaviour.

| Required role | Routes |
|---|---|
| public | `GET /login`, `GET /login.js`, `GET /app.css`, `POST /api/login` |
| guest | `GET /`, `/index.html`, `/app.js`, `/stream`, `/api/frame.jpg`, `/api/status`, `/api/session`, `POST /api/capture`, `POST /api/session/end`, `/api/photos/…` |
| admin | `GET /admin`, `/admin.js`, `/status.html`, `GET /api/admin/tokens`, `DELETE /api/admin/tokens`, `DELETE /api/admin/tokens/{id}`, `POST /api/admin/password`, `POST /api/logout` |

`id` in `/api/admin/tokens/{id}` is validated with `^[0-9a-f]{16}$`.

### 3b. Auth check (before routing to a handler)
1. `!Auth.hasPassword()` → 503 (HTML page or JSON by route) "Finish setup on the phone".
2. Parse `Cookie` (`session.cookies` works in NanoHTTPD 2.3.1). Look up `pb_admin` first, then `pb_guest`. The caller's role is the highest valid one.
3. Role missing → HTML routes 302 to `/login?next=<uri>`; other routes 401 `{"error":"login required"}`. Role too low → 403.
4. For `/admin*` and `/status.html` without an admin cookie, redirect to `/login?next=/admin` even when a guest cookie exists (the login page then asks for the admin login).

### 3c. Origin check
For POST and DELETE: `session.headers["origin"]` must equal `"https://" + session.headers["host"]`. Otherwise 403. Applies to `/api/login` too.

### 3d. JSON bodies
Replace `drainBody` with `readJson(session, maxBytes = 4096): JSONObject?`. Reject `content-length` > 4096 with 413 *before* reading. Then `parseBody(files)` and `JSONObject(files["postData"])`. Routes that take no body still drain it, as before.

### 3e. Login / logout
- `POST /api/login {password, role: "guest"|"admin"}`:
  - throttled → 429 `{error, retryAfterSec}`
  - wrong → 401 `{"error":"Wrong password"}`, `Auth.loginFailed`
  - right → `Auth.issue(role, userAgent)`, `Set-Cookie` (attributes from the decisions), 204.
  - A guest login on a browser that already has a valid `pb_guest` revokes the old one first, so the token list doesn't fill with duplicates from the same tablet.
- `POST /api/logout`: revoke the caller's admin token, `Set-Cookie: pb_admin=; Max-Age=0; …`, 204.
- NanoHTTPD `addHeader` keeps one value per name, so only ever set one cookie per response.

### 3f. Admin APIs
- `GET /api/admin/tokens` → `{tokens:[{id, role, createdAt, lastSeen, expiresAt, label, current}]}`. `current` marks the caller's own admin token. Also `certFingerprint` from `TlsCert.fingerprint()`.
- `DELETE /api/admin/tokens/{id}` → 204, or 404 if unknown.
- `DELETE /api/admin/tokens` → revoke all **guest** tokens, 204.
- `POST /api/admin/password {current, new, revokeGuests}` → 204; 401 on a wrong `current` (counts towards throttling); 400 if `new` is shorter than 6.

### 3g. Small things
- Every response: `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`.
- `/api/status` adds `"role": "guest"|"admin"` so pages know who they are.
- `stream()`: pass the caller's token id into `FrameBus.connect` (Step 6).

## Step 4: `PhotoboothService.kt` and `NetworkInfo.kt`
- `onCreate`: `Auth.init(applicationContext)` next to `PhotoboothSession.init`.
- `startServer()`: build the factory once (`TlsCert.serverSocketFactory()`); call `makeSecure(factory, arrayOf("TLSv1.3", "TLSv1.2"))` on **each** `PhotoboothServer` before `start()` (both the saved-port and the port-0 attempt). If `TlsCert` throws, log it and `stopSelf()` like a failed bind.
- `NetworkInfo.serverUrl`: `"https://$it:$port/"`; update its doc comment.

## Step 5: Phone UI (`PhotoboothQrDialog.kt`)

### 5a. Set password
- At the top of `show()`, after the existing permission/port checks: `Auth.init(activity.applicationContext)`; if `!Auth.hasPassword()`, show the set-password dialog instead of the QR.
- Dialog: title "Set admin password", two `EditText`s (`TYPE_TEXT_VARIATION_PASSWORD`), a short line "Used by the tablet and the admin page. Not stored on the phone; only a hash is." Save button checks: both match, at least 6 chars. Override the positive button's click listener so a bad entry keeps the dialog open with an error on the field.
- On save: `Auth.setPassword(pw)`, dismiss, then call `show()` again (now shows the QR).

### 5b. QR dialog
- Add a neutral button "Reset admin password" → confirmation dialog ("Signs out the tablet and admin. You'll set a new password next.") → `Auth.reset()` → back to 5a.
- Optionally show the cert fingerprint's first 4 bytes under the URL, small, so the admin can match it against the browser.

### 5c. Strings
Add the dialog strings to `res/values/strings.xml` with the `photobooth_` prefix.

## Step 6: `FrameBus.kt`
- Store `viewerAuthId: String?` next to `viewerId`. `connect(id, authId)` sets it.
- `fun disconnectAuth(authId: String)`: if the current viewer's `authId` matches, end it the same way a takeover does (the existing `awaitNewer` already returns null when the viewer token changes).

## Step 7: Web app

### 7a. `login.html` / `login.js`
- One password field and a button. Reads `next` from the query string; accepts it only if it starts with `/` and not `//` (no open redirect); default `/`.
- Role = `admin` if `next` starts with `/admin` or `/status`, else `guest`. The heading says which ("Unlock photobooth" / "Admin login").
- `fetch('/api/login', {method:'POST', headers:{'Content-Type':'application/json'}, body})`. 204 → `location.replace(next)`. 401 → "Wrong password". 429 → "Too many tries, wait N s". 503 → "Finish setup on the phone".
- Uses `app.css`. No inline script (keeps a CSP possible later).

### 7b. `app.js`
- In `poll()` and `send()`: a 401 → `location.replace('/login?next=/')`. A stream error already triggers reconnects; `poll()` sees the 401 first and redirects, so a revoked tablet ends up on the login page.
- `fetch` on same origin already sends cookies and `Origin`; nothing else changes.
- The `myId` comment about `crypto.randomUUID` missing on plain HTTP can now go: use `crypto.randomUUID()`.

### 7c. `admin.html` / `admin.js`
- **Devices:** table from `GET /api/admin/tokens`: role, label (shortened UA), created, last seen, a Revoke button (hidden on your own row). "Sign out all tablets" button → `DELETE /api/admin/tokens` with a `confirm()`.
- **Password:** current, new, repeat, "Also sign out all tablets" checkbox → `POST /api/admin/password`.
- **Certificate:** the fingerprint, with a line saying it should match what the browser shows.
- Links: controller (`/`), status page (`/status.html`), Log out (`POST /api/logout` then go to `/login?next=/admin`).
- On 401 → `/login?next=/admin`.

## Step 8: Build and verify
1. `./gradlew build` (no dependency changes, so no verification-metadata update).
2. Install on the phone. Open the photobooth QR: the set-password dialog appears; mismatched or short passwords are refused; after saving, the QR shows `https://…`.
3. With curl from a laptop on the same Wi-Fi (`-k` skips the cert check):
   - `curl -k https://<ip>:<port>/api/status` → 401.
   - `curl -k -i https://<ip>:<port>/` → 302 to `/login?next=/`.
   - `curl -k -X POST https://<ip>:<port>/api/capture` → 403 (no `Origin`).
   - Login: `curl -k -i -H "Origin: https://<ip>:<port>" -H "Content-Type: application/json" -d '{"password":"…","role":"guest"}' https://<ip>:<port>/api/login` → 204 with `Set-Cookie: pb_guest=…`.
   - With that cookie: `/api/status` → 200; `/api/admin/tokens` → 403; `/admin` → 302 to login.
   - Six wrong passwords in a row → 429 with `retryAfterSec`.
4. Tablet: scan the QR, accept the warning, log in, watch the stream, take and delete a photo. Restart the app on the phone: the tablet keeps working without logging in again.
5. Admin: open `/admin` on a laptop, log in, see the tablet in the list, revoke it → the tablet's stream stops and it lands on the login page.
6. Change the password with "sign out all tablets" ticked → the tablet must log in with the new password.
7. Phone: "Reset admin password" → server answers 503 until a new one is set; old cookies no longer work.
8. Clear app data → a new cert; the tablet shows the warning again (expected).

## Done when
- No page, stream, image or API is reachable without logging in, and a guest can't reach anything admin.
- The QR shows `https://`; the tablet accepts the warning once per IP and logs in once.
- Revoke, password change and phone-side reset all behave as in Step 8.
- No upstream files changed, no new dependencies.
