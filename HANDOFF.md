# HANDOFF — Vault (read this first, then CHECKPOINT.md)

The entry point for a Claude session or account with no context. Rule: `CLAUDE.md`, "Cut-off handoff rule".
Keep this file true at every push; `CHECKPOINT.md` keeps the full list of what is done and released.

## Last job: "clean when closed" and default apps, released as v1.2.0 (2026-12-28)
Work branch `claude/vault-clean-close-default-apps`, merged into `main`. Traces, decisions, reviews and all test results:
`research/CLEAN_CLOSE_2026-12-27.md`.

Tj's request, word for word (2026-12-27, 23:20Z):
> For my vault app, Make it so as soon as I close the app or swipe it out of my recent apps, it immediately and permanently deletes all cache, temporary files, and any traces of any of the files from inside the vault. Ensure that this does not delete or corrupt or otherwise negatively affect any files or data inside the vault. The goal is to clear traces of the apps when I leave the vault and it locks, not to corrupt or destroy anything inside the vault. Also, allow me to choose which apps to open my files with by default. For example, I want all video files to open with vlc media player

- **Done:** all of it. Tested on emulators with Android 10 and 16: JVM, device and end-to-end tests with the real APKs and VLC.
- **Not tested:** Tj's own tablet, phone and vault; other players than VLC; an SD card.
- **Open, Tj's:** install 1.2.0 over 1.1.1 and choose VLC under Settings > Default apps > Videos.
- **To repeat the end-to-end test:** push a change to `tools/clean_close/**` on a `claude/` branch (six jobs of 10 to 25 minutes; results and
  small pictures are in the job logs). The emulators are slow and can drop keys and swipes: look at the picture before you judge a failure.
- Never put a real file name, PIN, code or key of Tj's vault in this repo.

## Where things stand (2026-12-28)
- **Done:** the app is released; the newest release is v1.2.0 (signed CN=Vault),
  https://github.com/tjshea90/Vault/releases/tag/v1.2.0. Version history: `CHECKPOINT.md`.
- **Speed profile (Tj asked 2026-12-22 for all his apps):** measured on an Android 10 emulator, 12 runs each, not compiled
  against compiled whole: start 707 / 700 ms, scrolling 90 / 91 ms of processor time: no difference, so nothing was built.
  How it is done where it helps: `tools/SpeedProfile.java` and `SpeedUp` in tjshea90/Portfolio.
- **In progress:** nothing. Check `git log --oneline -10` and the newest branches first.
- **Next step:** none until Tj asks.
- **Files touched by the last change:** see `git log -1 --stat`.

## How to resume
1. `git fetch origin` and look at `git log --oneline origin/main -10` and any newer work branch.
2. Read `CLAUDE.md` (Decided, checks without an SDK) and `CHECKPOINT.md`.
3. Checks here: `cd tools/localcheck && gradle -q test`; `cd tools/androidcheck && gradle -q compileKotlin compileDeviceTestKotlin`.
4. CI (`.github/workflows/build.yml`) runs the tests and the emulator on a push to `main`. **To release:** run that workflow on `main` with the
   version (`gh api -X POST repos/tjshea90/Vault/actions/workflows/build.yml/dispatches -f ref=main -f 'inputs[version]=1.2.3'`). Every release so far
   was made this way; it makes the `v*` tag itself. GitHub refuses a tag pushed from a cloud session (403, 2026-12-28). Push nothing to `main` until
   the run has ended: a push cancels it.
5. After every finished step: commit, push, and update this file and `CHECKPOINT.md`.
