# AutoSwitch

<img src="fastlane/metadata/android/en-US/images/icon.png" width="96" align="right" alt="AutoSwitch icon">

AutoSwitch turns mobile data, Bluetooth, Wi-Fi, Battery Saver and Location on or off for you
when you leave your Wi-Fi, and switches them back when you get home. Between those moments it
sleeps, so it uses almost no battery.

**[Download the latest APK](https://github.com/darshambadkar/AutoSwitch/releases/latest)** ·
Android 8.0 or newer · Needs [Shizuku](https://shizuku.rikka.app/) (or Shizuku+) · Package `com.darsh.autoswitch`

## Screenshots

<p>
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/1.png" width="200" alt="Home screen with your Wi-Fi networks">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/2.png" width="200" alt="What to switch when you leave and when you're back">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/3.png" width="200" alt="Sleep time">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/4.png" width="200" alt="Activity log">
</p>

## What it does

- **When you leave:** you lose all of your Wi-Fi networks while Wi-Fi is on, for longer than a
  delay you choose (30 seconds by default). Default: mobile data **on**.
- **When you're back:** you connect to one of your networks again. Default: mobile data **off**,
  Bluetooth **off**.
- **Wi-Fi switched off at home** doesn't count as leaving. If you set a place, leaving that place
  counts instead.
- **Sleep time (optional):** every night (11 PM to 7 AM by default) it switches what you choose,
  then stops completely until the morning.
- For every situation you pick **On**, **Off** or **Skip** for each switch.

## How to use

1. Install [Shizuku](https://shizuku.rikka.app/guide/setup/) and start it. Without root, Shizuku has
   to be started again after each reboot. If it isn't running when something should switch, AutoSwitch
   does it as soon as Shizuku is back. If your phone keeps stopping Shizuku (some do that at every
   unlock), try [Shizuku+](https://github.com/thejaustin/ShizukuPlus).
2. Download `AutoSwitch-vX.Y.Z.apk` from [Releases](https://github.com/darshambadkar/AutoSwitch/releases)
   and install it.
3. Open AutoSwitch and work through the **Finish setting up** card: Shizuku access, location
   ("Allow all the time"), battery use "Unrestricted" and, if you like, notifications.
4. Under **Your Wi-Fi networks**, add your home network(s).
5. Choose what happens in **When I leave**, **When I'm back on my Wi-Fi** and, if you want it,
   **Sleep time**. The **Test** buttons run a set of switches right away, so you can check they
   work on your phone.
6. Turn AutoSwitch on with the switch at the top.

Don't force-stop AutoSwitch: that stops the Wi-Fi watcher until you open the app again.

## Permissions

| Permission | Why AutoSwitch needs it |
| --- | --- |
| Shizuku | Android doesn't let normal apps switch mobile data, Bluetooth or Wi-Fi. Shizuku runs those commands (`svc data`, `svc bluetooth`, `svc wifi`, Battery Saver and Location) with ADB rights. |
| Location (precise) | Android only tells an app the name of the Wi-Fi you're on if it has location access. Also used for the optional place. |
| Location all the time | Reads the Wi-Fi name and watches your place while the app is closed. |
| Wi-Fi and network state | Notices when Wi-Fi connects, drops or is switched off. |
| Foreground service | The Wi-Fi watcher. It waits without timers, polling or scanning, and shows a hidden notification. |
| Notifications (optional) | Tells you what was switched, and shows the watcher's notification. |
| Run at startup | Starts the watcher and the sleep time alarms again after a reboot or an app update. |
| Prevent sleeping (wake lock) | Keeps the phone awake for the few seconds of the "leaving" countdown and the switching, then lets go. |
| Ignore battery optimisations | Asks for "Unrestricted" battery use so Android doesn't stop the watcher. |
| Exact alarms | One alarm at the start and one at the end of sleep time. |

AutoSwitch has **no internet permission**, no trackers, no ads and no analytics. Your settings and
the activity log stay on your phone. The optional place uses Google Play services geofencing.

## Battery

- The watcher does nothing until Wi-Fi connects, drops or is switched off. It runs while AutoSwitch
  is on, except during sleep time.
- The place, if you set one, is only watched while you're home with Wi-Fi switched off.
- During sleep time nothing runs at all, apart from one alarm at each end.
- Android refuses to turn Battery Saver on while charging. If it's due then, AutoSwitch waits for you to
  unplug and turns it on. It only waits while the phone is on charger power, so that costs no battery.

## Building

```sh
./gradlew assembleRelease   # APK in app/build/outputs/apk/release/
```

To sign it, put your key's details in a `keystore.properties` file in the project root. Git ignores
this file, so it is never committed.

```properties
storeFile=app/autoswitch.keystore
storePassword=...
keyAlias=autoswitch
keyPassword=...
```

Without it, the release APK is left unsigned.

## Releasing

Raise `versionCode` and `versionName` in `app/build.gradle.kts`, add a changelog to
`fastlane/metadata/android/en-US/changelogs/<versionCode>.txt`, then push a tag that matches the
version, for example `v1.0.1`. GitHub Actions builds the signed APK and publishes it to the release
as `AutoSwitch-v1.0.1.apk`.

The workflow needs four repository secrets (Settings → Secrets and variables → Actions):
`KEYSTORE_BASE64` (the keystore file in base64), `KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD`.

## License

[MIT](LICENSE)
