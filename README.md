# X8Max Cinema

[Русский](README.ru.md)

Turn an Android projector into an AirPlay screen for a Mac, or upload a movie from your phone and let the projector play it directly. X8Max Cinema was built for the inexpensive X8Max projector, where the stock receiver could stutter during a film and shrink the picture when a Mac player went full screen. It has a D-pad interface for the projector and a web remote for a phone on the same local network.

## Install on an X8Max over Wi-Fi

Download the APK for your projector’s Android ABI from [GitHub Releases](https://github.com/x0rb0t/x8max-cinema/releases/latest). The X8Max used for development runs **armeabi-v7a**, even though some similar projectors advertise a 64-bit processor. To check a different model, use the ABI command below. You only need the [Android SDK Platform Tools](https://developer.android.com/tools/releases/platform-tools) on the computer to install an APK.

1. **Unlock the projector’s own developer menu.** From the projector launcher, open **Settings → Projector properties / About**. Highlight the projector firmware or software version and press **OK** repeatedly until the developer entry appears. Go back to the launcher, open **Additional settings → Developer options**, and enter **Android settings**. The labels and the number of presses at this first level vary by firmware.
2. **Unlock Android’s developer options.** In Android settings open **About device** (on some TV builds, **Device Preferences → About**). Press **OK** on **Build number / Android TV OS build** seven times, until Android confirms developer mode. Return to **System** or **Device Preferences**, open **Developer options**, and enable **Wireless debugging** or **ADB over Wi-Fi**. Approve access on your home Wi-Fi if prompted. [Android developer options](https://developer.android.com/studio/debug/dev-options)
3. **Connect from the computer.** Put both devices on the same local network. Choose the command sequence below that matches the projector’s screen. Replace the uppercase placeholders with the actual address and ports.

   **If the projector shows “Pair device with pairing code”**, open it and use its pairing address. Enter the displayed six-digit code when prompted. Go back one screen and use the IP address and **connection port** displayed on the main Wireless debugging page.

   ```sh
   adb pair PROJECTOR_IP:PAIRING_PORT
   adb connect PROJECTOR_IP:CONNECTION_PORT
   ```

   **If the firmware exposes a simple “ADB over Wi-Fi” switch**, connect to its displayed port. The tested X8Max used port 5555. Select **Allow** on the projector when the RSA fingerprint prompt appears.

   ```sh
   adb connect PROJECTOR_IP:5555
   ```

4. **Install the APK.** From the folder containing the download, check that the projector appears as `device`, then install the matching file. With multiple devices connected, add `-s PROJECTOR_IP:PORT` after `adb` to select the projector.

   ```sh
   adb devices
   adb shell getprop ro.product.cpu.abi
   adb install -r X8Max-armeabi-v7a-release.apk
   ```

   For `arm64-v8a`, substitute `X8Max-arm64-v8a-release.apk`. Open **X8Max Cinema** from the launcher. You can turn off Wi-Fi debugging after installation. Future GitHub releases use the same release certificate for in-place upgrades. An earlier locally signed build needs an update signed with its original key to keep its app data. [Android wireless ADB guide](https://developer.android.com/tools/adb#connect-to-a-device-over-wi-fi)

## Watch a movie

1. Open X8Max Cinema on the projector. Connect the projector and your phone or Mac to the same network.
2. **To mirror a Mac**, select **AirPlay** on the projector, then choose **X8Max Cinema** in the Mac’s Screen Mirroring menu. Select the same receiver as the Mac’s sound output to play sound through the projector or its paired Bluetooth speaker.
3. **To play a file directly**, scan the QR code on the projector with your phone or open the full address shown on screen. Upload a movie, then select **Film** on the projector or the web remote. Once uploaded, the projector plays it independently of the sender.

The AirPlay receiver starts on the main menu. You can connect the Mac immediately, switch to **Film** or **Settings**, and go back to **AirPlay** on the same connection. While another mode is open, the app keeps recent compressed media and releases the AirPlay decoders and audio output. Select **AirPlay** again to show and hear the mirror. Exiting the app closes the receiver.

The link contains the pairing code. Anyone who has it and can reach the projector can control playback and replace or delete the movie. Use it on a trusted LAN. The code survives app restarts and updates. If the projector’s IP address changes, scan the QR code again.

### AirPlay controls

| Projector remote | While the controls are hidden |
| --- | --- |
| OK | Play or pause on the Mac when the sender offers remote playback control (DACP). Otherwise opens the controls. |
| Left or right | Show the controls, including volume, web remote and framing. |
| Up | Switch between the window profile and the 125% full-screen crop. |
| Down | Cycle through Responsive (60 ms), Balanced (500 ms) and Smooth (3 s). |
| Back | Return to the main menu. |

Use **Settings** or the web remote to select a buffer from 0 to 5 seconds. When you increase the delay, the last picture stays on screen while the extra buffer fills. You can change presets on the same connection. The buffer gives late packets more time to arrive and delays the visible response to actions on the Mac. The receiver follows the Android playback clock, catches up after late audio bursts, and skips superseded video frames when the decoder falls behind. The full-screen crop was calibrated on an X8Max. Fit, Fill and manual zoom are also available. If voices from a Bluetooth speaker arrive after lip movements, increase **Video delay** in 25 ms steps. The saved adjustment applies to both mirroring and local movies.

### Files, audio and subtitles

The projector keeps one movie of up to **2,000,000,000 bytes** in private app storage. After checking size and free space, a replacement immediately deletes the previous movie and its external subtitles. An interrupted upload discards the partial file. **Clear** deletes the movie and its subtitles. Leave at least 128 MiB of free space beyond the upload size.

In Film mode you can seek and select embedded audio or subtitle tracks. The web remote also accepts up to 16 external UTF-8 SRT tracks (2 MB each). Playback support for codecs inside containers such as MP4 or MKV depends on the device. AirPlay mirroring supports H.264 video with AAC-ELD or AAC-LC audio. DRM-protected video and AirPlay HLS are unsupported.

## Build from source

The app targets Android projectors running Android 9 (API 28) or later with a 32-bit ARM or ARM64 userspace. Use a macOS or Linux build host with JDK 17, Bash, Make, patch, Perl, curl, tar and shasum. Install these Android SDK packages using Android Studio or the SDK command-line tools:

```sh
sdkmanager "platform-tools" "platforms;android-36" "build-tools;35.0.0" \
  "ndk;27.0.12077973" "cmake;3.22.1"
```

Set `ANDROID_HOME` to your SDK directory. On macOS the build helper defaults to `~/Library/Android/sdk`. The first build downloads Gradle, Android dependencies and pinned native source archives. Both the Gradle distribution and the native archives are checked against SHA-256 digests.

```sh
./tools/gradle.sh assembleRelease
adb shell getprop ro.product.cpu.abi
adb install -r build/outputs/apk/release/X8Max-armeabi-v7a-release.apk
```

The tested X8Max reports `armeabi-v7a`. For an `arm64-v8a` device choose `X8Max-arm64-v8a-release.apk` in the same directory. The install example assumes an authorized ADB connection. Local builds use the build machine’s Android debug signing key. Keep the same key for upgrades, or use your own distribution key. The maintainer builds public APKs with `-PpublicRelease`, using a private PKCS#12 keystore at `.signing/release.p12`, alias `x8max-cinema`, and its password in `.signing/password`.

## Languages and source layout

The projector follows the Android language, and the web remote follows the browser’s preferred supported language independently. English, Russian and Spanish are included, with English as the fallback. Android 13 and later also support the system’s per-app language setting.

| Location | Purpose |
| --- | --- |
| [Android app](src/net/x8max/player) | D-pad UI, local file playback, LAN remote, AirPlay decoder scheduling and audio output |
| [Android resources](src/main/res) | App icon, TV banner and the English, Russian and Spanish string catalogs shared with the web remote |
| [Web remote](web/remote.html) | Mobile controls, pairing and streamed file uploads, rendered from one template at build time |
| [Native receiver](native) | JNI bridge to UxPlay and the Android service-discovery integration |
| [Build tools](tools/native.sh) | Pinned upstream revisions, archive checksums and cross-compilation steps for both ABIs |
| [Audio timing check](tests/AudioPauseProbe.java) | On-device regression test for short and long pauses at 60 ms, 3 s and 5 s buffer settings |

With Android SDK Platform 35 installed and a device connected, run `bash tools/check-audio-pause.sh` for the audio timing check. Set `ANDROID_SERIAL` if multiple devices are connected. On an ARM Android emulator, run `ANDROID_SERIAL=emulator-5554 bash tools/check-air-media.sh` (use its actual serial) to check H.264 rendering, AAC output, mode changes and decoder recovery. The probe installs under a separate application ID.

## License and credits

The original X8Max Cinema code is licensed under the GNU General Public License, version 3 only (`GPL-3.0-only`). The receiver links UxPlay’s GPLv3 code, including its PlayFair component. The native build downloads pinned source archives and applies the integration changes in this repository. Each release includes a source bundle with the project files, original native archives and matching JVM library sources. Component license notices are packaged in the APK under `assets/licenses/`. [Project license](LICENSE) · [UxPlay](https://github.com/FDH2/UxPlay/tree/df67c212a433cf6dda3676dd40c097900d24e645)

The receiver uses OpenSSL 3 for cryptography (Apache-2.0), libplist and libcnary for property lists (LGPL-2.1-or-later), and the llhttp parser distributed with UxPlay (MIT). Local playback uses AndroidX Media3, and ZXing generates the QR code (both Apache-2.0). The Gradle Wrapper is distributed under Apache-2.0. [OpenSSL](https://github.com/openssl/openssl) · [libplist](https://github.com/libimobiledevice/libplist) · [llhttp](https://github.com/nodejs/llhttp) · [Media3](https://github.com/androidx/media) · [ZXing](https://github.com/zxing/zxing) · [Gradle](https://github.com/gradle/gradle)
