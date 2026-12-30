# Clinora for Android

Offline MedGemma 1 4B (Gemma 3) assistant: 4-bit main model + 8-bit mmproj in one folder, minimum 8 GB RAM. Status: 0.1 core, not yet compiled or device-tested.

| Files | Minimum RAM | Action if not met |
|---|---|---|
| 4-bit model (.gguf) + 8-bit mmproj (.gguf) | 8 GB | Block loading + red warning |

## Open
Open the folder in a current Android Studio (JDK 17, SDK 37, NDK and CMake). The Gradle wrapper is not included: run `gradle wrapper --gradle-version 9.4.1` once.

## Keystore (self-signed)
    keytool -genkeypair -v -keystore release.jks -alias clinora -keyalg RSA -keysize 4096 -validity 10000
Back it up and never commit it.

## Build a signed APK
Locally: set KEYSTORE_FILE (absolute path), KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD, then run `./gradlew assembleRelease`.

GitHub: add secrets KEYSTORE_BASE64 (`base64 -w0 release.jks`), KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD. Run the "Signed APK" workflow or push a `v*` tag.

## Architectures
Only arm64-v8a is built, because these models do not fit a 32-bit process. One APK covers Pixel and other 64-bit ARM phones. For an emulator, add "x86_64" to abiFilters.

## Limits
- The GGUF check reads metadata, which can be edited. It cannot prove a file is genuine MedGemma v1. For stricter control, add a SHA-256 allowlist (this would exclude your own fine-tunes).
- Split GGUF files are not supported.
- A moved or deleted folder is detected at start; Android requires you to pick it again.
- History: one saved conversation; the last two exchanges (text only) are sent as context.
- Images need the matching mmproj .gguf in the model folder.
- TIFF: first page only. HEIC needs Android 9+, AVIF Android 12+.

## Test on real phones
- Build and load on Android 7 and on a Pixel with Android 17.
- RAM block on 6, 8 and 12 GB phones.
- 16-bit on 12 GB: memory is tight, watch for kills.
- Android 17 per-app memory limit: check ApplicationExitInfo for "MemoryLimiter".
- Wrong model, 1.5 model, renamed file, moved folder.

## Tools
mobile-mcp (mobile-next) can drive the UI on devices or emulators. MobSF can scan the APK. Check the docs of Artemis and mobile-agent-testers yourself; no setup for them is included.

## Live testing
`.github/workflows/release.yml` runs adb-based checks (`.ci/phone-test.sh`) on every emulator, and uploads the signed installers as `Clinora-release` and the phone screenshots as `Clinora-phone-screenshots`.
Android 16 and 17 are experimental and may fail without blocking the build.

AI testers come from https://github.com/pierridotite/mobile-agent-testers (pinned commit, brief in `.ci/clinora-brief.md`). To enable them add the secrets `ANTHROPIC_API_KEY`, `MODEL_URL`, `MMPROJ_URL`, `HF_TOKEN`, `XRAY_URL`, plus an optional repository variable `AI_TEST_APIS` such as `29,34,36` (default `34`). Every listed version uses paid API credits.

## Releases and updates
Push a tag such as `git tag v1.0.1 && git push --tags`. The workflow builds the signed APK/AAB and publishes them with `.sha256` files as a GitHub release.
Installed apps check the latest release (at most once a day on Wi-Fi, or from About > Check for updates), verify the checksum and the signing key, and install only when the user taps Install.
The LICENSE file in the repository root is packaged into the app for the About screen.

## Supported files
Pictures: JPEG, PNG, WEBP, BMP, GIF (first frame), HEIC/HEIF (Android 9+), AVIF (Android 12+), TIFF (every page), DICOM (uncompressed or baseline JPEG; up to 8 frames of a series).
PDF: text pages are read as text; scans, PACS exports and pages with pictures are also shown to the model as images; password-protected files ask for the password.
Documents: DOCX (text and embedded pictures), TXT, CSV and similar text files. The file's content, not its extension, decides how it is read.
