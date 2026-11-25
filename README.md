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
Signed with `pensnap.keystore` (kept in Claude project files only; password goes in local.properties as `pensnap.storePassword`) so new versions install over old ones. Keep the keystore.

## Updates
The app reads `https://raw.githubusercontent.com/AGourlay-repo/pen-snap/main/dist/update.json`.
To ship an update: bump `versionCode` in app/build.gradle.kts, build, copy the signed APK to
`dist/PenSnap-v<code>.apk`, update `dist/update.json` (versionCode, name, apk URL), and push to main.
The tablet then shows "Install update".
The signing keystore is NOT in the public repo (it lives in the Claude project files); every update
must be signed with the same key or Android will refuse it.
