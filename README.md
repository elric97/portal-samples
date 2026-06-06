# Portal Photo Frame Sample

A minimal Android photo-frame application for Meta Portal touch devices. It bundles a local set of photos with the APK, accepts temporary QR-based uploads over trusted local Wi-Fi, shows a landscape-first slideshow, and keeps the Portal display awake while the app is visible.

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

The app discovers photos from that folder at startup and sorts them by file name. Rename files with numeric prefixes, such as `001-family.jpg`, `002-trip.webp`, if you want a specific order.

## Upload Photos Over Wi-Fi

1. Run the app on Portal.
2. Tap the slideshow to reveal controls.
3. Tap **Upload**.
4. Scan the QR code from a phone or computer on the same trusted Wi-Fi network.
5. Upload one JPG, PNG, WebP, HEIC, or HEIF photo under 10 MB.

Upload mode is temporary. The local web server starts only while the upload panel is open and stops when the panel closes or the app backgrounds. Uploaded photos are stored in app-private storage and are removed if the app is uninstalled.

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

## Project Structure

- `app/src/main/java/com/meta/portal/sampleapp/`
  - `MainActivity.kt` - Entry point, keep-awake handling, slideshow UI, and upload panel
  - `PhotoStore.kt` - Bundled/uploaded photo loading, validation, re-encoding, and metadata
  - `PhotoUploadServer.kt` - Temporary local Wi-Fi upload server
  - `QrCode.kt` - QR code generation for the upload URL
  - `ui/theme/` - Compose theme configuration (colors, typography, theme)
- `app/src/main/assets/photos/` - Bundled local slideshow photos
- `app/src/main/res/` - Android resources (strings, icons, theme resources)
- `app/src/main/AndroidManifest.xml` - Portal launcher activity declaration

## Behavior

- Runs in landscape orientation for Portal displays
- Uses a forced dark theme and reserves the top 64dp system overlay strip
- Shows bundled and uploaded photos with fit-to-screen scaling
- Advances every 10 seconds
- Provides Previous, Pause/Resume, Next, and Upload controls
- Shows a QR code for temporary local Wi-Fi uploads
- Validates uploaded photos, enforces a 10 MB limit, and re-encodes stored copies as JPEG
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
