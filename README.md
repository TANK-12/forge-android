# Forge for Android

A small Android app for Forge, the desktop tool hub. One WebView.

**0.33 — Smaller updates**

- Open **Settings → Check for updates**. Builds up to 0.32 need one
  full upgrade to get this updater. Leave Forge installed.
- **Small update** shows the download size. Forge reuses files from your
  installed copy and checks the resulting app before Android asks you to
  install. Checking a current build downloads only the release details.
- Tap **Resume** after an interruption. If you cancel the Android prompt,
  **Install saved update** uses the checked copy while it remains in the
  device cache. A missing or damaged patch gives you a separate **Full
  download** button with its size. You can check again before choosing.
- Your pairings and saved wallpapers stay in place. Refreshing a GitHub
  collection can now skip an unchanged archive when its files remain intact.

**0.32 — Wallpaper downloads**

- Open **Wallpapers → Packs** to see the space needed for missing files.
  **Download all** gets every size in the catalogue and skips pictures
  already saved and verified. Repositories you add separately stay separate.
- Switch apps while packs download. Forge saves each completed picture,
  retries a dropped connection and shows the queue when you come back.
  If the phone stops Forge, reopen Wallpapers to resume pending packs.
- Cancel one pack or the whole queue to keep what finished. **Resume**
  continues a partial pack. **Retry** gets just the failed packs.
  **Remove** asks before deleting pictures from that pack.

**0.31 — Quick launch and three more offline apps**

- Pin an app with its star in **Apps**. Home puts Quick launch near the top
  by default and keeps any layout you set in Studio. **Pinned** shows your
  favourites. Press Enter to open a single search result.
- **Settings → Text size** offers four sizes for menus and app cards. The
  optional recent apps row stays on this device. Turning it off clears it.
- The 26 local apps now include **Convert images** (rotate, resize and save
  a copy), **Pixel art** (draw, fill, undo and export a PNG) and **Typing**
  (words and code with separate best speeds). These three need no computer.
- **Connect** rechecks saved PCs on resume and network changes. Try **Retry**
  on one PC or **Refresh** for all. On a supported, updated PC, sign in once
  as owner after verifying its check code to trust this phone. Open **Your
  network** to manage trusted phones. Limited pairings keep their permissions.
- To update, open **Settings → Check for updates**, then install the signed
  update over your current copy. Keep the app installed to retain local data.

**0.28 — Forge Link (no Tailscale needed) & clean device names:** Forge now
 includes its own end-to-end encrypted peer-to-peer connection layer (**Forge
 Link**): direct on Wi-Fi, NAT hole-punched UDP away from home (designed for
 low-latency 1080p60+ Steam game streaming and remote control), with an
 encrypted control-relay fallback for hub access and over-the-air updates. Keys
 are generated on each device at pairing and never leave your devices. Tailscale
 is now optional and off by default. Hard-coded computer names were removed; the
 app shows the name you give each PC at pairing (or "Your PC").

**0.25 — Remote Play:** Home has a private PC game library. Pair or sign in to
 your PC with Forge Link, install Artemis, then tap Connect Artemis once. Tap OK
 on Artemis's prefilled PC screen, then return to Forge and tap Refresh to finish
 granting play/controller access; later a game opens with one tap. To reconnect,
 remove the PC entry in Artemis first (your games stay on your PC). Choose
 **Native** in Artemis Video resolution once so your PC's virtual display fits
 your screen. Pair a controller to your Android device before playing. Your PC
 needs an active signed-in desktop session to stream.

Artemis is installed separately from its official releases; no client code is
embedded in Forge. This keeps its decoder/controller support and licence
separate. Streaming credentials stay on your computer and never ship in this
APK. Setup and verification: `../WIP.md`.

**0.23 — Forge for Android 2:** redesigned for
both tablets (multi-pane bento Home, side-by-side Studio, split Settings and
left rail) and phones (one-hand bottom dock, category filters and compact
cards), while keeping all 19 existing offline app origins, owner login with
certificate check code, paired computers, live/still wallpapers, updates and
Petal intact:

