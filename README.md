# AutoSwitch

<p>
  <img src="docs/preview-home.png" width="300" alt="Home screen">
  <img src="docs/preview-actions.png" width="300" alt="Switch settings">
</p>

Switches mobile data, Bluetooth, Wi-Fi, Battery Saver and Location when you leave your Wi-Fi,
and switches them back when you reconnect to your Wi-Fi. Uses Shizuku for the switching.

- **Leaving:** losing all of your networks while Wi-Fi is on (after a short delay).
- **Wi-Fi switched off at home:** not leaving. If you've set a place, leaving that place counts
  instead; AutoSwitch turns Location on for this if needed.
- **Coming back:** reconnecting to one of your networks. Never by location.
- **Location switch:** "Off" isn't allowed at bedtime or when you're back home.

Package name: `com.darsh.autoswitch`

## Install and set up
1. Install `AutoSwitch.apk` (allow installs from your file manager or browser if asked).
2. Make sure Shizuku is running, open AutoSwitch and work through the **Finish setting up** card:
   Shizuku access, location ("Allow all the time"), Location on, battery use "Unrestricted".
3. Add your Wi-Fi network(s), check the "When I leave" / "When I'm back" switches, and turn AutoSwitch on.
   Wi-Fi names are read through Shizuku when Android hides them (for example with Location off).
4. Use the **Test** buttons to check that Shizuku can flip each switch on your phone.

## Defaults
- Leave Wi-Fi or the place: mobile data **on**.
- Back on your Wi-Fi: mobile data **off**, Bluetooth **off**.

## Sleep time
Optional nightly window (default 11:00 PM to 7:00 AM). At bedtime it switches what you choose
(default: mobile data off, Bluetooth off, Battery Saver on), then unregisters everything: no watcher,
no geofence, no Wi-Fi wake-ups. One alarm at the end of sleep time switches what you choose
(default: Battery Saver off), checks where you are and applies your home or away switches.
If bedtime turns Wi-Fi off, Wi-Fi is always turned back on when sleep time ends.

## Battery
- An idle watcher (no timers, no polling, no scanning) waits for Wi-Fi to connect, drop or be switched off.
  It runs while AutoSwitch is on, except during sleep time.
- Place (optional): a Play services geofence with a 5-minute delivery window, registered only while
  you're home with Wi-Fi switched off.
- Sleep time (optional): nothing runs or is registered, apart from one alarm at each end.

## Notes
- Shizuku must be running for switches to work. On non-rooted phones it has to be restarted after a reboot.
- Don't "Force stop" AutoSwitch: that cancels its Wi-Fi wake-up until you open it again.
- To build: `./gradlew assembleRelease` (output in `app/build/outputs/apk/release/`).
  The signing key (`app/autoswitch.keystore`) is not in git. Without it, builds are signed with the
  debug key, and Android won't install them over a copy signed with the release key (uninstall first).
