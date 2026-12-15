# CLAUDE.md

## What this repo is
A fork of the open-source **GrapheneOS Camera** app (upstream: https://github.com/GrapheneOS/Camera). It's a CameraX-based Android camera app that runs on any Android device, not only GrapheneOS.

We're turning it into **Janky Photobooth**:
- A phone runs the app as an unattended photobooth camera.
- A tablet on the same Wi-Fi controls it through a web app the phone serves over the LAN: live preview, timed capture, session gallery.
- At the end of each session, the photos go to Google Drive and guests get a QR code for the folder link.

**Read [PHOTOBOOTH.md](PHOTOBOOTH.md) first.** It's the requirements doc and the source of truth for scope and decisions. Keep it updated when requirements change. The phased build plan is in [PLAN.md](PLAN.md).

## Working style
- Be concise: short bullets instead of paragraphs, and only as much explanation as the point needs.
- Spend tokens carefully: read only the parts of files you need (the two big files are ~2k lines each) and don't re-read or restate what's already known.

## Guiding principles
- **Keep the existing camera UI working.** The operator still uses it on the phone for focus, exposure, zoom, etc. Add photobooth features alongside it rather than rewriting it.
- Keep the upstream diff small where practical, so it stays easy to reason about and merge.
- Prefer few dependencies. Google Drive and OAuth go through plain HTTPS/REST calls: no Google Play Services, no heavy Google SDKs.

## Codebase map (`app/src/main/java/app/grapheneos/camera/`)
- `CamConfig.kt` (~2.4k lines): the CameraX setup hub. Binds use cases, holds camera state, modes and settings. This is where the camera hooks go (MJPEG frames via ImageAnalysis, remote capture).
- `ui/activities/MainActivity.kt` (~2.1k lines): the main camera UI. `Secure*`, `*Capture*` and `VideoOnly*` activities are variants of it.
- `capturer/ImageCapturer.kt`, `capturer/ImageSaver.kt`: take and save photos (MediaStore).
- `ui/CountDownTimerUI.kt`: the existing self-timer. `analyzer/QRAnalyzer.kt`: an existing ImageAnalysis usage to use as a reference.
- `util/SharedPrefs.kt`: preferences helpers.
- `androidxc/`: vendored, patched copies of the AndroidX EXIF classes. Don't modify them.

## Build
- Gradle Kotlin DSL; versions are in `gradle/libs.versions.toml`. JDK toolchain 17; CI uses JDK 25 and runs `./gradlew build`.
- Build variants: `debug` (`.dev` suffix), `release`, `play`.
- **Dependency verification is on** (`gradle/verification-metadata.xml`). After adding or changing dependencies, regenerate it with `./gradlew --write-verification-metadata sha256 build`, or the build fails.
- Planned: change `applicationId` to `com.georgevm.janky_photobooth`. The `namespace` can stay `app.grapheneos.camera`.