- **Hardware & battery auto-detect (`HardwareProfile`):** probes screen size,
  density and max refresh rate, memory and low-RAM status, CPU cores/ABI/max
  clock, OpenGL ES/Vulkan/WebGL 2, sensors (accelerometer, gyroscope, light,
  foldable hinge) and audio capture (`Visualizer` output session vs microphone),
  and listens event-driven while open for battery level, charging, Battery Saver
  and thermal state (zero background polling). Automatically scales or pauses
  blur and particles on lighter GPUs or low unplugged battery (`<= 15%` switches
  to zero-FPS OLED black).
- **Studio — Widget Maker & App Customisation (`#studio`):** build and save
  named custom home-screen widgets across `Forge custom (compact)`, `Forge
  custom (card)` and `Forge custom (board)` with side-by-side or stacked blocks
  (Now playing, Next up, Queue, Forge jobs, Clock & date, Hardware & battery,
  Quick launch shortcuts, Custom note), theme/OLED/custom colours, panel
  opacity, corner roundness and text scale, plus a `✎` button on placed widgets
  to re-edit in Studio. Also adds Task 1591's preset widgets (`Forge queue`,
  `Forge media`, `Forge next up`, `Forge quick launch`) and full app
  customisation (graphics/saver policy, glass/solid/OLED surfaces, font size,
  spacing, corners, rail/dock, app grid columns/list and Home section order).
- **Media, Music, YouTube & Desk Deck (`23` bundled apps):** bundles the full
  `Media` suite offline (`media.offline.forge` — local audio/video/audiobook
  file import, starter ambient WAVs, playlists, bookmarks, Apple podcasts + RSS,
  LibriVox audiobooks, live radio, YouTube, Crunchyroll browser/app handoff and
  computer download list), plus dedicated touch-native `Music` (player, queue,
  playlists, 5-band EQ, sleep timer, LRC lyrics), `YouTube` (privacy-enhanced
  `youtube-nocookie` theatre, watch queue, channel RSS feeds) and `Desk Deck`
  (minute-aligned clock, OLED pixel-shift stand, media keys, focus timer and
  checklist), all feeding Home and home-screen widgets on playback/queue events.

**0.22:** owner sign-in now verifies the computer's certificate before sending
the username or password (matching the 16-character check code shown on the
computer in Devices, Phones or Relay Settings, matching an already-trusted
pinned certificate, or verifying a system-trusted HTTPS certificate for a
`.ts.net` address; otherwise it stops with a clear message and sends nothing).
Paired mode and existing paired devices are unchanged.

**0.19:** calmer visualiser audio sensitivity (linear RMS auto-gain with soft
headroom so loud music does not peg the bars or waveform), a new Sensitivity
control in Visualiser Settings (Gentle to High chips plus a 30%–200% slider,
shared with the live wallpaper), and balanced Chrome (liquid), Field, Orb,
Warp, Night city, Northern lights, Flight and Forge orbit looks so they stay
framed and avoid white clipping.

**0.18:** a separate Pause button in both music widgets and the visualiser.
The original play/pause toggle stays for players that support only toggling.
Pause sends a direct command without guessing whether the player is local or
casting. The tablet's original button fault has not been reproduced on the
emulator; physical tablet confirmation remains pending.

**0.17:** Forge's wallpaper, particles and clock across a touch-friendly Home,
Apps, Wallpaper, Computers and Settings shell. Search all 19 bundled tools
and pin favourites to Home. Tablet rail, phone dock, and the same saved app
data and computer pairings.

Wallpaper offers a real animated preview **inside Forge**, separate from
applying it to Android. Wallpaper check shows this device's model/API,
possible system pickers, wallpaper policy, Android's selected service and
particle/battery settings. Try another Android screen explicitly retries a
fallback. A missing system picker remains a system limitation: a normal app
cannot silently install a privileged live-wallpaper picker. Still pictures
are always labelled separately. Android 14 emulator application, changing
launcher frames and cancellation after process death were checked. Current details: ../WIP.md.

