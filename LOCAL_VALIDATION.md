# Local validation

Hosted GitHub Actions were retired. A green source review alone does not prove build or device acceptance.

## Required host tools

Install Node.js **24**, JDK **17** and **21**, Android SDK Platform **35** and Build Tools **36.0.0**, and Chromium/Playwright system dependencies. Point the following variables at actual JDK installation roots (not `bin/java` files):

```bash
export JDK17_HOME=/path/to/jdk-17
export JDK21_HOME=/path/to/jdk-21
export ANDROID_HOME=/path/to/android-sdk
bash scripts/test-check-local.sh
bash scripts/check-local.sh
```

The offline mock regression suite checks correct dual-runtime execution, Node 24 enforcement, missing/wrong JDK rejection, failure propagation, and paths with spaces. The real script fails before installs if the runtime versions do not match. It then runs Node server/browser checks and Gradle `testDebugUnitTest lintDebug assembleDebug --stacktrace` under **both** JDKs. For a host lacking Playwright OS packages, `INSTALL_PLAYWRIGHT_OS_DEPS=1 bash scripts/check-local.sh` may require elevated package-install privileges.

Capture the exact Git commit SHA, command versions, test output and checkout cleanliness when reporting acceptance. Local APK and test reports stay under `app/build`. No GitHub Actions artifacts are produced. Hardware camera, WebRTC/TURN, Xperia Wi-Fi/cellular and device acceptance remain separate.

## USB attach filter

Run `python3 scripts/test-usb-attach-filter.py` for an SDK-free check of the
manifest registration and camera-only filter. For physical validation on an
OTG-capable Android phone:

1. With TrashUSBcam closed, plug in a USB security key. Android must not offer
   TrashUSBcam or launch it. Repeat with the app open to check that it doesn't
   ask to open the key.
2. Plug in a class-compliant USB webcam, ideally one with a built-in microphone.
   Android should offer TrashUSBcam if no default is set. Choose it, grant
   permission if asked, and verify live preview. Unplug and reconnect.
3. Also open TrashUSBcam manually with the webcam already connected and confirm
   preview still works. An existing default or another camera app can change
   how Android presents the chooser.
