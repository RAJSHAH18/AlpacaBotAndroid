# Alpaca Bot Android (Standalone Solo + Trio Native ARM64 C++17 APK)

Runs 100% locally on any Android phone (no laptop, no root, no floating overlay, no WePlay UI interference, ₹0 hosting cost).

## Features
- **Native ARM64/ARMv7 C++17 Solver (`libalpacasolver.so`)** compiled with `-O3`:
  - Zero-GC 320-block bitmask beam search (Solo 3-Wave 18-Profile + Trio Own-Warehouse `16`/`153` + All-Type Hot Time `21` + Endgame Exact DFS + Universal 4-Pass Hitbox Detector).
  - Auto-reserves 2 CPU cores (`max(2, cores - 2)`) so WePlay stays smooth while solving.
- **Multi-User Ready:** Every user enters their own Leader UID/Secret (and optional Supporter 1 & 2 for Trio) on their own device. Stored locally in `SharedPreferences`.
- **WePlay UI Safe:** No screen overlay, no proxy, and `Fresh-WS` is OFF by default so WePlay keeps its own push stream and displays the normal Win popup cleanly.
- **True-UTC NTP + Zero-Jitter 45s Dual-Fire:** Concurrent NTP sync (`time.aws.com`, `time.google.com`, `time.cloudflare.com`, `pool.ntp.org`), `TCP_NODELAY` OkHttp WebSockets, warm RTT measurement, and sub-millisecond spin-wait launch.
- **Android 14/15/16 Safe Background Engine:** `specialUse` Foreground Service + `PARTIAL_WAKE_LOCK` + one-tap Battery Unrestricted button.

## Free Build Into `.apk` via GitHub Actions (No Android Studio Needed)
1. Create a new **GitHub repository** (public or private — both get free GitHub Actions minutes).
2. Extract `AlpacaBotAndroid.zip` and push/upload all files inside `AlpacaBotAndroid/` to the root of your repo (make sure `.github/workflows/build-apk.yml` is at the repo root!).
3. Open the **Actions** tab on GitHub -> click **Build AlpacaBot Android APK** -> wait ~3–5 minutes.
4. Scroll to **Artifacts** and download **`AlpacaBot-v1.0.apk`** directly (no unzipping required!).
5. Install on any Android phone, tap **BATTERY** -> Allow Unrestricted, enter your **UID & Secret**, tap **START ENGINE**, minimize, and open WePlay.