The app includes:

- **Pair with your computer** (home Wi-Fi): on the computer open Forge,
  Devices, Phones, switch on the phone link and choose Show a pairing code.
  Scan the app's picture with the phone's camera (a `forge-phone://pair`
  link), paste that link, or type the address, check code and pairing code.
  The app trusts the computer's own certificate only when it matches the
  check code, and sends nothing before that; it keeps only the computer's
  address, that certificate's fingerprint and the sign-in cookie the
  computer gives it (no password). Home-network addresses only. The start
  page then lists the apps the computer offers this phone. If the computer
  answers with another certificate, the app refuses it: forget the computer
  and pair again. Forget this computer also signs the phone out there.
- **Optional legacy Tailscale (.ts.net)** (folded away, off by default): if
  you already use Tailscale on your own devices, you can optionally enter a
  `.ts.net` address instead of using built-in Forge Link.
- **On this phone**: Forge apps bundled in the APK that run with no computer
  at all: Focus, Mind test and the local AI, plus MIDI Studio, Loops, Reps,
  Devotion, Bible, Prompts, Notes, Recall, Tokens and Line prints in 0.10.
  Their saves stay on the phone, separately from the computer. Local AI
  needs its model downloaded once; the other listed tools are bundled.
  Exported files offer a Download link, then Android asks where to save.
  MIDI uses the built-in synths; MIDI-file import/export, sampled instruments
  and Song to MIDI need the computer. Recall supports local pictures/sounds
  and CSV export; file imports and Anki packages need the computer.
- **Forge jobs widget** (0.5): a home-screen widget showing what a paired
  computer is working on: Relay tasks running, waiting and needing you, the
  last finished one, and a render or long job with its measured progress and
  time left. Tapping it opens that computer's Jobs page in the app; the arrows
  ask again, and with several computers a second key picks the next one. It
  asks when the app is open, on a tap, and otherwise at most every 30
  minutes, only on unmetered Wi-Fi with the battery not low. When the
  computer does not answer it says so in plain words and stops asking until
  the next tap or app open (no wake-ups). The computer must allow it: on
  the computer, Devices, Phones, tick "jobs" for this device. Same dark panel
  as the Forge Theme widgets, tinted with the computer's theme colours.
- **Visualiser** (0.6, folded in from Forge Visualiser): the big tile on the
  home page opens the player with all its looks and presets (Ice tunnel,
  Night city, Warp, Northern lights and the rest), drawn to the music the
  phone plays (it asks for the microphone permission once). Also a live
  wallpaper (Forge visualiser) and a home-screen widget.
- **Wallpaper and widgets** (0.6, folded in from Forge Theme): Forge's themes
  and particles as a live wallpaper, plus the clock, particles and music
  widgets. The theme picked there also colours the app's home page.
- **Updates over the air** (0.6): the About card shows the version and a
  Check for updates button; the app also looks by itself every 12 hours
  while it is open. It asks each paired computer, the owner's laptop and the
  latest release on this page's Releases. Forge checks signed metadata
  against its own installed certificate and downloads only on request.
  Android checks the signed APK and asks for installation approval. The
  first time, Android also asks once to allow installs from Forge.
- Links to other sites open in the phone's browser. Downloads from the
  computer go to the phone's Downloads folder.

Android 8.0 (API 26) or newer. No cleartext traffic, no backups of app data.

## Install

Download `forge.apk` from the [Releases](../../releases) page and open it.
Android asks once to allow installs from your browser.

From 0.6 on, later versions arrive inside the app (About, Check for
updates). 0.6 installs over 0.5 by opening its APK the usual way; the
separate Forge Visualiser and Forge Theme apps are no longer needed (set the
wallpaper and widgets again from Forge before removing them).

