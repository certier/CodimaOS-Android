# CodimaOS Android Installer

Standalone Android app (no Termux or Python required) that installs and boots
[CodimaOS](https://github.com/certier/CodimaOS) on an **Apple TV 2nd Generation**
(`AppleTV2,1` / `k66ap` / Apple A4 `S5L8930`) over a USB OTG cable.

## Features

- **One-tap latest release**: downloads the newest `CodimaOS-atv2-*.tar.gz` from
  the `certier/CodimaOS` rolling release, verifies its SHA-256, and loads it.
- **Shizuku integration**: when Shizuku is running, the app grants itself USB
  access from a shell (uid 2000) process via `IUsbManager` — no Android USB
  permission dialog and no repeated approvals.
- **Auto-install mode** (default on): fetches the latest bundle on launch and
  starts the install as soon as the Apple TV appears, as long as Shizuku access
  is ready.
- **Direct bundle import**: `.tar.xz`, `.tar.gz`, `.tgz`, `.tar.bz2`, `.tar`,
  or GitHub Actions `.zip` from phone storage.
- **Native Android USB Host + JNI reset**:
  - Live uncached USB serial descriptor check (`CPID:8930`, `SRTG:[iBoot-574.x]`, `PWND:[SHAtter]`).
  - Full **SHAtter** SecureROM DFU exploit with native `USBDEVFS_RESET` (`ioctl`) support.
  - **DFU upload** for `openiBoot` (verified upstream AppleTV2,1 image by default; the experimental RGBOUT display bootloader is opt-in).
  - **OiBC** bulk transfer (`0525:1280`) to stream `codima-zimage-dtb` and boot CodimaOS.
- **SHA-256 verification** against `manifest.json` (with an optional skip toggle for custom bundles).
- **Live progress & diagnostics**: Step-by-step boot progress, USB Doctor, Pwn-Only mode, and copyable logs.

## Install

Download the latest APK from
[the rolling release](https://github.com/certier/CodimaOS-Android/releases/latest)
(`CodimaOS-Installer-release.apk`).

The rolling release is signed with a stable key committed to this repository,
so newer APKs update an existing install in place. If you installed a build
from before 2026-12 (different debug key), uninstall it once first.

For prompt-free USB access, install [Shizuku](https://shizuku.rikka.app/) and
start it via **Wireless debugging** (Android 11+), then open the installer and
allow the Shizuku permission once. Without Shizuku, Android asks for USB
permission for each device mode.

## How to use

1. Connect the Apple TV 2 to your phone with a micro-USB **data** cable + USB OTG adapter.
2. Put the Apple TV 2 into DFU mode:
   - Unplug the Apple TV power cable.
   - Hold **Menu + Play/Pause** on the Apple Remote.
   - Reconnect power while holding both buttons for ~7 seconds until the LED flashes rapidly.
3. Open **CodimaOS Installer**. With auto-install enabled it downloads the
   latest bundle, grants USB through Shizuku, and starts automatically.
4. Or choose a bundle manually, then tap **Install & Boot CodimaOS**.
5. Keep the USB cable connected (AppleTV2,1 boot is tethered).

## Build

```sh
./gradlew testDebugUnitTest assembleDebug assembleRelease
```

## License

GPL-3.0-or-later — see [LICENSE](LICENSE).
