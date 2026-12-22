# HANDOFF — Vault (read this first, then CHECKPOINT.md)

The entry point for a Claude session or account with no context. Rule: `CLAUDE.md`, "Cut-off handoff rule".
Keep this file true at every push; `CHECKPOINT.md` keeps the full list of what is done and released.

## Where things stand (2026-12-20)
- **Done:** the app is released; the newest release is v1.1.1 (versionCode 51, signed CN=Vault),
  https://github.com/tjshea90/Vault/releases/tag/v1.1.1. Version history: `CHECKPOINT.md`.
- **Speed profile (Tj asked 2026-12-22 for all his apps):** measured on an Android 10 emulator, 12 runs each, not compiled
  against compiled whole: start 707 / 700 ms, scrolling 90 / 91 ms of processor time: no difference, so nothing was built.
  How it is done where it helps: `tools/SpeedProfile.java` and `SpeedUp` in tjshea90/Portfolio.
- **In progress:** nothing that this file knows of. Check `git log --oneline -10` and the newest branches first.
- **Next step:** whatever Tj asks next; nothing is queued in the repo.
- **Files touched by the last change:** see `git log -1 --stat`.

## How to resume
1. `git fetch origin` and look at `git log --oneline origin/main -10` and any newer work branch.
2. Read `CLAUDE.md` (Decided, checks without an SDK) and `CHECKPOINT.md`.
3. Checks here: `cd tools/localcheck && gradle -q test`; `cd tools/androidcheck && gradle -q compileKotlin compileDeviceTestKotlin`.
4. CI (`.github/workflows/build.yml`) runs the tests and the emulator on a push to `main`; a `v*` tag publishes the signed APK.
5. After every finished step: commit, push, and update this file and `CHECKPOINT.md`.