**Status (0.23):** Forge for Android 2 (adaptive tablet/phone shell, Studio
widget maker and app customiser, hardware/battery auto-detect, Task 1591
battery-light widgets, and offline Media, Music, YouTube and Desk Deck apps)
built, signed with the release key, and verified across unit/JVM tests,
headless Chrome and headless Android 14 emulator; live check on physical
phones/tablets remains unverified. Forge Settings -> Check for updates installs
over earlier versions with the same signing key. Existing user data, pairings
and preferences stay.

## Shipping a phone build

For whoever fixes something in the app (a Relay session included):

1. Raise `android:versionCode` (by one) and `android:versionName` in
   `phone/android/AndroidManifest.xml`. Phones are only offered a higher
   versionCode.
2. `phone/android/build.sh --publish "what changed, in plain words"`: builds
   and puts the APK where the computer's phone link hands it out
   (`phone/phone_updates.py`, folder `~/.local/share/forge/phone/updates`,
   `GET /hub/api/phone-app` for signed-in phones only). Paired phones at
   home see it at their next check.
3. For phones away from home: `phone/.venv/bin/python
   phone/android/publish.py v0.N "notes" --task TASK_NUMBER` makes a GitHub release with
   `forge.apk` and `forge-android.json` (the app reads the latest release's).
   Use the same release notes and tag matching the APK version. It checks
   the staged APK, signature and patch hashes first. `--dry-run` stops after
   the private text scan. Refresh both public sites as in
   `sites/web/README.md` after confirming the tagged files and latest feed.

Keep the local updates folder between releases. Publishing indexes the
compressed APK entries and generates gzip copy/literal patches for up to
three preceding builds. Only savings above 10% are advertised. The
`apk-index.json` history stays on the build machine. A missing index can be
rebuilt from the previous APK. The publisher signs the exact UTF-8 metadata
with the release key. It includes each base hash and version, patch hash
and size, target package, signer, version, size and SHA-256. The older
fields outside this signed text keep the first full upgrade available.

The app accepts each patch only for the matching installed APK. Patches
are published as `<sha256>.fdp` beside the full APK on both channels.
Both support range requests. An outdated hub without the signed fields
is skipped by new clients. Check the actual release APK before publishing
with `phone/tests/check_android_2212.py` and the phone test suite.

Always the same signing key (`~/.config/forge/android/release.jks`, kept
out of every repo): a build signed with another key is refused by the app
and by Android. A change to `phone/hub.py` still goes through the usual
Forge hand-in (`release/drop.py`).

## Lend the phone to the laptop's AI (`termux/`)

`termux/lend.sh` (run in Termux) lends the phone's CPU to a llama.cpp model
split with the laptop over a TLS pre-shared-key link. It needs Python 3.13 or
newer in Termux. See the comments at the top of the script.

## Local debugging on Linux

`fetch.sh` runs `lock_adb.sh` after installing platform-tools. Run
`phone/android/lock_adb.sh` once for an existing kit or after updating it
outside Forge. Both scripts use `FORGE_ANDROID` (default
`~/.local/share/forge/android`). Use the usual `sdk/platform-tools/adb` path
for the emulator, USB and the checks in `phone/tests`. The original executable
stays under `platform-tools/.forge-local/` with its discovery defaults intact.

The launcher disables wireless discovery and pins the server to localhost.
It refuses global `-a`, `-H` and `-L`. Device arguments such as
`shell am start -a` pass through. Settings apply when the server starts.
If another copy started it earlier, check its owner and stop that server by
PID when idle. Check `adb server-status` for `mdns_enabled: false` and
`ss -ltunp` for adb on `127.0.0.1:5037` with no adb UDP listener.

## Building

This source lives in the Forge tree (`phone/android`); `build.sh` builds the
APK there without Gradle (aapt2, javac, d8, zipalign, apksigner). The
Visualiser and Wallpaper and widgets come from `theme/` (`phone/theme` in the
Forge tree): the same Java, resources and assets the standalone Forge Theme
and Forge Visualiser apps are built from.
