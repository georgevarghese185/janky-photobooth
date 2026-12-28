# Janky Photobooth

A photobooth made from two devices you already have. An Android phone is the camera, a tablet is the screen, and guests take their photos home by scanning a QR code.

**[See what every screen looks like](docs/screenshots/)** · **[What's new](CHANGELOG.md)**

<img src="docs/screenshots/tablet-welcome.webp" width="720" alt="The welcome screen: the live picture fills the tablet, with a headline and a Start button">

## How it works

- **Camera phone** (`app/`): takes the photos and serves the booth's screens over the local Wi-Fi.
- **Tablet** (`controller/`): a small app that finds the phone and shows the booth full screen.
- **Google Drive**: each group's photos upload to the host's own private Drive.
- **Guest page** (`guest/`): opens a group's photos from their QR code, until the link expires.

More detail: [PHOTOBOOTH.md](PHOTOBOOTH.md) (what it does and why), [PLAN.md](PLAN.md) (build plan), [guest/README.md](guest/README.md) (guest page).

## What it does

- **Live picture** on the tablet, with a timer, filters and a review screen.
- **Filters** that follow faces, and lighting looks. They run on the phone, and pictures aren't sent anywhere for them.
- **Photo frame**: put a logo or a border on every photo.
- **Host page** on any phone: how the booth is doing, all photos, the welcome message, brightness and white balance.
- **Slideshow** of past photos when nobody's using the booth.

## Credits

The camera app is a fork of [GrapheneOS Camera](https://github.com/GrapheneOS/Camera), based on Android's CameraX library. See [LICENSE](LICENSE).
