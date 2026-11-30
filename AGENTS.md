# Portal Photo Frame Sample

A minimal Android app for discontinued Meta Portal touch devices. It bundles local photos with the APK, accepts temporary QR-based local Wi-Fi uploads, displays photos as a slideshow, and keeps the Portal awake while the app is visible.

## Quick Start: Portal Development Skill

The easiest way to work with this project is to load the **portal** skill from [hzdb](https://github.com/meta-quest/agentic-tools). It covers Portal hardware constraints, design requirements, toolchain setup, the build/deploy loop, and debugging.

```bash
npx -y @meta-quest/hzdb --version          # Install hzdb (requires Node.js 20+)
hzdb mcp install <your-tool>               # Connect to your AI coding tool
```

Load it with `/read-skill portal` or by mentioning Portal when hzdb's MCP server is connected.

If you prefer to work without the skill, the rest of this file contains the main project-specific guidance.

## Project Structure

```text
PortalSampleApp/
  app/
    src/main/
      assets/photos/           # Bundled JPG, JPEG, PNG, WebP, HEIC, and HEIF slideshow photos
      java/com/meta/portal/sampleapp/
        MainActivity.kt        # Single-activity Compose photo frame and upload panel
        PhotoStore.kt          # Photo validation, private storage, metadata, and bitmap loading
        PhotoUploadServer.kt   # Temporary local Wi-Fi upload server
        QrCode.kt              # QR code generation for upload URLs
        ui/theme/              # Compose theme (Color.kt, Theme.kt, Type.kt)
      res/
        values/strings.xml     # User-facing strings
        mipmap-xxxhdpi/        # Portal launcher PNG icon source
      AndroidManifest.xml      # Portal launcher activity declaration
    build.gradle.kts           # App module: dependencies, SDK config
  gradle/libs.versions.toml    # Version catalog
  build.gradle.kts             # Root build file
  settings.gradle.kts          # Repository and module config
```

## Photo Assets

Put bundled slideshow images in:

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

The app discovers bundled files at startup and shows bundled, uploaded, and cached iCloud Shared Album photos in a random order.

## Dynamic Uploads

The app also supports temporary local Wi-Fi uploads:

1. Tap the slideshow to reveal controls.
2. Tap `Upload`.
3. Scan the QR code from a phone or computer on the same trusted Wi-Fi network.
4. Add up to 20 JPG, PNG, WebP, HEIC, or HEIF photos to the upload queue, then upload all. Each photo must be under 10 MB.

Upload mode must be explicit and foreground-only. The server starts only while the upload panel is open and stops when the panel closes, the app backgrounds, or the activity is destroyed.

## iCloud Shared Album Cache

The QR web page also supports configuring a public iCloud Shared Album link:

1. Enable `Public Website` for the Shared Album in Apple Photos.
2. Copy the public `https://www.icloud.com/sharedalbum/#...` link.
3. Open the Portal upload QR page from a trusted local device.
4. Paste the link into the iCloud Shared Album section and cache the album.

Do not add Apple ID/password collection, cookies, private iCloud account scraping, or broad storage permissions. Store only the public album token in app-private storage, cache re-encoded JPEG copies under app-private storage, and treat the public link/token as a bearer secret. This integration uses Apple's public Shared Album web endpoints and is therefore experimental.

## Build & Deploy

Prerequisites: JDK 17, Android Studio or a configured Android SDK, Portal with ADB enabled, and USB-C connected.

```bash
./gradlew assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.meta.portal.sampleapp/.MainActivity
```

If hzdb is installed:

```bash
hzdb app install app/build/outputs/apk/debug/app-debug.apk
hzdb app launch com.meta.portal.sampleapp
```

## Architecture

Single-activity Compose app. `MainActivity` extends `ComponentActivity`; all UI is inside `setContent { }`.

```text
MainActivity (ComponentActivity)
  -> SampleAppTheme(darkTheme = true, dynamicColor = false)
      -> PhotoFrameScreen()
          -> load bundled asset file names and uploaded metadata
          -> SlideshowScreen()
              -> load current photo bitmap
              -> fullscreen image
              -> top Portal overlay scrim
              -> bottom slideshow controls
              -> QR upload panel
```

## Key Composables and Helpers

| Name | Purpose |
|---|---|
| `PhotoFrameScreen()` | Root state holder for bundled/uploaded photo discovery |
| `KeepScreenOn()` | Applies `View.keepScreenOn` while the composable is active |
| `SlideshowScreen()` | Timed slideshow state, current bitmap loading, upload mode, and controls |
| `PortalSystemOverlayScrim()` | Dark 64dp top strip for Portal's white system overlay |
| `SlideshowControls()` | Previous, Pause/Resume, Next, Upload controls and photo counter |
| `PhotoUploadServer` | Embedded temporary HTTP upload server with per-session code |
| `saveUploadedPhoto()` | Validates, re-encodes, and records uploaded photos |
| `generateQrCode()` | Creates a QR bitmap for the upload URL |

## Key Dependencies

| Dependency | Purpose |
|---|---|
| `androidx.activity:activity-compose` | Compose integration with `ComponentActivity` |
| `androidx.compose.material3` | Material 3 controls and theming |
| `androidx.compose.ui` | Compose UI primitives and image rendering |
| `androidx.lifecycle:lifecycle-runtime-ktx` | Lifecycle-aware Android support |
| `com.google.zxing:core` | QR code generation |

Versions are managed in `gradle/libs.versions.toml`.

## Current Product Requirements

- Bundle photos locally with the app and allow explicit local Wi-Fi uploads.
- Show a timed slideshow of bundled and uploaded photos.
- Keep the Portal awake while the slideshow app is foregrounded.
- Do not request camera, microphone, contacts, location, storage, Bluetooth, or wake-lock permissions.
- Request `INTERNET` only for the temporary upload server.
- Decode only the current image to reduce memory pressure with large photo sets.
- Validate uploads by extension and decoded image type; allow only JPG, PNG, WebP, HEIC, and HEIF.
- Reject uploads over 10 MB and oversized or malformed images.
- Re-encode uploaded photos, including HEIC/HEIF, to app-owned JPEG files with metadata stripped.
- Store uploads in app-private storage under `filesDir/photos/`.
- Provide an empty state that still allows opening upload controls.
- Provide simple manual controls: Previous, Pause/Resume, Next, and Upload.
- Keep controls 52dp or taller for Portal touch targets.

## Supported Portal Devices

| Device | minSdkVersion | Connection |
|---|---|---|
| Portal (1st and 2nd gen) | 28 / 29 | USB-C |
| Portal Mini | 29 | USB-C |
| Portal+ (1st and 2nd gen) | 28 / 29 | USB-C |
| Portal Go | 29 | USB-C (under rubber cover) |
| Portal TV | 29 | USB-C |

## Platform Constraints (Portal)

- **No Google Mobile Services (GMS):** Maps, Sign-In, Push, In-App Billing, Firebase will not function. Use non-GMS alternatives.
- **SDK versions:** Set `minSdkVersion` to 28 and `targetSdkVersion` to 29 for maximum compatibility. Portal runs older AOSP.
- **Contacts/Credentials:** Access to device contacts and device credentials (for example, Facebook) is not possible.
- **Available features via standard Android permissions:** Camera, Microphone, Speaker, Bluetooth, Network, Touch input and keyboard, Storage write.
- **Storage delete:** Deleting files from the device requires `adb shell rm`; there is no API for this.

## Portal Manifest Requirements

For Portal touch devices, the activity must include:

```xml
<intent-filter>
    <action android:name="android.intent.action.MAIN" />
    <category android:name="android.intent.category.LAUNCHER" />
    <category android:name="android.intent.category.DEFAULT" />
</intent-filter>
```

For Portal TV, replace `LAUNCHER` with `LEANBACK_LAUNCHER`:

```xml
<intent-filter>
    <action android:name="android.intent.action.MAIN" />
    <category android:name="android.intent.category.LEANBACK_LAUNCHER" />
    <category android:name="android.intent.category.DEFAULT" />
</intent-filter>
```

## Design Guidelines for Portal

| Requirement | Details |
|---|---|
| **Dark theme** | System overlay (back, home, Wi-Fi) is white with no background. Use dark theme or add a dark scrim over the top 64dp. |
| **Reserve top 64dp** | System overlay strip floats above your app with no automatic inset. Keep interactive content below it. |
| **Touch targets** | Make all touchable elements at least 52dp tall; leave 16dp spacing between targets. |
| **Text** | Body: 18sp (Inter); headings: 24sp Bold; never below 14sp. |
| **Color** | Background: `#1A1A1A`. Surfaces: `#2B2B2B`. Primary actions: Meta blue `#0866FF` with near-white text `#F0F0F0`. Body text: `#DADADA`. |
| **Landscape-first** | All touch Portals are landscape; Portal TV is landscape fixed. |
| **D-pad navigation (Portal TV)** | No touchscreen. Every element needs a visible focus state; set `nextFocusUp`, `nextFocusDown`, `nextFocusLeft`, and `nextFocusRight` when adding TV support. |

## App Icon Requirements

Portal renders icons at 192-280dp using a non-standard launcher:

- Supply a **512x512px (or larger) PNG** in `mipmap-xxxhdpi/`.
- **Adaptive icons (`mipmap-anydpi-v26`) are not supported**; use a regular PNG.
- Declare `android:icon` on your activity in `AndroidManifest.xml`.
- For Portal TV, use `android:banner` instead. Without either, the app will not appear on the home screen.
- Portal only reads from `mipmap-xxxhdpi/`; other density folders are ignored.

## Common Modifications

- **Add bundled photos:** Copy image files into `app/src/main/assets/photos/`.
- **Upload photos:** Tap `Upload` in the app and scan the QR code from a trusted local device.
- **Change slideshow duration:** Update `SLIDE_INTERVAL_MS` in `MainActivity.kt`.
- **Change target device:** Update `minSdkVersion` and `targetSdkVersion` in `app/build.gradle.kts`.
- **Add a dependency:** Add to `gradle/libs.versions.toml` under `[libraries]`, then reference it in `app/build.gradle.kts`.
- **Change app name:** Update `android:label` in `AndroidManifest.xml` and `app_name` in `res/values/strings.xml`.
- **Change package name:** Update `namespace` and `applicationId` in `app/build.gradle.kts`, `android:name` in the manifest, and Kotlin package declarations.
- **Support Portal TV:** Add a `LEANBACK_LAUNCHER` intent filter and `android:banner` to the manifest; add D-pad focus handling to all interactive elements.
- **Change app icon:** Replace PNGs in `mipmap-xxxhdpi/` with a 512x512px or larger regular PNG.

## References

- [Portal development documentation](https://developers.meta.com/horizon/documentation/android-apps/portal-development)
- [Design requirements](https://developers.meta.com/horizon/documentation/android-apps/portal-design-requirements)
- [AI tooling](https://developers.meta.com/horizon/documentation/android-apps/portal-ai-tooling)
- [Agentic tools (hzdb)](https://github.com/meta-quest/agentic-tools)
