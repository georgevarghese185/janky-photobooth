---
name: "SnapBooth"
description: "Warm graphite dark-mode design system with neon terracotta and crisp mint accents for a guest-tapped event photobooth."
---

## Overview

SnapBooth is designed for guests tapping a shared tablet or kiosk screen at an event. It pairs a warm graphite theater backdrop (`#151313`) with energetic terracotta (`#F16345` / `#FFB4A4`) and crisp mint (`#4DDCC6`) accents so live camera feeds and captured portraits pop without glare. The tone is warm, encouraging, and tactile—large pill targets, clear shot progress, and zero developer clutter.

## Colors

The palette anchors on deep warm graphite surfaces so skin tones and event lighting look natural in the viewfinder. Terracotta drives primary capture and retake actions, while mint signals ready states, saved shots, and active timers.

- **Primary:** Warm terracotta (`#F16345` container / `#FFB4A4` role) for primary CTAs and active capture states.
- **Secondary:** Crisp mint (`#4DDCC6`) for confirmed shots, live status, and active timer pills.
- **Surface:** Warm graphite (`#151313` base, `#1D1B1B` low, `#211F1F` container, `#2C2929` high) to frame the viewfinder without pure `#000000` halation.

```yaml
colors:
  primary: "#FFB4A4"
  on-primary: "#630E00"
  primary-container: "#F16345"
  on-primary-container: "#4B0800"
  secondary: "#4DDCC6"
  on-secondary: "#003730"
  secondary-container: "#00B4A0"
  on-secondary-container: "#003F37"
  tertiary: "#66D6EB"
  on-tertiary: "#00363E"
  error: "#FFB4AB"
  on-error: "#690005"
  error-container: "#93000A"
  on-error-container: "#FFDAD6"
  background: "#151313"
  on-background: "#E7E1E0"
  surface: "#151313"
  surface-container-lowest: "#100E0E"
  surface-container-low: "#1D1B1B"
  surface-container: "#211F1F"
  surface-container-high: "#2C2929"
  surface-container-highest: "#373434"
  on-surface: "#E7E1E0"
  on-surface-variant: "#E0BFB8"
  outline: "#A88A84"
  outline-variant: "#59413C"
  scrim: "#000000"
```

## Typography

**Outfit** gives prompts, countdowns, and modal headings a friendly, rounded presence from arm's length. **Inter** keeps action labels and helper copy crisp, while **JetBrains Mono** renders camera telemetry (`15.0 fps · 69% · 24.5 °C`) and shot counters with `tabular-nums`.

```yaml
typography:
  display-lg:
    fontFamily: "Outfit"
    fontSize: 64px
    fontWeight: 700
    lineHeight: 72px
    letterSpacing: -1px
  display-lg-mobile:
    fontFamily: "Outfit"
    fontSize: 32px
    fontWeight: 700
    lineHeight: 40px
    letterSpacing: -0.5px
  headline-lg:
    fontFamily: "Outfit"
    fontSize: 28px
    fontWeight: 600
    lineHeight: 34px
    letterSpacing: -0.25px
  headline-md:
    fontFamily: "Outfit"
    fontSize: 22px
    fontWeight: 600
    lineHeight: 28px
    letterSpacing: 0px
  title-md:
    fontFamily: "Inter"
    fontSize: 16px
    fontWeight: 600
    lineHeight: 22px
    letterSpacing: 0px
  body-md:
    fontFamily: "Inter"
    fontSize: 14px
    fontWeight: 400
    lineHeight: 20px
    letterSpacing: 0px
  label-lg:
    fontFamily: "Inter"
    fontSize: 15px
    fontWeight: 600
    lineHeight: 20px
    letterSpacing: 0.1px
  label-sm:
    fontFamily: "JetBrains Mono"
    fontSize: 12px
    fontWeight: 500
    lineHeight: 16px
    letterSpacing: 0.25px
```

## Layout & Spacing

The kiosk uses a **Theater Dock** layout: a full-height centered viewfinder framed with comfortable outer breathing room (`24px`), a compact top utility bar (session progress, phone status pill, fullscreen), and a floating glassmorphic bottom dock holding the timer selector, tactile shutter button, horizontal mini-strip, and `End session`. Built on an `8px` spacing grid (`4px` micro step).

```yaml
spacing:
  gutter-xs: 4px
  gutter-sm: 8px
  gutter-md: 16px
  gutter-lg: 24px
  gutter-xl: 32px
  section: 48px
  page-margin: 24px
```

## Elevation & Depth

Depth is conveyed through **tonal surface layering** (`surface` → `surface-container` → `surface-container-high`) and subtle translucent backdrop blur (`backdrop-blur-md`) on floating docks and status pills over the live camera feed. Hairline `1px` `outline-variant` borders separate floating controls from the viewfinder without heavy drop shadows.

## Shapes

**Tactile Pill** shape language: interactive buttons, timer chips, and status pills use `9999px` full pill radii for effortless tapping. The live viewfinder and review photo frame use `20px`–`24px` rounded corners, with `12px` inner radii on thumbnail previews.

```yaml
rounded:
  sm: 8px
  DEFAULT: 12px
  md: 16px
  lg: 20px
  xl: 24px
  full: 9999px
```

## Motion & Micro-interaction

Interactions feel immediate and physical. Button presses and timer chip switches respond within `100ms`, while the photo review modal enters with a smooth `220ms` deceleration curve.

```yaml
motion:
  state-change:
    duration: 100ms
    delay: 0ms
    timingFunction: ease-out
  surface-enter:
    duration: 220ms
    delay: 0ms
    timingFunction: cubic-bezier(0.2, 0, 0, 1)
  surface-exit:
    duration: 150ms
    delay: 0ms
    timingFunction: cubic-bezier(0.3, 0, 1, 1)
```

## Voice & Content Strategy

- **Tone of voice:** Warm, encouraging event host—playful and clear ("Strike a pose", "2 of 4 · Looking good", "Retake this shot"). Never robotic or developer-facing.
- **Capitalisation:** Sentence case on all buttons, pills, and headings.
- **Terminology:** Use "shot" (not "capture" or "frame"), "session" (not "batch"), and "timer" (not "delay").
- **Button labels:** Verb-first or clear outcome (`Take photo`, `Retake shot`, `Delete photo`, `Keep & close`, `End session`).
- **Numbers & telemetry:** Use `tabular-nums` in `JetBrains Mono` for `15.0 fps`, `69%`, `24.5 °C`, and `2 of 4`.

## Components

Component implementations live as individual HTML sticker sheet files in
`components/`. Each file contains the canonical, styled HTML components with
`<!-- COMPONENT: name -->` comment markers. Read each file before use.

- **Button** → `@components/button.html` — `button-primary`, `button-icon`, `button-with-icon`
- **Chip** → `@components/chip.html` — `chip-action`, `chip-input`, `chip-with-icon`
- **Modal** → `@components/modal.html` — `modal-standard`, `modal-alert`, `modal-drawer`
- **Typography** → `@components/typography.html` — `typography-display`, `typography-body`, `typography-label`
