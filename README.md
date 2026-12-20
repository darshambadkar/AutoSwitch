# AutoSwitch

<p>
  <img src="docs/preview-home.png" width="300" alt="Home screen">
  <img src="docs/preview-actions.png" width="300" alt="Switch settings">
</p>

Switches mobile data, Bluetooth, Wi-Fi and Battery Saver when you leave your Wi-Fi (or a place),
and switches them back when you reconnect to your Wi-Fi. Uses Shizuku for the switching.

## Install and set up
1. Install `AutoSwitch.apk` (allow installs from your file manager or browser if asked).
2. Make sure Shizuku is running, open AutoSwitch and work through the **Finish setting up** card:
   Shizuku access, location ("Allow all the time"), Location on, battery use "Unrestricted".
3. Add your Wi-Fi network(s), check the "When I leave" / "When I'm back" switches, and turn AutoSwitch on.
4. Use the **Test** buttons to check that Shizuku can flip each switch on your phone.

## Defaults
- Leave Wi-Fi or the place: mobile data **on**.
- Back on your Wi-Fi: mobile data **off**, Bluetooth **off**.

## Sleep time
Optional nightly window (default 11:00 PM to 7:00 AM). At bedtime it switches what you choose
(default: mobile data off, Bluetooth off, Battery Saver on), then unregisters everything: no watcher,
no geofence, no Wi-Fi wake-ups. One alarm at the end of sleep time switches what you choose
(default: Battery Saver off), checks where you are and applies your home or away switches.

## Battery
- Away: nothing runs. Android wakes the app only when a Wi-Fi network connects.
- Home: an idle watcher (no timers, no polling) waits for the Wi-Fi to drop.
- Place (optional): a Play services geofence with a 5-minute delivery window, active only while you're home.
- Sleep time (optional): nothing runs or is registered, apart from one alarm at each end.

## Notes
- Shizuku must be running for switches to work. On non-rooted phones it has to be restarted after a reboot.
- Don't "Force stop" AutoSwitch: that cancels its Wi-Fi wake-up until you open it again.
- To build: `./gradlew assembleRelease` (output in `app/build/outputs/apk/release/`).
  The signing key (`app/autoswitch.keystore`) is not in git. Without it, builds are signed with the
  debug key, and Android won't install them over a copy signed with the release key (uninstall first).
