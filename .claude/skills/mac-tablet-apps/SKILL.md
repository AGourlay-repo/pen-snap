---
name: mac-tablet-apps
description: How Andrew's Mac and Lenovo Tab 11 (Android) apps are built, connected and shipped. Use when building or changing any app that runs on his tablet or Mac (Pen Snap, PinShot, Jotlist, new app ideas), when connecting the tablet and Mac (sending images, files or messages between them), when building, signing or shipping an Android APK, or when he asks how to install an app on his tablet. Covers the no-setup Wi-Fi link, tablet notifications, the in-app Updater, signing keys, Play Protect and cloud vs local limits.
---

# Mac and tablet apps

Andrew builds small personal apps for two devices:

- **Mac** (Apple Silicon, macOS 27). Menu bar app **PinShot** lives in `~/Documents/AGENTS/APPS/PinShot` (one `main.swift`, built with `build.sh` into `~/Applications/PinShot.app`). Not a git repo.
- **Lenovo Tab 11** (Android). **Pen Snap** is the reference app: repo `AGourlay-repo/pen-snap` (public), local clone `~/Documents/AGENTS/APPS/pen-snap`. Native Kotlin, no libraries.

Both are on the same home network: the Mac by cable, the tablet by Wi-Fi.

## How to work with Andrew on these

- **Zero setup for him.** No accounts, keys, codes, pairing or cloud backends unless he asks. He rejected a Supabase design for Pen Snap because of setup. Do the setup yourself.
- When he has to act on the tablet, give short numbered steps with the exact button names. Check what he actually has before assuming (Pen Snap was never installed when we assumed it was).
- Don't explain options he didn't ask about. Recommend one way and do it.

## The Mac <-> tablet link (no setup)

Devices find each other with Bonjour on the local network. Copy this pattern for any new app.

- **Service types:** Mac advertises `_pensnap-mac._tcp`, tablet advertises `_pensnap-tab._tcp`. A new app either reuses these (to send to PinShot / Pen Snap) or uses its own `_<app>-mac._tcp` / `_<app>-tab._tcp`. The label before `._tcp` is 15 characters max.
- **Wire format (both ways):** `PSNP` + 8-byte big-endian length + bytes. The receiver answers `OK` after reading everything. One connection per item.
- **Android side:** `pen-snap/app/src/main/java/com/andrew/pensnap/WifiLink.kt`. A `ServerSocket(0)` plus `NsdManager.registerService` to receive, and `discoverServices` + `resolveService` to find the Mac. Runs inside the foreground service (`BubbleService`), so it only works while that service is on. Tell Andrew that.
- **Mac side:** `TabletLink` in PinShot's `main.swift` (Network.framework `NWListener` with a Bonjour service, and `NWBrowser` to find the tablet). Info.plist needs `NSLocalNetworkUsageDescription` and `NSBonjourServices` listing both types (see PinShot `build.sh`). macOS may ask once to allow local network access: tell him to click Allow.
- **PinShot takes images from anywhere:** `open -a PinShot file.png` pins it. Its menu has "Send to Tablet" (hotkey ⌃⌥⌘T: clipboard image, else the newest screenshot), and each pin has a 📲 button. It logs sends and receives to `~/Library/Logs/PinShot.log`. Read that first when "it didn't arrive".

### Tablet notifications are unreliable

On Andrew's tablet, notifications from Pen Snap didn't appear even with Do Not Disturb off. So when something arrives from the Mac, **open the screen directly** and post the notification only as a backup. Android allows a background activity start because the app holds "display over other apps" (`SYSTEM_ALERT_WINDOW`). Without that permission, a notification is the only option, so warn him.

### Testing from the Mac

- A test client run from the shell (Swift or Python) can be blocked by macOS Local Network privacy when it talks to the tablet. It times out, but the same code works inside PinShot. Talking to localhost is fine, so fake the tablet on the Mac to test the protocol (advertise `_pensnap-tab._tcp`, read the frame, answer `OK`).
- `dns-sd -B` output is buffered when piped, so use a small Swift `NWBrowser` program to list what's on the network.
- The tablet is not on adb. Don't plan on adb or logcat. Use the Mac-side log and ask Andrew what the screen shows (he can send a screenshot).

