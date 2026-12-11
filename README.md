# CodimaOS Android Installer

Standalone Android app (no Termux or Python required) that installs and boots
[CodimaOS](https://github.com/certier/CodimaOS) on an **Apple TV 2nd Generation**
(`AppleTV2,1` / `k66ap` / Apple A4 `S5L8930`) over a USB OTG cable.

## Features

- **Direct bundle import**: Pick a `.tar.xz`, `.tar.gz`, `.tgz`, `.tar.bz2`, `.tar`,
  or GitHub Actions `.zip` bundle directly from phone storage.
- **Native Android USB Host + JNI reset**:
  - Live uncached USB serial descriptor check (`CPID:8930`, `SRTG:[iBoot-574.4]`, `PWND:[SHAtter]`).
  - Full **SHAtter** SecureROM DFU exploit with native `USBDEVFS_RESET` (`ioctl`) support.
  - **DFU upload** for `openiBoot` (standard or experimental RGBOUT display bootloader).
  - **OiBC** bulk transfer (`0525:1280`) to stream `codima-zimage-dtb` and boot CodimaOS.
- **SHA-256 verification** against `manifest.json` (with an optional skip toggle for custom bundles).
- **Live progress & diagnostics**: Step-by-step boot progress, USB Doctor, Pwn-Only mode, and copyable logs.

## How to use

1. Install `CodimaOS-Installer-release.apk` on your Android phone (USB OTG required).
2. Download or copy a CodimaOS bundle (`.tar.xz` or `.tar.gz`) to your phone.
3. Open **CodimaOS Installer** and tap **Select .tar.xz / .tar.gz Bundle**.
4. Put your Apple TV 2 into DFU mode:
   - Unplug the Apple TV power cable.
   - Hold **Menu + Play/Pause** on the Apple Remote.
   - Reconnect power while holding both buttons for ~7 seconds until the LED flashes rapidly.
5. Connect the Apple TV 2 to your phone with a micro-USB **data** cable + USB OTG adapter.
6. Grant the Android USB permission prompt when asked, then tap **Install & Boot CodimaOS**.
7. Keep the USB cable connected (AppleTV2,1 boot is tethered).

## Build

```sh
./gradlew testDebugUnitTest assembleDebug assembleRelease
```

## License

GPL-3.0-or-later — see [LICENSE](LICENSE).
