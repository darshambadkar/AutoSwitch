# AutoSwitch

<img src="fastlane/metadata/android/en-US/images/icon.png" width="96" align="right" alt="AutoSwitch icon">

AutoSwitch turns mobile data, Bluetooth, Wi-Fi, Battery Saver and Location on or off for you
when you leave your Wi-Fi, and switches them back when you get home. Between those moments it
sleeps, so it uses almost no battery.

**[Download the latest APK](https://github.com/darshambadkar/AutoSwitch/releases/latest)** ·
Android 8.0 or newer · Wireless debugging (Android 11+) or [Shizuku](https://shizuku.rikka.app/) ·
Package `com.darsh.autoswitch`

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
- **Connect a Bluetooth device when you leave (optional, Android 13+):** pick one of your paired
  devices, like your car or earbuds. AutoSwitch tries to connect it when you leave, 1 minute later
  and 2 minutes after that, then stops until you leave again. Coming home ends it too.
- **Wi-Fi switched off at home** doesn't count as leaving. If you set a place, leaving that place
  counts instead.
- **Sleep time (optional):** every night (11 PM to 7 AM by default) it switches what you choose,
  then stops completely until the morning.
- For every situation you pick **On**, **Off** or **Skip** for each switch.

## How to use

1. Download `AutoSwitch-vX.Y.Z.apk` from [Releases](https://github.com/darshambadkar/AutoSwitch/releases)
   and install it.
2. Open AutoSwitch and work through the **Finish setting up** card: **Set up Wireless
   debugging** or **Start Shizuku** (see below), location ("Allow all the time"), battery use "Unrestricted" and
   notifications.
3. Under **Your Wi-Fi networks**, add your home network(s).
4. Choose what happens in **When I leave**, **When I'm back on my Wi-Fi** and, if you want it,
   **Sleep time**. The **Test** buttons run a set of switches right away, so you can check they
   work on your phone.
5. Turn AutoSwitch on with the switch at the top.

Once Wireless debugging or Shizuku is set up, the other **Allow** buttons need no more steps: AutoSwitch
allows itself what you tapped.

**"Allow all the time" is missing?** Some installer apps keep that choice from the apps they install. Set up
Wireless debugging or Shizuku first, then tap **Allow** in AutoSwitch: it installs itself again the normal
way, keeps your settings and turns it on. Or install the APK again with your phone's own installer.

Don't force-stop AutoSwitch: that stops the Wi-Fi watcher until you open the app again.

## How it switches: Wireless debugging or Shizuku

Android doesn't let apps switch mobile data, Bluetooth or Wi-Fi. Apps with ADB (shell) rights can,
so AutoSwitch uses one of the two below. You choose which under **How it switches**.

If you choose Wireless debugging and it stops working, AutoSwitch uses Shizuku for the time being,
if that's running, and goes back to Wireless debugging by itself. The **Activity** list says when it
does. If neither works at that moment, the switching is done as soon as one of them is back.

**Wireless debugging (Android 11 and newer, no other app needed).** It works like Shizuku: AutoSwitch
pairs once with your phone's own Wireless debugging, uses it to start a small helper process with
ADB rights, then disconnects. The helper keeps running, even off Wi-Fi, until the phone restarts.

1. Connect to Wi-Fi. In AutoSwitch tap **Set up** (in **Finish setting up** or **How it switches**).
2. Follow the AutoSwitch notification. It moves on by itself as you go:
   - Turn on **Developer options**: Settings › About phone › tap **Build number** 7 times.
   - Turn on **Wireless debugging**. AutoSwitch opens its page for you (or Developer options, on
     phones that don't allow that). Tick **Always allow on this network**.
   - Tap **Pair device with pairing code**. Pull down the notification shade, tap **Enter code** on
     the AutoSwitch notification and type the 6 digits. (Or put Settings and AutoSwitch in split
     screen and type the code in AutoSwitch.)
3. AutoSwitch pairs, starts the helper and says **AutoSwitch is ready**.

After a restart:

- **Android 13 and newer:** AutoSwitch starts the helper again by itself the next time you're home
  on your Wi-Fi. It switches Wireless debugging on for a moment and off again.
- **Android 11 and 12:** Android doesn't let apps switch Wireless debugging on, so AutoSwitch
  reminds you once. Turn Wireless debugging on: AutoSwitch notices and starts the helper by itself.
  Then you can turn it off again.

If your phone stops the helper while you're home on your Wi-Fi, AutoSwitch notices straight away and
starts it again the same way.

**If your phone keeps stopping it** (some, such as OnePlus phones, can do that each time you unlock them), turn on
**Restart without Wi-Fi** under **How it switches**. It works like TCP mode in
[Shizuku+](https://github.com/thejaustin/ShizukuPlus): Android's debugging service also listens on a
second port, which stays open until the phone restarts. AutoSwitch signs in there with the key it was
paired with and starts the helper just before something needs switching, wherever you are. If your phone
stopped the helper, it stays off until then, so this costs hardly any extra battery.

Android can't limit that port to the phone itself, so other devices on the same Wi-Fi can find it. They
can't use it unless you accept a USB debugging request from them, so never accept one you didn't expect.
That's why it's off until you turn it on. Turning it off closes the port again.

It's also worth a look at **Default USB configuration** in Developer options. If it's set to anything
other than **No data transfer** (or **Charging only**), Android changes the USB mode at every unlock,
and that can restart the debugging service.

If the helper doesn't start, the **Activity** list says why. On **OPPO, realme and OnePlus**, turn on
**Disable permission monitoring** in Developer options first; on **Xiaomi and Vivo**, turn on **USB
debugging (Security settings)** if it's there. Without that, those phones stop AutoSwitch from restarting the helper by itself.

Like Shizuku, AutoSwitch keeps **USB debugging** on, so the helper isn't stopped when Wireless
debugging switches itself off as you leave your Wi-Fi. It also stops Android from forgetting the
pairing after 7 days. The helper only listens on the phone itself (127.0.0.1), only answers
AutoSwitch (every request is signed with a secret only AutoSwitch knows), and only runs the
switching commands AutoSwitch needs. While nothing is asked of it, it sleeps and uses no CPU.

**Shizuku.** Install [Shizuku](https://shizuku.rikka.app/guide/setup/), start it and tap **Allow** in
AutoSwitch. Without root, Shizuku has to be started again after each reboot. If your phone keeps
stopping it (some do that at every unlock), try [Shizuku+](https://github.com/thejaustin/ShizukuPlus).
With Shizuku chosen, the built-in helper is off.

## Permissions

| Permission | Why AutoSwitch needs it |
| --- | --- |
| Wireless debugging / Shizuku | Android doesn't let normal apps switch mobile data, Bluetooth or Wi-Fi. The built-in helper or Shizuku runs those commands (`svc data`, `svc bluetooth`, `svc wifi`, Battery Saver and Location) with ADB rights. |
| Internet | Only to reach Wireless debugging and the built-in helper on the phone itself (127.0.0.1). AutoSwitch never connects to the internet. |
| Write secure settings | AutoSwitch grants this to itself through Wireless debugging. It keeps USB debugging on, keeps the pairing from expiring, and on Android 13+ switches Wireless debugging on after a restart. |
| Location (precise) | Android only tells an app the name of the Wi-Fi you're on if it has location access. Also used for the optional place. |
| Location all the time | Reads the Wi-Fi name and watches your place while the app is closed. |
| Wi-Fi and network state | Notices when Wi-Fi connects, drops or is switched off. |
| Foreground service | The Wi-Fi watcher. It waits without timers, polling or scanning, and shows a hidden notification. |
| Notifications (optional) | Tells you what was switched, and shows the watcher's notification. |
| Run at startup | Starts the watcher and the sleep time alarms again after a reboot or an app update. |
| Prevent sleeping (wake lock) | Keeps the phone awake for the few seconds of the "leaving" countdown and the switching, then lets go. |
| Ignore battery optimisations | Asks for "Unrestricted" battery use so Android doesn't stop the watcher. |
| Exact alarms | One alarm at the start and one at the end of sleep time. |

AutoSwitch has no trackers, no ads and no analytics, and nothing it does leaves your phone. Your
settings and the activity log stay on your phone. The optional place uses Google Play services
geofencing.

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
