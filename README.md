<img src="assets/icon.svg" width="64" height="64" alt="">

# Auto Chess Phone

Android app powered by **Stockfish** (16 KB-aligned native ARM64 binary + built-in pure-Kotlin Alpha-Beta fallback) that watches for the **Chess.com** mobile app opening on your phone, pops up a prompt asking whether you want to auto-play, and plays every move once your game starts.

## Build Variants & APKs

This project builds two installable Android APK variants via `./gradlew`:

| Variant | Gradle Command | Target Devices | Engine Included |
| :--- | :--- | :--- | :--- |
| **`arm64Release`** (Recommended) | `./gradlew assembleArm64Release` | Modern 64-bit ARM Android phones (`arm64-v8a`, including Android 15+ 16 KB page-size devices) | Native Stockfish ARM64 NNUE + Kotlin fallback |
| **`universalRelease`** | `./gradlew assembleUniversalRelease` | Any Android device or emulator (`armeabi-v7a`, `x86_64`, `x86`, `arm64-v8a`) | Pure-Kotlin Alpha-Beta engine (no native libs) |

> **Release signing:** For production APKs intended to receive in-place updates, pass `-PRELEASE_KEYSTORE_PATH=... -PRELEASE_KEYSTORE_PASSWORD=... -PRELEASE_KEY_ALIAS=... -PRELEASE_KEY_PASSWORD=...` to `./gradlew`. Without those properties, local builds sign with the debug keystore for sideloading.

## How to Install & Use

1. Build or download the APK (`AutoChess-arm64.apk` for modern Android phones, or `AutoChess-universal.apk` for 32-bit ARM / x86 emulators) and install it on your phone (or run `adb install AutoChess-arm64.apk`).
2. Open **Auto Chess** and complete the one-time setup cards:
   - **Enable Accessibility Service** (`Auto Chess Assistant`) — detects when Chess.com opens and taps/drags moves on the board.
   - **Allow Display Over Other Apps** — displays the Chess.com Yes/No popup and floating control pill.
   - **Allow Notifications** (Android 13+).
3. Keep **Auto-Play Armed** toggled ON, then open the **Chess.com** mobile app.
4. When **Chess.com** opens, a prompt appears at the top:
   - Tap **Yes, Auto-Play** (confirm Android's full-screen capture dialog once if not pre-armed) and start a game.
   - Tap **Not Now** to dismiss for that session.
5. Once your match begins, Auto Chess locks onto the 8×8 board, auto-detects White or Black, tracks every move with animation-stability & legal-move verification, and plays automatically.
6. Use the draggable top HUD pill to **Pause (`❚❚`)** or **Stop (`✕`)** at any time.

> **Android 13+ sideload note:** If Android blocks enabling Accessibility Service ("Restricted setting"), open **Settings → Apps → Auto Chess → ⋮ (top right) → Allow restricted settings**, then enable `Auto Chess Assistant` in Accessibility Settings.

## Third-Party Licensing & Stockfish Corresponding Source (GPLv3)

The `arm64` APK variant bundles an unmodified official Android ARM64 build of **Stockfish**, licensed under the **GNU General Public License v3.0** ([STOCKFISH_LICENSE.txt](app/src/main/assets/STOCKFISH_LICENSE.txt), [STOCKFISH_SOURCE.txt](app/src/main/assets/STOCKFISH_SOURCE.txt)).

- **Bundled Stockfish release tag:** `stockfish-dev-20261221-358d1948` (commit `358d1948`)
- **Archive SHA-256:** `52e7c12247248d16dabeca42c41a7f91b7d6278d774b45632c8a87bc4aebc8cc`
- **Corresponding source code:**
  - Release & source archive: <https://github.com/official-stockfish/Stockfish/releases/tag/stockfish-dev-20261221-358d1948>
  - Exact source tree: <https://github.com/official-stockfish/Stockfish/tree/358d1948>
  - Direct source tarball: <https://github.com/official-stockfish/Stockfish/archive/358d1948.tar.gz>

When distributing any built `arm64` APK (such as on a GitHub Release), publish the corresponding Stockfish source tarball alongside the APK or retain these exact source download links next to the APK download.
