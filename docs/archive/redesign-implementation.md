# Redesign Implementation: guest web app

Restyle and restructure the tablet controller to match [design/](../design/). Read [CLAUDE.md](../../CLAUDE.md), [PHOTOBOOTH.md](../../PHOTOBOOTH.md) and [design/design-system.md](../design/design-system.md) first. Comes after Phase 7 of [PLAN.md](../../PLAN.md), before Phase 8.

## Progress
- [x] 0. Commit Phase 7
- [x] 1. Foundations + mock server
- [x] 2. Screen states + welcome
- [x] 3. Booth screen
- [x] 4. Gallery + confirm dialogs
- [x] 5. Finishing uploads
- [x] 6. QR screen
- [ ] 7. Edge states, layouts, docs, real devices

Do one step at a time. Each ends with a screenshot check against its mockup, a ticked box here and a commit.

## Scope
- Almost all in `app/src/main/assets/web/`: `index.html`, `app.css`, `app.js`.
- Server: only font routes in `PhotoboothServer.kt`.
- Session, capture, upload queue and Drive logic don't change.
- No build step, no JS/CSS libraries, no CDN.

## Decisions (defaults, confirm before the step that uses them)
| # | Question | Default | Step |
|---|---|---|---|
| A | Welcome picture | The live preview, framed. No stock photo. | 2 |
| B | "Start new session" on the QR screen | Goes to the welcome screen. 10 s lock stays. | 6 |
| C | "Back to booth" on finishing uploads | Confirm, then a new session. The old one keeps uploading and is shared later. It never reopens the ended session. | 5 |
| D | "View QR code" on finishing uploads | Left out: the QR appears on its own. Showing it early means sharing the folder before uploads finish, a phone-side change. | 5 |
| E | fps/battery chip and "status" link | Removed from the guest page (not in mockups). `/status.html` stays for the operator. | 3 |
| F | Default timer | Stays 3 s (mockup shows 5 s selected). | 3 |

## Mockups vs. design doc
- Mockups win. So: "photos" (not "shot"), no status pill or session-progress bar in the top bar.
- `components/*.html` referenced by the doc weren't supplied; build from the tokens and mockups.

## Not in the mockups (restyle with the same tokens)
Countdown, "Hold still", flash, error banner, "Another screen is showing the preview", toast, give-up notice, confirm dialogs, pending/failed upload states, failed-photo warning on the QR screen, portrait layout.

## Step 0: commit Phase 7
The working tree holds uncommitted Phase 7 work. Commit it alone so the redesign diff stays separate.

## Step 1: foundations
- Mock server (scratch, not committed): serves `assets/web/` and fakes `/api/status`, `/api/session*`, `/api/photos/*`, `/stream`, with a switch for each state (empty, photos, ending, shared, failed upload, notice, taken over).
- `app.css`: colour, type, spacing, radius and motion tokens as CSS variables.
- Fonts: Outfit, Inter, JetBrains Mono as local woff2 (+ OFL licence files) in `assets/web/fonts/`. Public route (the login page needs them), `font/woff2`, long cache.
- Inline SVG icons: camera, fullscreen, play, QR, download, check, spinner, close, chevrons, trash, restart.
- Shared classes: primary/secondary/danger pill, icon button, card, status pill, thumbnail badge, modal.
- `login.html` and `admin.html` share `app.css`: check they still work.

## Step 2: screen states + welcome (mockup 1)
- One function picks the screen: `welcome | booth | ending | shared`.
- `welcome` = state `active`, no photos, and Start not tapped for this session id (keep the id in `sessionStorage`). Deleting every photo must not return to welcome.
- Welcome: framed preview left, card with heading, four numbered steps, "Start session".
- Keep a single `<img id="live">` and move it by CSS, so the stream doesn't reconnect between screens.
- After a give-up the id changes, so welcome shows with the notice on top.

## Step 3: booth (mockups 2, 3)
- Top bar: Fullscreen only.
- Viewfinder: rounded frame with inner hairline; aspect ratio from `stream.width/height`, never cropped; mirroring kept.
- Dock: timer pills, round shutter (tap again cancels countdown), photo stack, "End session".
- Photo stack replaces the thumbnail strip: latest thumb with upload badge, "N photos / View all". Hidden with no photos, as is "End session".
- Countdown, hold, flash, banner, taken-over, toast restyled.

## Step 4: gallery + dialogs (mockups 4, 5)
- "View all" or a tap on the stack opens a modal at the newest photo.
- Header: "Photo N of M", upload pill (Waiting / Uploading / Uploaded / Failed), close.
- Large photo with prev/next; thumbnail row with badges and paging arrows when it overflows.
- Delete shows the neighbouring photo; closes when none is left.
- Live updates: badges and pill change without reloading images; keeps the viewed photo when another is added or removed.
- Styled dialog replaces both `confirm()` calls (delete, end session). It closes if the session ends from another tablet.

## Step 5: finishing uploads (mockup 6)
- Spinner, "Finishing your uploads…", "Waiting for N remaining photos".
- Progress bar and "X of Y uploaded", counted from `photos[].upload` (not `share.left`, which also counts deletes).
- When only deletes or sharing remain: "Almost done…".
- Thumbnail row with per-photo state.
- "Back to booth" per decision C: `/api/session/next` refuses `ending` today, so it needs a small phone-side route that gives up on request (reuse `PhotoboothSession.giveUp`, without the failure notice). This is the one logic change; skip it if C is rejected.
- Keep the "Waiting for Drive / Connection trouble" hint in the footer line.

## Step 6: QR screen (mockup 7)
- Card: QR left with "All N photos uploaded" (or "X of N uploaded" if some failed), text right.
- Instruction box: "Take a photo of this QR code so you don't lose your link! (Pictures will be deleted in a few days)".
- "Start new session" with the existing 10 s countdown lock.

## Step 7: finish
- Check 1080×864 (mockup size), 1280×800 and portrait; no scrolling, touch targets ≥ 48 px.
- Run every mock state, then `assembleDebug` and `lintDebug`.
- Update `PHOTOBOOTH.md` (welcome screen, photo stack + gallery, button names) and `PLAN.md`; move this file to `docs/archive/`.
- Real tablet + phone: full guest flow, scan the QR, check heat (the welcome screen keeps the preview running).

## Verification
- `assembleDebug` and `lintDebug` pass; no dependency changes.
- Every screen checked in a browser against a fake phone server at 1080×864, plus spot checks at 1280×720 and 800×1280: capture, delete, end, leave, give-up notice, failed upload, login page.
- As built: the steps 2–6 landed in one commit (same three files). The gallery's thumbnail arrows step between photos and wrap around.
- **Not done:** real tablet and phone (live stream, fonts over the phone's HTTPS server, `/api/session/leave`).