## Building an APK (on the Mac)

Toolchain already installed:

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17; export PATH="$JAVA_HOME/bin:$PATH"
cd <repo> && gradle assembleRelease
```

- Android SDK: `~/Library/Android/sdk` (platform 35, build-tools 35/34, licenses accepted). Gradle via Homebrew.
- `local.properties` (git-ignored) needs `sdk.dir=/Users/andrew/Library/Android/sdk` and the store password.
- Check the result: `~/Library/Android/sdk/build-tools/35.0.0/apksigner verify --print-certs <apk>`.

## Signing (most important)

Every update must be signed with the same key, or Android refuses it with "App not installed". Pen Snap's first key was lost because it was made in a temporary cloud workspace.

- **The key:** `~/Documents/AGENTS/APPS/pen-snap-signing/pensnap.keystore` (alias `pensnap`), with a copy in the pen-snap repo folder (git-ignored). The password is in the macOS Keychain as "Pen Snap signing key": `security find-generic-password -s "Pen Snap signing key" -w`.
- **New apps reuse this same key** (copy the keystore into the new repo folder, git-ignore `*.keystore` and `local.properties`), so there is only one key to keep safe.
- Never commit a keystore or password. Most of these repos are public, and the APKs in them are public too, so never bake secrets into an app.
- **Never make a new key in a cloud session.** It disappears when the session ends.

## Shipping: the in-app Updater

Pen Snap checks `https://raw.githubusercontent.com/AGourlay-repo/pen-snap/main/dist/update.json` (`Updater.kt`). Copy `Updater.kt` and `InstallReceiver` (in the same file, plus the manifest receiver and `REQUEST_INSTALL_PACKAGES`) into new apps.

To ship an update:
1. Bump `versionCode` / `versionName` in `app/build.gradle.kts`.
2. Build, then copy the APK to `dist/<App>-v<code>.apk` (remove the old one).
3. Update `dist/update.json` (versionCode, name, apk URL).
4. Commit and push to `main`.
5. On the tablet: open the app, tap **Install update**.

## Installing on the tablet (steps to give Andrew)

**First install:** send the raw GitHub link to the APK (or the file itself with SendUserFile) and give him these steps:
1. Open the link in Chrome on the tablet, or tap the file. Tap it in Downloads, then **Install**.
2. If Android asks, switch on **Allow from this source** for Chrome, go back, and tap Install.
3. Google Play Protect will say **"Harmful app blocked"**. This is expected: apps that can see the screen or draw over other apps get flagged. Tap **More details**, then **Install anyway**, then enter the tablet password.
4. When asked "Send app for a security check?", tap **Send this time**. ("Don't send" failed once.)
5. Open the app and follow its setup screens.

**If the button says "Update" on a first install, or it fails with "App not installed":** an old copy signed with another key is on the tablet. Have him go to **Settings → Apps → <app> → Uninstall**, then install again.

**After an update,** any foreground service stops (for Pen Snap: tap **Start pen bubble** again). Tell him.

## Cloud vs local sessions

These apps are used from the Claude project "Mac And Tablet Apps", whose cloud environment clones `pen-snap`. A cloud session **cannot**:
- sign an APK (the key is only on the Mac)
- reach the tablet or the Mac over Wi-Fi
- build or install PinShot

In cloud: write and push code on a branch, then ask Andrew to continue in a local session on the Mac (or start one) to build, sign and ship. Locally: do everything, including the push to `main` that ships the update.

This skill is kept in Andrew's vault (`Skills/mac-tablet-apps/SKILL.md`, the source of truth) and copied into `pen-snap/.claude/skills/mac-tablet-apps/` so cloud sessions get it. Update both when it changes.
