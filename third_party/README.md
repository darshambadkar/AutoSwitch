# Third-party code

AutoSwitch's built-in helper pairs with and connects to the phone's own
Wireless debugging. These two libraries do the ADB part. They are copied here
as source because they are only published on JitPack.

| Folder | Project | License |
| --- | --- | --- |
| `libadb` | [libadb-android](https://github.com/MuntashirAkon/libadb-android) @ 5c2acd4 | Apache-2.0 (dual-licensed GPL-3.0-or-later OR Apache-2.0) |
| `spake2` | [spake2-java](https://github.com/MuntashirAkon/spake2-java) @ 39dc3b8 | LGPL-3.0 |

Changes from upstream:

- Both: new Gradle build files.
- `libadb`: `PairingConnectionCtx.exportKeyingMaterial` uses Android's public
  `android.net.ssl.SSLSockets.exportKeyingMaterial` on Android 12 and newer,
  so pairing doesn't need a hidden API there. (On Android 11 AutoSwitch uses
  [HiddenApiBypass](https://github.com/LSPosed/AndroidHiddenApiBypass),
  Apache-2.0, from Maven Central, as Shizuku does.)
- `libadb`: `AdbConnection.open` no longer misses a reply that arrives before
  it starts waiting, and no longer reports a command that finished quickly as
  rejected.
- `libadb`: `AdbMdns` reports every port it finds on this phone. AutoSwitch
  checks them itself, on 127.0.0.1 and on the phone's Wi-Fi address, and asks
  again with the new `resolveNext()` when Android gives an old port.
