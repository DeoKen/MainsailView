# MainsailView

A minimal Android app that wraps [Mainsail](https://docs.mainsail.xyz/) for your printers
in a WebView that stays connected while you're in other apps.

- Any number of printers, each with a name and address. Add, edit, reorder and delete them in
  Settings ⚙ (long-press a printer tab to get there). They show as tabs; one is loaded at a time.
  Drag a printer by its handle to reorder. **Test connection** checks an address before you save it.
- A dot on each tab shows what that printer is doing: blue printing, orange paused, green idle,
  red Klipper stopped, hollow grey offline. No dot: not known (e.g. Moonraker wants a login).
- **UI scale** (separate for a foldable's main and cover screens, told apart by whether the window spans the fold) changes the page width Mainsail sees, so you can choose its mobile, tablet, desktop
  or widescreen layout (and the dashboard you set up for it). It is a percentage of whichever screen
  is in use, so a foldable's cover and main screens each adapt; Settings shows the resulting layout.
  Split-screen and pop-up windows use the main screen's scale.
- Back / forward / reload buttons, pinch-to-zoom and double-tap-and-drag zoom. The toolbar can sit at the top or bottom.
- A foreground service (with its notification) keeps the app alive in the background, and
  Mainsail's printer connection is held by the app itself (not the page), so it keeps
  answering the printer even while the phone has the page frozen. After a long absence (roughly
  20 minutes) the page refreshes its data over a new connection when you return.
- Webcams pause in the background: Mainsail stops MJPEG itself, and the app closes WebRTC
  streams and makes Mainsail reconnect them when you come back.
- A webcam shown in an embedded player (Mainsail's "Iframe" service, e.g. camera-streamer's
  `/webcam/webrtc` page, which connects only once) is reloaded when it has shown no picture for
  8 s, then again after 10, 20 and 40 s and every 60 s while it stays dead (only while the app is
  on screen). Each reload is noted in the connection log.
- After a configurable time in the background (default 10 min, 0 = never) the app closes
  itself, unless the open printer is still printing or paused (can be turned off) or a download
  is running. The notification's **Close** button, or swiping it out of recents, closes it right away.
- Uploads use the system file picker (any file type, so .gcode / .cfg / .conf all show).
- Downloads ask where to save each file.
- If Mainsail lost its printer connection (e.g. phone folded and locked), the app does what
  Mainsail's "Try again" button does, on return and every 10 s after, until it reconnects;
  no page reload. Failed page loads are retried.
- Fullscreen works like Chrome: the webcam video's fullscreen button fills the screen (Back
  exits), and going to the home screen from there shrinks it into a picture-in-picture
  window. Closing that window keeps the app running in the background.
- Optional keep-screen-on while visible. Follows the system light/dark theme.

## Installing and updating

Download the APK from the [latest release](https://github.com/DeoKen/MainsailView/releases/latest)
on your phone and open it. It installs over an older version without losing settings.

The app looks for a new release at most twice a day. When there is one, it shows a notification
(and **Settings → Updates** says so); tap it to open the release page, then download and install the
APK the same way. The app can't install anything itself: an app that installs apps gets flagged by
Play Protect as possibly harmful. You can turn the check off under **Settings → Updates**.

## Making a release

Builds run only when started by hand: open the **Actions** tab, choose **Build APK** and press
**Run workflow**. It builds the APK, tests it on an emulator against the latest Mainsail
(`.github/smoke-test`), and publishes it as a release, which installed apps then pick up. Untick
**publish** to only build and test. The run number becomes the version (0.3.*run number*).

The APK is signed with the committed `app/debug.keystore`, so new builds install over
old ones without losing settings. That key is public, so don't reuse it for anything else, and
only install this app's APKs from its own releases.

## Requirements

Android 8.0 (API 26) or newer. Plain `http://` addresses are allowed.
