# Portal Photo Frame Sample

A minimal Android photo-frame application for Meta Portal touch devices. It bundles a local set of photos with the APK, accepts temporary QR-based uploads over trusted local Wi-Fi, can cache photos from a public iCloud Shared Album link, shows a landscape-first slideshow, and keeps the Portal display awake while the app is visible.

## Quick Start with AI Tooling

The easiest way to get started is with the **portal** skill from [hzdb](https://github.com/meta-quest/agentic-tools). It gives your AI coding tool full knowledge of Portal constraints, design requirements, and the build/deploy loop: just describe what you want to build.

```bash
npx -y @meta-quest/hzdb --version     # Install hzdb (requires Node.js 20+)
hzdb mcp install <your-tool>           # Connect to your AI coding tool
```

Supported tools: `claude-code`, `cursor`, `vscode`, `android-studio`, `codex`, `zed`, `windsurf`, `gemini-cli`. Run `hzdb mcp install --help` for the full list.

## Add Photos

Place slideshow images in:

```text
app/src/main/assets/photos/
```

Supported formats:

- `jpg`
- `jpeg`
- `png`
- `webp`
- `heic`
- `heif`

The app discovers photos from that folder at startup and shows them in a random order.

## Upload Photos Over Wi-Fi

1. Run the app on Portal.
2. Tap the slideshow to reveal controls.
3. Tap **Upload**.
4. Scan the QR code from a phone or computer on the same trusted Wi-Fi network.
5. Add up to 20 JPG, PNG, WebP, HEIC, or HEIF photos to the upload queue, then upload all. Each photo must be under 10 MB.

Upload mode is temporary. The local web server starts only while the upload panel is open and stops when the panel closes or the app backgrounds. Uploaded photos are stored in app-private storage and are removed if the app is uninstalled.

## Cache an iCloud Shared Album

1. In Apple Photos, enable **Public Website** for the Shared Album and copy its public `https://www.icloud.com/sharedalbum/#...` link.
2. Run the app on Portal.
3. Tap the slideshow, tap **Upload**, and scan the QR code.
4. Paste the public Shared Album link into the iCloud Shared Album section and tap **Cache Album**.

The app does not use an Apple ID, password, cookies, or private iCloud APIs. It treats the public album URL as a bearer secret, stores only the album token in an app-private SQLite database, downloads/caches photo copies in app-private storage, and merges cached iCloud photos with bundled and uploaded photos. This survives app restarts and replace-installs such as `adb install -r`, but a true uninstall deletes the app-private database and cache. This integration depends on Apple's public Shared Album web endpoints, so it is more experimental than local uploads.

## Getting Started

1. Set up your Portal device with ADB enabled and connect via USB-C
2. Add your photos to `app/src/main/assets/photos/`
3. Open this project in your preferred IDE
4. Build and run the app

For full setup instructions, see the [Portal development documentation](https://developers.meta.com/horizon/documentation/android-apps/portal-development/).

```bash
# Build the debug APK
./gradlew assembleDebug

# Install on your connected Portal
adb install app/build/outputs/apk/debug/app-debug.apk
```

## Enable ADB debugging on Portal

To install and debug apps over USB, enable ADB (Android Debug Bridge) on the Portal:

1. On the Portal, open **Settings → Debug**.
2. Tap **ADB Enabled** and enter your device PIN if prompted.
3. Connect the Portal to your computer with a data-capable USB-C cable.
4. The first time you connect, approve the **Allow USB debugging?** prompt on the Portal.

Confirm the connection from your computer:

```bash
adb devices
```

The Portal should appear with the status `device`. If it does not, try tapping **ADB Enabled** again, reconnecting the cable, and accepting the trust prompt if it appears. Some USB-C cables only charge and do not carry data. On Portal Go, the USB-C port is under the rubber cover on the back.

See Meta's [Portal device setup guide](https://developers.meta.com/vr/documentation/android-apps/portal-setup/) for the official steps.

## Project Structure

- `app/src/main/java/com/meta/portal/sampleapp/`
  - `MainActivity.kt` - Entry point, keep-awake handling, slideshow UI, and upload panel
  - `PhotoStore.kt` - Bundled/uploaded/cached photo loading, validation, re-encoding, and metadata
  - `ICloudSharedAlbumStore.kt` - Public iCloud Shared Album sync and app-private cache
  - `PhotoUploadServer.kt` - Temporary local Wi-Fi upload and iCloud setup server
  - `QrCode.kt` - QR code generation for the upload URL
  - `ui/theme/` - Compose theme configuration (colors, typography, theme)
- `app/src/main/assets/photos/` - Bundled local slideshow photos
- `app/src/main/res/` - Android resources (strings, icons, theme resources)
- `app/src/main/AndroidManifest.xml` - Portal launcher activity declaration

## Behavior

- Runs in landscape orientation for Portal displays
- Uses a forced dark theme and reserves the top 64dp system overlay strip
- Shows bundled, uploaded, and cached iCloud Shared Album photos with fit-to-screen scaling
- Advances every 10 seconds
- Provides Previous, Pause/Resume, Next, and Upload controls
- Shows a QR code for temporary local Wi-Fi uploads
- Validates uploaded photos, enforces a 10 MB limit, and re-encodes stored copies as JPEG
- Caches public iCloud Shared Album photos in app-private storage and resyncs the configured album at startup
- Uses `FLAG_KEEP_SCREEN_ON` and `View.keepScreenOn` while the activity is visible
- Avoids camera, contacts, location, audio, storage, Bluetooth, and wake-lock permissions

Portal devices have specific design requirements due to their form factor (tabletop displays and TV). Review the [design requirements documentation](https://developers.meta.com/horizon/documentation/android-apps/portal-design-requirements), or use our AI tooling to ensure that whatever you build is compatible with Portal hardware.

## References

- [Portal development documentation](https://developers.meta.com/horizon/documentation/android-apps/portal-development/)
- [Design requirements](https://developers.meta.com/horizon/documentation/android-apps/portal-design-requirements)
- [AI tooling](https://developers.meta.com/horizon/documentation/android-apps/portal-ai-tooling)
- [Agentic tools (hzdb)](https://github.com/meta-quest/agentic-tools)

## License

This project is licensed under the MIT License - see the [LICENSE](LICENSE) file for details.
