<img src="assets/icon.svg" width="64" height="64" alt="">

# Auto Chess Phone

Android APK powered by **Stockfish 19 NNUE** (native ARM64 binary + built-in Kotlin fallback engine) that watches for **Chess.com** opening on your phone, pops up a prompt asking whether you want to auto-play, and plays every move once your game starts.

## APK Output

- Ready-to-install APK: `AutoChess.apk` (also at `app/build/outputs/apk/release/app-release.apk`)

## How to Install & Use

1. Copy `AutoChess.apk` to your Android phone and install it (allow "Install unknown apps" if prompted), or install via USB with `adb install AutoChess.apk`.
2. Open **Auto Chess** and complete the one-time setup cards:
   - **Enable Accessibility Service** (`Auto Chess Assistant`) — detects when Chess.com opens and taps/drags moves on the board.
   - **Allow Display Over Other Apps** — displays the Chess.com Yes/No popup and floating control pill.
   - **Allow Notifications** (Android 13+).
3. Keep **Auto-Play Armed** toggled ON, then open **Chess.com** (or tap **Turn On Now** first to pre-arm screen capture with zero popups later).
4. When **Chess.com** opens, a prompt appears at the top:
   - Tap **Yes, Auto-Play** (confirm Android's "Start recording/casting" dialog once if not pre-armed) and start a game.
   - Tap **Not Now** to dismiss for that session.
5. Once your match begins, Auto Chess locks onto the 8×8 board, auto-detects whether you are White or Black, tracks every move with animation-stability & legal-move verification, and plays automatically via Stockfish 19.
6. Use the draggable top HUD pill to **Pause (`❚❚`)** or **Stop (`✕`)** at any time.

> **Note:** On Android 13+, if Android blocks enabling Accessibility Service for a sideloaded APK ("Restricted setting"), open **Settings → Apps → Auto Chess → ⋮ (top right) → Allow restricted settings**, then enable `Auto Chess Assistant` in Accessibility Settings.
