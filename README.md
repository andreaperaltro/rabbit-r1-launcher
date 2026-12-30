# R1 Launcher

An original, pixel-style home screen for the **Rabbit R1** running a **LineageOS 21 GSI**
(Android 14). It replaces the stock launcher with a small system of HTML/JS mini-apps that use
the R1's scroll wheel, side button and rotating camera, with a UI designed in Figma.

> Unofficial hobby project. Not affiliated with, endorsed by or supported by Rabbit Inc.
> Unlocking and flashing your R1 voids the warranty and can brick it. Read [Risks](#risks) first.

| Home | Notifications | Menu | Power menu | Settings | Bussola |
|---|---|---|---|---|---|
| ![](docs/screens/home.png) | ![](docs/screens/notifications.png) | ![](docs/screens/menu.png) | ![](docs/screens/power-menu.png) | ![](docs/screens/settings.png) | ![](docs/screens/bussola.png) |

| Settings: a group | Settings: Memoria |
|---|---|
| ![](docs/screens/settings-group.png) | ![](docs/screens/settings-memoria.png) |

| Camera: the wheel shows the looks as a list | Camera: drag for the two values, diagonally for both |
|---|---|
| ![](docs/screens/camera-list.png) | ![](docs/screens/camera-drag.png) |

Camera, the looks (order of the wheel; full table in [Camera looks](#camera-looks)):

| Calda 400 | Diapositiva | Bianco e nero | Dolce vita | Scaduta | Istantanea |
|---|---|---|---|---|---|
| ![](docs/screens/camera-calda-400.png) | ![](docs/screens/camera-diapositiva.png) | ![](docs/screens/camera-bianco-e-nero.png) | ![](docs/screens/camera-dolce-vita.png) | ![](docs/screens/camera-scaduta.png) | ![](docs/screens/camera-istantanea.png) |

| Cinema notte | Estate 90 | Petrolio | Seppia | Cross | Notte 3200 |
|---|---|---|---|---|---|
| ![](docs/screens/camera-cinema-notte.png) | ![](docs/screens/camera-estate-90.png) | ![](docs/screens/camera-petrolio.png) | ![](docs/screens/camera-seppia.png) | ![](docs/screens/camera-cross.png) | ![](docs/screens/camera-notte-3200.png) |

| Giocattolo | Pastello | Pixel | Pixel B/N | Palmare | Tubo catodico |
|---|---|---|---|---|---|
| ![](docs/screens/camera-giocattolo.png) | ![](docs/screens/camera-pastello.png) | ![](docs/screens/camera-pixel.png) | ![](docs/screens/camera-pixel-b-n.png) | ![](docs/screens/camera-palmare.png) | ![](docs/screens/camera-tubo-catodico.png) |

| Videocassetta | Termica | Fosfori verdi | 4 colori | Quadricromia |
|---|---|---|---|---|
| ![](docs/screens/camera-videocassetta.png) | ![](docs/screens/camera-termica.png) | ![](docs/screens/camera-fosfori-verdi.png) | ![](docs/screens/camera-4-colori.png) | ![](docs/screens/camera-quadricromia.png) |

| Photos on the iPhone over Wi-Fi | Viewer | Multi-select |
|---|---|---|
| ![](docs/screens/iphone-gallery.png) | ![](docs/screens/iphone-viewer.png) | ![](docs/screens/iphone-select.png) |

The UI is in Italian (the author's language); code and comments are in English.
Screenshots use the built-in demo data, not real notifications.

## Features

- **Pixel UI from Figma**: black screens, Press Start 2P + VT323 fonts, Pixel Icon Library icons,
  1 CSS px = 1 screen px (480×640), one shared stylesheet `assets/ui/ui.css`.
- **Mini-app system**: every app is a folder in `apps/` with `index.html` + `manifest.json`,
  served from inside the APK (WebView + `WebViewAssetLoader`), with a JS bridge `window.r1`.
- **Home**: clock, date, weather (Open-Meteo), battery and the latest notifications. The weather uses the
  device position (one low-power reading at most every 30 min, no GPS kept on); with no position, or if you
  type a city in Settings → Meteo, it uses that city.
- **Notifications**: notifications from the supported apps (Gmail and ChatGPT) as cards in each app's
  colour, plus optional direct Gmail over IMAP with an app password (stored encrypted, on the R1 only).
  A new one arrives at the top of the home filled with its app colour for 4 s; in other apps a banner
  drops from the top (swipe it up to send it away). Swipe a card left to delete it (short swipe: X button,
  long swipe: gone). Gmail cards disappear when the mail is read, archived or deleted elsewhere (only the
  read state is checked; nothing changes in Gmail); ChatGPT cards expire after 2 hours.
- **Camera**: 23 film looks rendered in an OpenGL shader (warm 400, slide, B&W, expired, instant with
  frame, night cinema, pixel, handheld console, CRT, VHS, thermal, green phosphor, 4-colour, CMYK print…:
  full list in [Camera looks](#camera-looks)),
  two controls per look, live while you drag (horizontal and vertical: grain, contrast, warmth, pixel size, threshold…),
  a random light leak for every shot on the expired-film looks, optional orange date stamp, instant shutter on the side button, quick consecutive shots.
  Two engines (Settings → Camera → Motore): **native** (default) and the camera in the browser (see [Camera engines](#camera-engines))
  (JPEG encoding runs in a worker). Held sideways, the photo is saved upright; a firm shake picks a look at random.
  Photos carry the GPS position in their EXIF (see [Location](#location)).
- **Rullino** (camera roll): grid by day, full view, share, delete. Photos are kept once, in
  `Pictures/Rullino`, so Android's gallery sees them too. **Condividi** opens the launcher's own menu
  (wheel + side button or touch, back to close): Wi-Fi / iPhone, the apps that accept a photo with their
  icon, and Android's share sheet as a fallback.
- **Wi-Fi share to iPhone/Mac**: a QR code opens a web gallery served by the R1 on the local network
  (random token in the URL, LAN only, keeps running with the screen off, stops after 10 min idle).
  The QR shows in under half a second; the grid pictures are made in the background while you scan it, and
  photos download four at a time (30 photos, 13.5 MB, in about a second on 5 GHz Wi-Fi, measured from a Mac).
  Fullscreen viewer with swipe, download, multi-select, ZIP, and **save straight to Photos** through
  the iOS share sheet once the R1's own certificate is trusted (the R1 creates a tiny local CA; its
  private key never leaves the device).
- **Gemini**: talk to Google's AI with the side button (press, speak, press again or pause), spoken answer
  through Android's on-device voice, chat cards, wheel to scroll. Uses the **free** Gemini API tier with your own
  key, typed on the R1 (Settings → Gemini) and kept encrypted there; never in this repo. On the free tier Google
  may use the conversations to improve its products. Needs Wi-Fi.
- **Bussola** (compass): pixel-art compass rose and a coordinates view (latitude/longitude, altitude,
  accuracy, speed, satellites); the wheel switches view. The R1 has no magnetometer, so the direction comes
  from walking: the GPS course, or the line between two GPS fixes far enough apart for their error (about
  20 m in a straight line, best outdoors). Then the gyroscope holds it while you stand still and turn, shown
  as estimated and fading as it drifts (10 min), until the next walk sets it again. No direction is made up:
  until then the rose stays grey and says how far to walk.

  | Not oriented yet | Oriented (gyroscope) | Coordinates (sample position) |
  |---|---|---|
  | ![](docs/screens/bussola-walk.png) | ![](docs/screens/bussola.png) | ![](docs/screens/bussola-coords.png) |
- **Livella** (spirit level): a pixel-art bubble with the two angles when the R1 lies flat, the horizon line and its
  angle when it stands on an edge; green and a short vibration under half a degree. **azzera** takes the position
  of now as level until the app is closed; **calibra** removes the sensor's own error with two readings of the
  same place, the second turned by half a turn: on the table, or standing and then upside down (the place need not be level).

  | Flat: bubble and the two angles | On an edge: horizon and angle |
  |---|---|
  | ![](docs/screens/livella.png) | ![](docs/screens/livella-edge.png) |
- **Native bottom menu** (swipe up from the bottom edge) and a **custom power menu**
  (power off / restart / sleep).
- **Back gesture**: swipe from the left edge.
- **Settings**, in groups with the path on top (back goes up one level): Schermo e suoni (brightness,
  volume), Rete (Wi-Fi, Aggiorna via Wi-Fi), Posizione e meteo, Camera (engine), Account e servizi (Gmail, Gemini),
  **Memoria** (free space, what takes it, empty the cache, delete photos older than 1–12 months after a
  confirm with Annulla preselected), Sistema (info, controls test, dev).
- **Screen and battery**: screen off after 3 min idle on battery; always on while plugged in, at 100% until
  you change the brightness in Settings (that level then holds until the next time it is plugged in).
  The Camera closes itself after 3 min without use.


### Camera looks

All 23 looks, in the order of the wheel. Controls:

| Control | What it does |
|---|---|
| Wheel | changes look: a list with the current one in the middle, two before and two after fading out |
| Drag left/right, up/down | changes the look's first / second value while the finger moves; diagonally, both. The values show as small text at the bottom |
| Tap in the middle | both values back to the look as designed |
| Side button | takes the photo |
| Bottom left / bottom right | opens the Rullino / flips the camera |
| DATA (top right) | orange date stamp on the photo, on or off |

Dolce vita draws its halo first on a small copy (120×160), so it shoots about as fast as the others.
Photos always use the full frame (1440×1920). Looks with a light leak get a
different random one (position, colour, size) for every photo.

### Camera engines

The Camera page keeps all the controls and text in both; only who opens the camera and draws the picture changes.

- **Native** (default): Camera2 → SurfaceTexture → OpenGL in the launcher (`NativeCam.kt`), on a view under the
  page, which turns transparent. The page sends its own fragment shader once and the look's values at every
  change, so the 23 looks are the same code in both engines. The camera starts opening as soon as the Camera
  page starts loading, closes with the screen off and reopens by itself with the screen on. Photos are drawn
  at 1440×1920 with the same shader and saved by the launcher, without passing the image through JavaScript.
  If anything goes wrong, the page goes back to the browser engine by itself.
- **Browser**: `getUserMedia` and WebGL in the page. The viewfinder runs on small copies of the camera frames,
  made in a worker (I420 shrunk in WebAssembly), so the GPU queue stays short.

Both ask the camera for the same thing (5–30 fps, stabilization on), so framing and exposure match.
Measured on one R1, 5 times each, same scene and light:

| | Browser | Native |
|---|---|---|
| Home → live picture | 1.46 s | 0.83 s |
| Screen on → live picture, Camera open | 1.30 s | 0.85 s |
| CPU (% of one core, launcher + camera + display processes) | 759 | 427 |
| Viewfinder | 29.6 fps | 29.6 fps |
| New look drawn after the change | 40–50 ms to the screen | ~5 ms to the GPU |
| Photo captured / saved | ~0.16 s / ~0.65 s | ~0.13 s / ~0.5 s (in the background) |

| # | Look | English | Type | ↔ swipe | ↕ swipe | Random light leak |
|---|---|---|---|---|---|---|
| 1 | Calda 400 | Warm 400 | film | warmth | contrast |  |
| 2 | Diapositiva | Slide film | film | colour | contrast |  |
| 3 | Bianco e nero | Black & white | film | grain | contrast |  |
| 4 | Dolce vita | 1960s black & white, soft halo | film | halo | contrast |  |
| 5 | Scaduta | Expired film | film | light leak | contrast | yes |
| 6 | Istantanea | Instant (white frame) | film | warmth | exposure |  |
| 7 | Cinema notte | Night cinema | film | halation | contrast |  |
| 8 | Estate 90 | Summer '90 (disposable, orange date) | film | light leak | contrast | yes |
| 9 | Petrolio | Teal & orange | film | warmth | contrast |  |
| 10 | Seppia | Sepia print | film | grain | contrast |  |
| 11 | Cross | Cross-processed | film | colour | contrast |  |
| 12 | Notte 3200 | Pushed 3200 | film | grain | exposure |  |
| 13 | Giocattolo | Toy camera | film | light leak | vignette | yes |
| 14 | Pastello | Pastel | film | fade | exposure |  |
| 15 | Pixel | Pixel blocks | pixel/retro | pixel size | colours |  |
| 16 | Pixel B/N | 1-bit dither | pixel/retro | pixel size | threshold |  |
| 17 | Palmare | Handheld console (4 greens) | pixel/retro | pixel size | threshold |  |
| 18 | Tubo catodico | CRT | pixel/retro | scanlines | curvature |  |
| 19 | Videocassetta | VHS | pixel/retro | colour bleed | noise |  |
| 20 | Termica | Thermal | pixel/retro | threshold | contrast |  |
| 21 | Fosfori verdi | Green phosphor monitor | pixel/retro | scanlines | contrast |  |
| 22 | 4 colori | 4 colours (black, cyan, magenta, white) | pixel/retro | pixel size | threshold |  |
| 23 | Quadricromia | CMYK print: four inks, halftone dots | pixel/retro | misregistration | dot size (0 = none) |  |

## Hardware mapping

| R1 hardware | Android event | In the launcher |
|---|---|---|
| Scroll wheel | `KEYCODE_DPAD_UP` / `DOWN` | `r1.on('wheel', e => e.dir)`; moves the selection; in the Camera it changes film |
| Side button, single press | remapped to `F12` (see `button-remap.sh`) | app action (the Camera shoots; in menus and Settings it chooses, right away); elsewhere it opens the Camera after a 300 ms wait for a double press |
| Side button, double press | | sleep (screen off) |
| Side button, hold | | our power menu (a very long hold falls back to Android's own) |
| Rotating camera | two camera devices | the Camera's flip button (bottom right) switches between them |
| Touch screen 480×640 | | normal web events |
| Accelerometer / gyroscope | sensors | `r1.motion(true); r1.on('motion', …)` |

Android keeps `KEYCODE_POWER` to itself, so `button-remap.sh` installs keylayout files that map the
side button to `F12` **with the WAKE flag** (it still wakes the screen), and an accessibility service
(`ButtonService`) receives it in every app.

## Setup guide

You need a Mac or Linux PC with `adb` / `fastboot` (Android platform tools), a USB-C cable and
about an hour. Everything below happens on **your own device, at your own risk**.

### 1. Unlock the bootloader (official route)

Rabbit offers an official bootloader unlock for the R1 (see their support article about unlocking
the bootloader) using the official web Flash Tool at <https://rabbit-hmi-oss.github.io/flashing/>.
Follow their instructions to put the device in fastboot, then:

```bash
fastboot flashing unlock      # confirm on the device; this wipes it
fastboot getvar unlocked      # → unlocked: yes
```

Download the official rabbitOS firmware zip from
<https://github.com/rabbit-hmi-oss/firmware/releases>: you need its `vbmeta*.img` now, and the
whole zip if you ever go back to rabbitOS.

### 2. Flash the LineageOS 21 GSI

This project was built on Andy Yan's **LineageOS 21 GSI**, `arm64_bgN` variant
(<https://sourceforge.net/projects/andyyan-gsi/>, folder `lineage-21-pre-qpr2-td`).

```bash
# in the bootloader, from the unpacked rabbitOS firmware folder:
for p in vbmeta vbmeta_system vbmeta_vendor; do
  fastboot --disable-verity --disable-verification flash ${p}_a $p.img
done
fastboot reboot fastboot                        # userspace fastboot (fastbootd)
for c in system_a-cow vendor_a-cow product_a-cow; do fastboot delete-logical-partition $c; done
fastboot flash system_a lineage-21.0-<date>-UNOFFICIAL-arm64_bgN-signed.img
fastboot reboot bootloader
# flash the three vbmeta images again as above, then:
fastboot -w                                      # wipe data
fastboot reboot
```

The first boot takes a few minutes. Enable **Developer options → USB debugging** and set a density
that fits the 2.88" screen:

```bash
adb shell wm density 180
```

### 3. Install the launcher

Requirements: JDK 17 (`brew install openjdk@17`, or set `JAVA_HOME`) and the Android SDK.

```bash
git clone https://github.com/andreaperaltro/rabbit-r1-launcher.git
cd rabbit-r1-launcher
bash build-install.sh         # builds the release APK (signed with your debug key), installs it, makes it the home app
```

Grant the permissions it asks for (camera, microphone), then allow notification access:

```bash
adb shell cmd notification allow_listener dev.andrea.r1launcher/dev.andrea.r1launcher.NotifService
```

### 4. Kiosk mode

```bash
bash kiosk.sh on     # hides status bar icons and the gesture handle, disables the LineageOS home
                     # screen off after 3 min idle (stays on while plugged in), no ambient display, brightness control allowed
bash kiosk.sh off    # restores everything
```

The status bar flags reset at every reboot: run `kiosk.sh on` again (until then the launcher hides the bar itself).

### 5. Side button remap (optional, needs rooted debugging)

Enable **Developer options → Rooted debugging**, then:

```bash
bash button-remap.sh    # keylayouts in /data/system/devices/keylayout + accessibility service
bash button-revert.sh   # undo
```

Nothing is flashed: the change lives in `/data` and survives reboots.

### Gemini key (optional)

Create a free key at <https://aistudio.google.com/apikey>, then open **Gemini** (or Settings → Gemini) on the R1
and type it. Grant the microphone once: `adb shell pm grant dev.andrea.r1launcher android.permission.RECORD_AUDIO`.
The model can be changed there (default `gemini-flash-latest`; on 404/429 it falls back to other Flash models).

### 6. Connecting: USB cable

All scripts source `_adb.sh`, which uses the **USB cable**. You can pin a device with
`R1_SERIAL=…` or a `.r1_serial` file (git-ignored). If adb says "device not found":
`adb kill-server; adb start-server`, and check the cable carries data (some only charge).

**Updating without the cable: Settings → Rete → Aggiorna via Wi-Fi.** On this GSI adb asks for no
authorization (`ro.adb.secure=0`), so with wireless debugging on, anyone on the same Wi-Fi can get a
root-capable shell. That's why the launcher turns it on only for **15 minutes** and only on the network
you marked as home, and turns it off by itself when the time ends, when the Wi-Fi changes or drops, at
every restart, or with **Spegni ora** (if it is turned on from Android's settings, the launcher turns it
off). Then on the Mac `./wifi-update.sh [app ...]` finds the R1 on the network (mDNS), installs the latest
build (and the mini-apps named), and disconnects. The other scripts also fall back to Wi-Fi while the
window is open (`R1_WIFI=0` = cable only). The first install of this feature needs the cable, and the
permission granted by `kiosk.sh`. Don't make wireless debugging persistent.

### Going back

- Remove the launcher: `adb uninstall dev.andrea.r1launcher` and `adb shell wm density reset`.
- Stock rabbitOS: flash the official firmware with Rabbit's web Flash Tool.

## Building a mini-app

```bash
bash new-app.sh clock "Clock" "⏰"   # copies apps/hello to apps/clock
# edit apps/clock/index.html
bash push-app.sh clock               # copies it to the R1 and opens it (no APK rebuild)
bash dev.sh clock                    # live mode: serve it from your computer
```

`manifest.json`:

```json
{ "name": "Clock", "icon": "⏰", "description": "shown under the name", "pixel": "clock", "order": 10 }
```

`pixel` is the name of an icon in `assets/ui/icons/` used in the menu; `"kind": "setting"` lists
the app inside Settings instead of the main menu.

Include the bridge and the shared style:

```html
<link rel="stylesheet" href="https://appassets.androidplatform.net/assets/ui/ui.css">
<script src="https://appassets.androidplatform.net/assets/r1.js"></script>
```

Design rules: the screen is 480×640 and 1 CSS px is one screen pixel; keep text at the font's
native sizes (multiples of 8 px for Press Start 2P) so it stays crisp.

### `window.r1` API

| Area | API |
|---|---|
| Events | `r1.on(type, fn)` / `r1.off(type, fn)`; types: `wheel` `{dir}`, `button` `{type: down \| up \| press \| longpress \| cancel}`, `motion`, `turn` `{deg}`, `shake`, `gravity` `{x, y, z}`, `back`, `notification`, `notification-removed`, `gmail-status` |
| Navigation | `r1.home()`, `r1.open(appId)`, `r1.apps()`, `r1.openDev()` |
| Device | `r1.info()`, `r1.battery()`, `r1.online()`, `r1.vibrate(ms)`, `r1.motion(on)`, `r1.gestures(on)` (`turn` and `shake`), `r1.gravity(on)` (which way is down); all off again when the page changes or the screen turns off |
| Volume | `r1.volume(stream)`, `r1.setVolume(stream, level)` |
| Speech | `r1.speak(text, lang)` |
| Notifications | `r1.notifications()`, `r1.notificationAccess()`, `r1.dismissNotification(key)`, `r1.dismissAllNotifications()`, `r1.appName(pkg)`, `r1.appColor(pkg)` |
| Gmail | `r1.gmailStatus()`, `r1.gmailSetup(email, appPassword)`, `r1.gmailForget()` |
| Photos | `r1.savePhoto(…)`, `r1.savePhotoAsync(…)` → Promise, `r1.photos(folder)`, `r1.deletePhoto(folder, name)`, `r1.sharePhoto(folder, name)`, `r1.shareTargets()`, `r1.sharePhotoTo(folder, name, pkg, cls)` |
| Wi-Fi share | `r1.startPhotoServer(folder)` → URL + QR, `r1.stopPhotoServer()`, `r1.photoServerState()` |
| Settings | `r1.openWifiSettings()`, `r1.openSettings()`, `r1.buttonServiceActive()`, `r1.openAccessibilitySettings()`, `r1.freeSpace()`, `r1.storageInfo()`, `r1.clearCache()` → Promise, `r1.wifiUpdateStatus()` |
| Page controls | `r1.captureButton(on)` (side button to the page), `r1.captureBack(on)` (back / edge swipe to the page, e.g. to close a menu) |
| Camera / mic | standard `navigator.mediaDevices.getUserMedia()` |

See `app/src/main/assets/r1.js` for exact signatures. In a desktop browser `r1` is simulated from
the keyboard (↑/↓ = wheel, space = button).

Demo data for screenshots:

```bash
adb shell am start -n dev.andrea.r1launcher/.MainActivity -a dev.andrea.r1launcher.DEMO --ez on true   # false to turn off
```

## Project layout

```
app/src/main/java/…/MainActivity.kt   WebView, bridge, menu, power menu, back gesture
app/src/main/java/…/NativeCam.kt       native Camera engine (Camera2 → OpenGL, photos)
app/src/main/java/…/SideButton.kt      press / double / hold logic
app/src/main/java/…/ButtonService.kt   accessibility service (side button everywhere, power actions)
app/src/main/java/…/NotifService.kt    notification listener (+ demo mode)
app/src/main/java/…/GmailWatcher.kt    Gmail over IMAP
app/src/main/java/…/PhotoServer.kt     Wi-Fi photo page (http + https with a local CA)
app/src/main/assets/                   home, r1.js, ui.css, fonts, icons, phone web gallery
apps/                                  mini-apps (camera, rullino, notifiche, impostazioni, gmail, hello)
*.sh                                   build, push, kiosk, button remap, live dev
```

## Known limitations

- **Play Integrity** fails with an unlocked bootloader: some apps (banking, the Claude app login…) won't work.
- **Kiosk flags reset after a reboot**: run `kiosk.sh on` again. Until then the launcher hides the status
  bar itself (`kiosk.sh` writes the boot it ran in; the launcher compares it with Android's boot count). Hidden,
  it slides in for a moment on a swipe from the bottom edge, and Android shows it for a few seconds when a page
  starts using the location (privacy indicator).
- **Power off / restart** open Android's own power dialog and tap it through the accessibility
  service (normal apps can't shut the device down). If the labels differ on your build, the dialog stays open.
- Android's privacy indicator (green dot while the camera is on) can't be hidden.
- A real kiosk / device-owner mode isn't available on this GSI.
- Built and tested on one R1 with one GSI build; other builds may need changes.

## Location

The GPS works on this GSI (indoors it found a fix in a few seconds). The launcher turns it on only while a
page needs it, the Bussola and the Camera, and stops it when the page closes or the screen turns off: no
location use in the background. The weather uses a one-off, low-power reading instead.

The Bussola gets its direction from the path you walk (about 20 m in a straight line, best outdoors:
indoors the GPS error is often as large as the steps you take) and holds it with the gyroscope.

**Privacy: the position in photos is on by default.** Photos taken with the Camera save where they were taken
(GPS latitude, longitude and altitude in the EXIF, only from a fix less than 2 minutes old). Photos you share
from the R1 (Wi-Fi gallery, save to iPhone Photos) keep that position. Turn it off in
**Settings → Posizione nelle foto**.

## Risks

Unlocking the bootloader and flashing a GSI **voids your warranty**, wipes your data, and a wrong
step can **brick** the device. rabbitOS features don't work while LineageOS is installed.
Everything here is provided as is, without warranty, **at your own risk**.
Not affiliated with Rabbit Inc.; "Rabbit" and "r1" are their trademarks. No rabbitOS or LineageOS
image is included in this repository.

## Credits

- **Andy Yan** for the LineageOS GSI builds, and the LineageOS project.
- The Rabbit R1 community, whose experiments showed what the device can do.
- **Press Start 2P** (CodeMan38) and **VT323** (Peter Hull), SIL Open Font License 1.1.
- **Pixel Icon Library** by HackerNoon, CC BY 4.0.
- Built by Andrea Perato with Claude (Anthropic) for research, code and Figma-to-code.

## License

Code: [MIT](LICENSE). Fonts and icons keep their own licenses: see [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).
