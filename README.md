# Janky Photobooth

A photobooth made from two devices you already have. An Android phone is the camera, a tablet is the screen, and guests take their photos home by scanning a QR code.

![The welcome screen on the tablet](docs/screenshots/tablet-welcome.webp)

> The people in these pictures are drawings, and the QR codes are made up.

## For guests

| Pose | Pick a filter |
| --- | --- |
| ![Live camera with timer and shutter button](docs/screenshots/tablet-camera.webp) | ![Filter picker with party hats on](docs/screenshots/tablet-filters.webp) |
| **Countdown** | **See the photo straight away** |
| ![A big number two over the live camera](docs/screenshots/tablet-countdown.webp) | ![The new photo held up like a print](docs/screenshots/tablet-photo-taken.webp) |
| **Keep the good ones** | **Photos upload** |
| ![Reviewing a photo, with delete and done buttons](docs/screenshots/tablet-review.webp) | ![Upload progress](docs/screenshots/tablet-uploading.webp) |
| **Scan the code** | **Slideshow while nobody's there** |
| ![QR code next to the group's prints](docs/screenshots/tablet-qr-code.webp) | ![Past photos landing on a pile like prints](docs/screenshots/tablet-slideshow.webp) |

### On their own phone

| All their photos | One photo: swipe, zoom, save |
| :---: | :---: |
| <img src="docs/screenshots/guest-photos.webp" width="280" alt="The group's four photos with a save all button"> | <img src="docs/screenshots/guest-one-photo.webp" width="280" alt="One photo, full width, with a save button"> |

## For the host

| Host page | Setup | Use another phone |
| :---: | :---: | :---: |
| <img src="docs/screenshots/phone-host.webp" width="250" alt="Host page with booth health and switches"> | <img src="docs/screenshots/phone-setup.webp" width="250" alt="Setup rows for Drive, guest links, frame and devices"> | <img src="docs/screenshots/phone-another-phone.webp" width="250" alt="QR code that opens the host page on another phone"> |
| **Everything's working** | **Something needs fixing** | **How to fix it** |
| <img src="docs/screenshots/phone-status-good.webp" width="250" alt="Green status ring with a tick"> | <img src="docs/screenshots/phone-status-fix.webp" width="250" alt="Status ring with two red pieces and Fix this buttons"> | <img src="docs/screenshots/phone-fix-tablet.webp" width="250" alt="Steps for reconnecting the tablet"> |

| Every photo of the night | Share one, or take it out of the slideshow |
| --- | --- |
| ![All photos by group](docs/screenshots/tablet-all-photos.webp) | ![One photo with share and slideshow buttons](docs/screenshots/tablet-one-photo.webp) |
| **If the camera drops out, it recovers by itself** | |
| ![A calm message: We'll be right back](docs/screenshots/tablet-camera-away.webp) | |

## How it works

- **Camera phone** (`app/`): takes the photos and serves the booth's screens over the local Wi-Fi.
- **Tablet** (`controller/`): a small app that finds the phone and shows the booth full screen.
- **Google Drive**: each group's photos upload to the host's own private Drive.
- **Guest page** (`guest/`): opens a group's photos from their QR code, until the link expires.

More detail: [PHOTOBOOTH.md](PHOTOBOOTH.md) (what it does and why), [PLAN.md](PLAN.md) (build plan), [guest/README.md](guest/README.md) (guest page).

## Credits

The camera app is a fork of [GrapheneOS Camera](https://github.com/GrapheneOS/Camera), based on Android's CameraX library. See [LICENSE](LICENSE).
