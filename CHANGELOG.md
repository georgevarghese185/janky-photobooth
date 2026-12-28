# Release notes

Newest first. The camera app's version is at the bottom of its setup screen ("Booth version 26").

## Version 26 (27 December 2026)

A checkpoint with everything since version 12: a new welcome screen, more filters that are quicker, a smooth preview with face filters, and camera controls. The tablet app stays at version 6.

### New

- **Welcome screen.** The live picture fills it like a mirror, with the headline and one Start button. The steps are plain text, so nothing else looks like something to tap.
- **Logo on the welcome screen.** If there's a photo frame, its logo shows in the corner it has in the photos, clear of the words.
- **Camera controls.** Brightness and white balance, applied by the camera itself, so the preview and the photos match. White balance is automatic, one of five steps from cool to warm, or automatic but held as it is. Use the Adjust button on the phone's camera screen, or "Camera look" on the host page, which has its own live picture.
- **Filters in three sections.** Pretty (flower crown, rings, veil, tiara, butterflies, hearts, heart glasses), Lighting (dreamy, golden hour, candlelight, rosy, party lights, bright, film, black and white) and Funny (party hat, disguise, big mouth, bug eyes).
- **Filters on the camera screen.** Six are a tap away under "Try a filter", and "Remove filter" takes one off.
- **"Keep the logo readable".** A switch on the host page. On, a logo on the frame reads correctly while the live picture is mirrored. Off, the frame flips with the picture. Saved photos are always the right way round.

### Improved

- **Smooth preview with face filters.** Finding faces no longer holds up the picture. It happens on the side: the hat or flowers pop in once a face is found, then move along with it.
- **Filtered photos should be ready sooner.** The phone uses all its processor cores, looks for faces where the preview had them first, and rests the preview meanwhile. The result is the same, pixel for pixel, for all eight lighting looks.
- **Google Drive status.** It asks Google every 30 seconds, instead of only remembering that it was connected, and says what to do when something is wrong.
- **Taking and reviewing photos.** The screen dims behind the countdown, Delete and Download are bigger and further apart, and the last button says "Review and Download".
- **Look.** An elegant headline font, and white Start buttons.

### Fixed

- Swiping between photos no longer shows the previous photo while the next one loads.
- Disconnecting Google Drive on one phone no longer signs out the others. Versions before 14 still do that, so update every phone first.

### For developers

- With `-PpickupTest`, the debug build is no longer debuggable, because Android runs those much slower. `adb shell run-as` doesn't work on it.
- After installing over adb, `adb shell cmd package compile -m speed -f com.georgevm.janky_photobooth.pickup` makes it run at full speed from the start.
- The phone's log, tag `PhotoFrame`, says how long opening, drawing and saving each edited photo took.
- New files: `CameraLook.kt` (settings and camera), `PhotoboothAdjust.kt` (the panel on the phone), and `FaceTracker.kt` (remembers faces between searches and predicts where they are; no Android in it, and it has its own tests).
- New font: Instrument Serif, under the SIL Open Font License. No new libraries.

### Updating

Install over the old version. Settings, the password and the Drive sign-in are kept. Uninstalling removes them.

### Still to check

- How much quicker filtered photos are on a Pixel 7, and how its white balance steps look in the room.
- That a guest's QR code opens on a phone that isn't on the booth's Wi-Fi.
- A frame with its logo at the bottom middle pushes the welcome text up, which can cover faces.

## Version 12 (25 December 2026)

The first version sent to this repository: the redesigned booth, the tablet app, face filters, the slideshow, the host and status pages, easier setup, and expiring guest links.
