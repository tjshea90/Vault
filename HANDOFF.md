# HANDOFF — Vault (read this first, then CHECKPOINT.md)

The entry point for a Claude session or account with no context. Rule: `CLAUDE.md`, "Cut-off handoff rule".
Keep this file true at every push; `CHECKPOINT.md` keeps the full list of what is done and released.

## IN PROGRESS: "clean when closed" and default apps (started 2026-12-27, for release 1.2.0)
Work branch: `claude/vault-clean-close-default-apps` (from main eafdb24). Plan, findings and test results:
`research/CLEAN_CLOSE_2026-12-27.md`. Nothing of it is on `main` or released until this section says so.

Tj's request, word for word (2026-12-27, 23:20Z):
> For my vault app, Make it so as soon as I close the app or swipe it out of my recent apps, it immediately and permanently deletes all cache, temporary files, and any traces of any of the files from inside the vault. Ensure that this does not delete or corrupt or otherwise negatively affect any files or data inside the vault. The goal is to clear traces of the apps when I leave the vault and it locks, not to corrupt or destroy anything inside the vault. Also, allow me to choose which apps to open my files with by default. For example, I want all video files to open with vlc media player

- **Done:** both parts, JVM and device tests, two independent reviews with their findings fixed, README, CLAUDE.md and CHECKPOINT;
  end-to-end rounds on Android 10 and 16 (what they found and the numbers: research file).
- **Doing now:** the last end-to-end round on the final code (workflow clean-close.yml, runs on a push that changes `tools/clean_close/**`
  or that file; three parts x Android 10 and 16; results and pictures are in the job logs).
- **Exact next step:** if it is green: put the results in the research file, merge this branch to `main`, wait for CI on `main`, look at the
  pictures 10 to 12 on the `screens` branch, tag `v1.2.0`, check that the release's APK is signed CN=Vault, and change this section to "released".
- **Files touched so far:** `git diff --stat main...HEAD` (before the merge).
- Never put a real file name, PIN, code or key of Tj's vault in this repo.

## Where things stand (2026-12-20)
- **Done:** the app is released; the newest release is v1.1.1 (versionCode 51, signed CN=Vault),
  https://github.com/tjshea90/Vault/releases/tag/v1.1.1. Version history: `CHECKPOINT.md`.
- **Speed profile (Tj asked 2026-12-22 for all his apps):** measured on an Android 10 emulator, 12 runs each, not compiled
  against compiled whole: start 707 / 700 ms, scrolling 90 / 91 ms of processor time: no difference, so nothing was built.
  How it is done where it helps: `tools/SpeedProfile.java` and `SpeedUp` in tjshea90/Portfolio.
- **In progress:** the section above. Check `git log --oneline -10` and the newest branches first.
- **Next step:** finish the section above.
- **Files touched by the last change:** see `git log -1 --stat`.

## How to resume
1. `git fetch origin` and look at `git log --oneline origin/main -10` and any newer work branch.
2. Read `CLAUDE.md` (Decided, checks without an SDK) and `CHECKPOINT.md`.
3. Checks here: `cd tools/localcheck && gradle -q test`; `cd tools/androidcheck && gradle -q compileKotlin compileDeviceTestKotlin`.
4. CI (`.github/workflows/build.yml`) runs the tests and the emulator on a push to `main`; a `v*` tag publishes the signed APK.
5. After every finished step: commit, push, and update this file and `CHECKPOINT.md`.
