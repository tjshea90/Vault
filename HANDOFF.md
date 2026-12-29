# HANDOFF — Vault (read this first, then CHECKPOINT.md)

The entry point for a Claude session or account with no context. Rule: `CLAUDE.md`, "Cut-off handoff rule".
Keep this file true at every push; `CHECKPOINT.md` keeps the full list of what is done and released.

## NOW IN PROGRESS: encrypted folders with their own passwords (started 2026-12-28)
Work branch `claude/vault-encrypted-folders` (from `main` at 01f9e2f, = released 1.2.0). Design, findings, reviews, test results and the exact next step:
`research/ENCRYPTED_FOLDERS_2026-12-28.md` (read its section "Steps" first).

Tj's order, word for word (2026-12-28):
> Is it possible for the vault app to have certain selected folders which I choose that may or may not have different passwords and a high level of encryption similar to rar files? For example, I could keep my financial documents in highly encrypted folders with their own passwords inside the vault, and any file inside this folder had its file name encrypted as well as strong rar-type file encryption which is essentially unrecoverable without the password? Rar can do this, but I'd like the same functionality inside vault app, and if possible, the files still open and behave like regular files in a file manager. They would be encrypted, not compressed

> Yes Build it, the goal is for selected folders only to have their own password and strong encryption, but no compression. They should still load and work as fast as possible, but have rar level file and file name compression based on the password I set. The rest of the files and folders outside these encrypted ones should behave normally as they already do with no changes.

> Correction, I said "rar level file and file name compression based" but I meant encryption, not compression

What must hold, most important first: (A) no stored file is ever lost or damaged, whatever is cut off; (B) really strong encryption from standard
building blocks, design reviewed before it is built on; (C) no name or content leaks around the folder; (D) moves, rename, delete, sub-folders, wrong
password, two folders open at once all worked out; (E) the PC recovery tool restores an encrypted folder with its password; (F) the app says plainly,
before the first folder is encrypted, that a forgotten password can't be reset and a short one can be guessed. Everything outside encrypted folders stays
byte for byte and in behaviour as in 1.2.0. Before the release: prove that, measure the speed, test on Android 10 and a new Android, a fresh review.

**State (keep this true):** done: design and its review; storage code (`core/BoxFormat.kt`, `Boxes.kt`, `Scrypt.kt`, changes in `Vault.kt`) with 68 JVM
tests; PC recovery tool; screens (`EncryptedFolders.kt`, changes in `MainActivity`, `VaultProvider`, `Transfers`, `Thumbs`, `ViewerActivity`,
`VaultApp`); device tests (`EncryptedFoldersTest`), end-to-end part `boxes`; two fresh reviews of the finished change, their points fixed (`BoxReviewTest`); README,
CLAUDE.md, CHECKPOINT; end-to-end tests on Android 10 and 16 clean; a third look at the fixes, its four points fixed (commit 7a0ceb9: JVM tests and type check pass).
**Stopped since 2026-12-29, 01:44Z:** GitHub starts no builds on this account ("recent account payments have failed or your spending limit needs to be increased"): the free build minutes of the month are most
likely used up (this repo alone: about 1,800 of 2,000 in December, 764 of them by this work). It goes on when the month renews or Tj sets a payment method or budget. Tj was asked.
**Exact next steps:** 1. `gh api -X POST repos/tjshea90/Vault/actions/workflows/build.yml/dispatches -f ref=claude/vault-encrypted-folders` and wait: device tests must pass on the last commit (about 15 minutes of the allowance;
they have not run since 6392c3d/c9e706e, before the password-memory change and the last four fixes). 2. Merge the work branch into `main` with `[skip ci]` in the merge commit. 3. Release 1.3.0 ("How to resume", step 4; another 15 minutes). 4. Check the APK: signed CN=Vault,
versionCode above 65. 5. Set this file to "released", report to Tj.

## Last job: "clean when closed" and default apps, released as v1.2.0 (2026-12-28)
Work branch `claude/vault-clean-close-default-apps`, merged into `main`. Traces, decisions, reviews and all test results:
`research/CLEAN_CLOSE_2026-12-27.md`.

Tj's request, word for word (2026-12-27, 23:20Z):
> For my vault app, Make it so as soon as I close the app or swipe it out of my recent apps, it immediately and permanently deletes all cache, temporary files, and any traces of any of the files from inside the vault. Ensure that this does not delete or corrupt or otherwise negatively affect any files or data inside the vault. The goal is to clear traces of the apps when I leave the vault and it locks, not to corrupt or destroy anything inside the vault. Also, allow me to choose which apps to open my files with by default. For example, I want all video files to open with vlc media player

- **Done:** all of it. Tested on emulators with Android 10 and 16: JVM, device and end-to-end tests with the real APKs and VLC.
- **Not tested:** Tj's own tablet, phone and vault; other players than VLC; an SD card.
- **Open, Tj's:** install 1.2.0 over 1.1.1 and choose VLC under Settings > Default apps > Videos.
- **To repeat the end-to-end test:** by hand, best one part at a time (all eight jobs cost 150 to 250 build minutes):
  `gh api -X POST repos/tjshea90/Vault/actions/workflows/clean-close.yml/dispatches -f ref=BRANCH -f 'inputs[parts]=["boxes"]' -f 'inputs[apis]=[29]'`; results and
  small pictures are in the job logs. The emulators are slow and can drop keys and swipes: look at the picture before you judge a failure.
- Never put a real file name, PIN, code or key of Tj's vault in this repo.

## Where things stand (2026-12-28)
- **Done:** the app is released; the newest release is v1.2.0 (signed CN=Vault),
  https://github.com/tjshea90/Vault/releases/tag/v1.2.0. Version history: `CHECKPOINT.md`.
- **Speed profile (Tj asked 2026-12-22 for all his apps):** measured on an Android 10 emulator, 12 runs each, not compiled
  against compiled whole: start 707 / 700 ms, scrolling 90 / 91 ms of processor time: no difference, so nothing was built.
  How it is done where it helps: `tools/SpeedProfile.java` and `SpeedUp` in tjshea90/Portfolio.
- **In progress:** encrypted folders, see the top of this file.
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
