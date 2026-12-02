# Alpaca Pro v2 (Standalone Solo + Trio Native ARM64 C++17 APK)

Runs 100% locally on Android with exact parity to `new.py` (Solo) and `three2.py` (Trio Co-op).

## Highlights
- **Native ARM64/ARMv7 C++17 Solver (`libalpacasolver.so`)** compiled with `-O3`: Zero-GC 320-block bitmask beam search, 3-Wave 18-Profile Solo, Trio Own-Warehouse (`16`/`153`), All-Type Hot Time (`21`), Endgame Exact DFS, and 4-Pass Universal Hitbox Detector.
- **Exact PC Execution Logic:** 58ms pacing, 18x move retry, `lateAckPids`, mid-game reconnect resume, mid-burst & barrier 45s guards, synced Trio Hot Time & 1x/2x Supporter borrows with `canPushEarly`, and True-UTC NTP zero-jitter 45.22s dual-fire with silent Event 4 auto-calibration.
- **Modern Mobile UI + Interactive Floating Widget:** Live Stage 1 / Stage 2 block progress bar, collapsible Account Credentials, Solo/Trio segmented switcher, clean milestone activity feed, live progress notification, and automatic stop with completion notification when a match finishes.
