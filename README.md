# Pi Web for Android

[简体中文](README.zh-CN.md)

Opens [Pi Web](https://github.com/agegr/pi-web) at home from an Android phone, on any network. Scan a code once; no account, no VPN, no HTTPS setup.

**[Download the APK](https://github.com/agegr/pi-web-android/releases/latest/download/pi-web-android.apk)**

> **Early version.** The steps below need a Pi Web newer than 0.27.0 on the computer: the desktop app, or the npm package on macOS, Windows or Linux.

## Use

1. In Pi Web on the computer, open **Settings › Phone access** and turn it on. The code is under **Connect a phone**.
2. In this app, choose **Scan Code**.

The app connects, signs in and shows Pi Web. The pages come from the computer, so updating Pi Web there is usually enough. When the app itself has an update, the list of computers says so.

Scan another computer's code to add it. To switch, hold the app's icon, or go back from the page: each computer has a card with its page as last seen, kept on the phone only. There you open, remove and add computers. Each keeps its own sign-in, and the last three stay connected while the app is open, so switching back takes no time.

Android freezes apps in the background, so coming back can take a moment to reconnect. **Stay Connected and Get Notified**, below the computers and off at first, prevents that with a notification, and tells you when a session is done or waits for your answer (this needs a Pi Web newer than 0.26.1). Some phones also need the app allowed to run in the background in their own battery settings.

It needs Android 10 or later on a 64-bit ARM phone.

## How it works

- [EasyTier](https://github.com/EasyTier/EasyTier) runs inside the app and connects the phone directly to the computer, encrypted. It uses no VPN slot, so other VPN apps stay connected.
- Pi Web appears at `http://127.0.0.1:<port>` on the phone, in a WebView.
- The code holds the network's key, a login code that works once, and which computer it is. The app checks the computer's own key before it sends anything, so another device with the network's key cannot take its place. The password never leaves the computer.
- Each computer has a WebView profile of its own, since all of them are `127.0.0.1` here. An old WebView without profiles asks for the password after a switch.
- Once connected, the app asks the computer for its name, its nodes and EasyTier's settings, and uses new ones from the next connection on (this needs a Pi Web newer than 0.26.1). The computer learns the phone's name, for its list of connected phones.
- When the computer goes away, the app reconnects by itself, shows how far it has come, and says when it is back.
- EasyTier has [one change](scripts/easytier.patch): a new connection looks for the computer twice a second at first instead of every five seconds, and asks again after one second when a question got lost.

Some pairs of networks allow no direct connection. The traffic then goes through a server that relays it and cannot read it, which is slower.

## Build

```bash
scripts/build-native.sh   # EasyTier's library, once
./gradlew assembleRelease
```

The first needs [rustup](https://rustup.rs), `cargo install cargo-ndk`, `protoc`, and Android NDK 26.0.10792818 in `ANDROID_NDK_HOME`; the second JDK 17 or later and the Android SDK. [The workflow](.github/workflows/ci.yml) shows every step.

## Release

Once, on your own computer: `scripts/new-key.sh` makes the signing key and stores it in the repository's secrets. Back the file up with its password, since an update needs the same key.

Then, for each release, raise `versionCode` and `versionName` in `app/build.gradle.kts` and push a tag such as `v0.5.0`. The workflow signs the APK and publishes it.

## License

[MIT](LICENSE). EasyTier is under the [LGPL v3](app/src/main/assets/licenses/EasyTier-LICENSE.txt), see [the notice](app/src/main/assets/licenses/NOTICE.txt).
