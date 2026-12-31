# HANDOFF — Vault (read this first, then CHECKPOINT.md)

**Before any audit, code change or build: read [`TABLET_SPEC.md`](TABLET_SPEC.md), the measured hardware and Android limits of the tablet.** This tablet is the only device the app is for.

The entry point for a Claude session or account with no context. Rule: `CLAUDE.md`, "Cut-off handoff rule".
Keep this file true at every push; `CHECKPOINT.md` keeps the full list of what is done and released.

## Last job: open, edit and save files in other apps, for v1.4.0 (2026-12-31)
Work branch `claude/vault-edit-and-save-o0brx1`. Design, decisions, limits, reviews, test results and speeds: `research/EDIT_AND_SAVE_2026-12-30.md`; its list "Steps" says what is
done and what comes next. **Not released yet: see "Next" at the end of this section.**

Tj's order, word for word (2026-12-30): "For vault app, I want to be able to open and edit files then save them just like I can on a regular file manager. This won't with with
vault currently. Is this possible to build" and, after hearing that the old version stays until the new one is fully saved and checked, and that editors which only save a separate copy still put it outside Vault:
"Yes, build it".

What must hold: no save, whole, cut off or failed, ever empties or damages a file; the old version goes only after the new one is stored and checked; saving works also after Vault locked
or was killed meanwhile; no readable copy is left behind; films, music and everything only looked at open as before; no more battery or memory.

- **Done:** all of it. Three independent reviews (two of the first version, one of the fixes). Final code: 183 JVM tests of the core, 28 of the editing part, 9 of the provider, thousands of random orders; 74 device
  tests on Android 10; the end-to-end parts on Android 10 and 16 (update from 1.3.0, real editors, 44 kills around saves). Which part ran on which Android: the research file, "Test results".
- **Not tested:** Tj's own tablet, phone and vault; an SD card; Collabora Office, Xodo and other editors from the Play Store (their ways of saving were read up and copied by a stand-in editor).
- **Known limits:** an app that keeps a file open (most PDF apps) loses up to the last 5 seconds when Vault is swiped out of the recent apps right after a change, because Android ends it together with Vault: close the file there first. Vault
  says at the next unlock which file it was. Not built, Tj's choice: a notification that stays while a file is open for editing would prevent that.
- **Next:** (1) the end-to-end runs 30 and 32 to 35 (workflow "Clean close, end to end", on the work branch) must be green; (2) write their results into the research file; (3) merge the work branch into `main`, wait for
  main's run to end; (4) start "Build, test, release" on `main` with version 1.4.0; (5) check the release (certificate CN=Vault, versionCode above 74), write it here and into CHECKPOINT.md with [skip ci].

## The job before: encrypted folders with their own passwords, released as v1.3.0 (2026-12-29)
Work branch `claude/vault-encrypted-folders`, merged into `main` (0bccd75). Design, format, limits, reviews, test results and speeds:
`research/ENCRYPTED_FOLDERS_2026-12-28.md`.

Tj's order (2026-12-28, shortened): folders they pick get their own password (several may share one) and "strong rar-type file encryption which is
essentially unrecoverable without the password", file names included, "encrypted, not compressed"; files in them "still open and behave like regular files
in a file manager" and "load and work as fast as possible"; "The rest of the files and folders outside these encrypted ones should behave normally as they
already do with no changes."

What must hold, most important first: (A) no stored file is ever lost or damaged, whatever is cut off; (B) really strong encryption from standard
building blocks, design reviewed before it is built on; (C) no name or content leaks around the folder; (D) moves, rename, delete, sub-folders, wrong
password, two folders open at once all worked out; (E) the PC recovery tool restores an encrypted folder with its password; (F) the app says plainly,
before the first folder is encrypted, that a forgotten password can't be reset and a short one can be guessed. Everything outside encrypted folders stays
byte for byte and in behaviour as in 1.2.0. Before the release: prove that, measure the speed, test on Android 10 and a new Android, a fresh review.

- **Done:** all of it. Three fresh reviews (the design before the code, the finished change, the fixes). Final code: 142 JVM tests, 58 device tests on Android 10, all end-to-end
  parts on Android 10 and 16 (update from 1.2.0, 6 kills while encrypting, everything out again byte for byte).
- **Not tested:** Tj's own tablet, phone and vault; an SD card; players other than VLC; how long the password step takes on the MT8168 (guess: 2 to 3 s).
- **Open, Tj's:** a copy of the important files elsewhere first; install 1.3.0 over 1.2.0; try a folder with unimportant files; make the repo private again (see CLAUDE.md, "The repo is public since").
- **Builds:** free while the repo is public. As a private one it shares about 2,000 free minutes a month with Tj's other private repos; December's ran out on 2026-12-29 (UTC). One release costs about 20, all
  end-to-end parts on both Androids 150 to 250.

## Earlier: "clean when closed" and default apps, released as v1.2.0 (2026-12-28)
Work branch `claude/vault-clean-close-default-apps`, merged into `main`. Traces, decisions, reviews and all test results:
`research/CLEAN_CLOSE_2026-12-27.md`.

Tj's request, word for word (2026-12-27, 23:20Z):
> For my vault app, Make it so as soon as I close the app or swipe it out of my recent apps, it immediately and permanently deletes all cache, temporary files, and any traces of any of the files from inside the vault. Ensure that this does not delete or corrupt or otherwise negatively affect any files or data inside the vault. The goal is to clear traces of the apps when I leave the vault and it locks, not to corrupt or destroy anything inside the vault. Also, allow me to choose which apps to open my files with by default. For example, I want all video files to open with vlc media player

- **Done:** all of it. Tested on emulators with Android 10 and 16: JVM, device and end-to-end tests with the real APKs and VLC.
- **Not tested:** Tj's own tablet, phone and vault; other players than VLC; an SD card.
- **Open, Tj's:** choose VLC under Settings > Default apps > Videos.
- **To repeat the end-to-end test:** by hand, best one part at a time (all eight jobs cost 150 to 250 build minutes):
  `gh api -X POST repos/tjshea90/Vault/actions/workflows/clean-close.yml/dispatches -f ref=BRANCH -f 'inputs[parts]=["boxes"]' -f 'inputs[apis]=[29]'`; results and
  small pictures are in the job logs. The emulators are slow and can drop keys and swipes: look at the picture before you judge a failure.
- Never put a real file name, PIN, code or key of Tj's vault in this repo.

## Where things stand (2026-12-29)
- **Done:** the app is released; the newest release is v1.3.0 (signed CN=Vault),
  https://github.com/tjshea90/Vault/releases/tag/v1.3.0. Version history: `CHECKPOINT.md`.
- **Speed profile (Tj asked 2026-12-22 for all his apps):** measured on an Android 10 emulator, 12 runs each, not compiled
  against compiled whole: start 707 / 700 ms, scrolling 90 / 91 ms of processor time: no difference, so nothing was built.
  How it is done where it helps: `tools/SpeedProfile.java` and `SpeedUp` in tjshea90/Portfolio.
- **In progress:** editing in other apps, see the top.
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
