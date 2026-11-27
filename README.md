# Pen Snap

Android app for Andrew's Lenovo Tab 11. A small floating pen bubble sits over any app.
Tap it: it grabs the screen, opens it for drawing (Pen, Highlight, Text, colors, sizes, Undo),
and **Copy** puts the image on the clipboard. Nothing is saved to the gallery; the image only
lives in the app's private cache so it can be pasted.

- Native Kotlin, no extra libraries. Android only (macOS already has screenshot tools).
- Uses overlay permission (bubble) and MediaProjection (screen capture, kept running in a foreground service).
- Once the pen touches the screen, finger/palm touches are ignored on the drawing (toolbar still works).
- Stylus eraser end or side button erases the mark under it.

Build: `gradle assembleRelease` with Android SDK 35 (local.properties `sdk.dir=...`).
Signed with `pensnap.keystore` so new versions install over old ones. The key was made on Andrew's Mac on
2026-11-27 (the original v2 key was lost). It lives in the repo folder (git-ignored), with a backup in
`~/Documents/AGENTS/APPS/pen-snap-signing/`. The password is in the macOS Keychain as "Pen Snap signing key" and in
`local.properties` as `pensnap.storePassword`. Keep the keystore.

## Updates
The app reads `https://raw.githubusercontent.com/AGourlay-repo/pen-snap/main/dist/update.json`.
To ship an update: bump `versionCode` in app/build.gradle.kts, build, copy the signed APK to
`dist/PenSnap-v<code>.apk`, update `dist/update.json` (versionCode, name, apk URL), and push to main.
The tablet then shows "Install update".
The signing keystore is NOT in the public repo (see above for where it lives); every update
must be signed with the same key or Android will refuse it.

## Mac sharing over Wi-Fi (v3)
Pen Snap and PinShot (the Mac menu bar app) find each other on the same Wi-Fi with Bonjour, no setup.
- **Tablet to Mac:** "Send to Mac" in the editor. The shot opens as a pin in PinShot.
- **Mac to tablet:** PinShot menu "Send to Tablet" or ⌃⌥⌘T sends the clipboard image, or the newest screenshot if
  the clipboard has none. Each pin also has a 📲 button. The shot opens straight away in the editor (a notification is the backup).
- Works only while the pen bubble is on (the bubble's service does the listening) and both are on the same network.
- Service types: Mac `_pensnap-mac._tcp`, tablet `_pensnap-tab._tcp`. Wire format both ways:
  `PSNP` + 8-byte big-endian length + image bytes; the receiver answers `OK`. Code: `WifiLink.kt`.
- Anyone on the same Wi-Fi could send an image to either side. Fine at home; don't leave the bubble on in public Wi-Fi.
