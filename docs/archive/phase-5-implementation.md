# Phase 5 Implementation: Google Drive connect

Record of Phase 5 of [PLAN.md](../../PLAN.md), written after it was built. Requirements are in [PHOTOBOOTH.md](../../PHOTOBOOTH.md).

**Goal:** the admin connects one Google account from the admin page, and the app creates its `Photobooth` root folder.

**Out of scope:** session folders, uploads, deletes, sharing. Those are Phases 6 and 7.

## Decisions
- **Device code flow** over `HttpURLConnection` + `org.json`. No new dependencies.
- **Scope:** `drive.file` only. It also covers `about.get`, so the account email needs no extra scope.
- **Client ID and secret** are entered on the admin page. The secret is never sent back to the browser. A saved secret is only reused with its own client ID.
- **Storage:** plain prefs file `photobooth_drive` (SharedPrefs are excluded from backups): client ID, secret, refresh token, email, folder id. The access token stays in memory.
- **Sign-in is polled on the phone,** so it finishes with the admin page closed. A pending sign-in is lost if the app restarts.
- **Root folder:** reuse the saved one if it isn't trashed, else the oldest `Photobooth` folder the app made in My Drive, else create one.
- **Disconnect** forgets the tokens and folder id, keeps the client ID and secret, and revokes at Google (best effort).
- **`invalid_grant`** on refresh disconnects and tells the admin to connect again.

## Files
All under `app/src/main/`.

| File | Change |
|---|---|
| `java/app/grapheneos/camera/photobooth/GoogleHttp.kt` | new: blocking HTTPS calls, error parsing |
| `java/app/grapheneos/camera/photobooth/Drive.kt` | new: device flow, tokens, root folder |
| `java/app/grapheneos/camera/photobooth/PhotoboothServer.kt` | admin-only Drive routes |
| `java/app/grapheneos/camera/photobooth/PhotoboothService.kt` | `Drive.init` |
| `assets/web/admin.html`, `admin.js`, `app.css` | Google Drive section |

## API (admin only)
| Route | Does |
|---|---|
| `GET /api/admin/drive` | state: `disconnected`, `pending` or `connected` |
| `POST /api/admin/drive/connect` | start sign-in; blank values use the saved ones |
| `POST /api/admin/drive/cancel` | drop a pending sign-in |
| `POST /api/admin/drive/folder` | check the account and folder, creating the folder if needed |
| `DELETE /api/admin/drive` | disconnect |

Failures answer **409** with `error`, not 401, which the admin page treats as logged out.

## For Phase 6
- `Drive.rootFolderId()` returns the root folder, creating it if needed. It blocks.
- The token refresh and retry-on-401 wrapper (`driveCall`) is private in `Drive.kt`; put upload and delete calls there or widen it.
- `GoogleHttp` has no multipart or streaming upload, and no `DELETE` yet.

## Verification
- `assembleDebug` and `lintDebug` pass.
- Emulator: role and origin checks; real Google rejecting a made-up client.
- Emulator with a temporary local fake Google: sign-in, cancel, app restart, trashed folder, revoked access, disconnect.
