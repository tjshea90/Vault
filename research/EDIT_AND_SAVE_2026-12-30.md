# Open, edit and save files in other apps (for 1.4.0)

Tj's order: see `HANDOFF.md` (2026-12-30). This file: facts, design, decisions, steps, reviews, test results. Read it before going on.

## Steps (the first open one is the exact next step)
- [x] Work branch `claude/vault-edit-and-save-o0brx1` from `main` cfa2c3a; whole save path read; this design
- [x] Core: `Vault.save` (replace a file's content safely, also in an encrypted folder), `core/SaveBox.kt` (saves kept while locked), JVM tests with cuts (`SaveTest.kt`)
- [x] App: `Edits.kt` (working copies, storing back), provider, open/edit intents, viewer shows the new version, lock and unlock
- [x] Device tests with a stand-in editor in another process (`EditTest`, `TestEditorActivity`): green on Android 10 and 16 (results below); run them with
      `gh api -X POST repos/tjshea90/Vault/actions/workflows/build.yml/dispatches -f ref=<branch> -f 'inputs[tests]=EditTest DataSafetyDeviceTest'` (and `-f 'inputs[api]=36'`)
- [x] End-to-end part `edit` with real editors (`tools/clean_close/e2e.py`), with kills, and updated from v1.3.0
- [x] Three independent reviews: two of the first version (faaa384), one of the fixes (7601c74). All they wrote is in `research/edit_and_save_reviews/`; what became of each finding is below
- [x] Compare with 1.3.0: start, open, memory, idle; all older tests green on Android 10 and 16
- [x] README, CLAUDE.md, CHECKPOINT, HANDOFF
- [x] Merged to `main` (ffaaaeb), its run 84 green (all 74 device tests); 1.4.0 released by run 85 and checked: versionCode 85, the same certificate as 1.3.0, the published file whole

Local checks in a cloud session: Maven Central may answer 429; see the note in `research/ENCRYPTED_FOLDERS_2026-12-28.md` (for `tools/androidcheck` the
mirror must also stand first in `pluginManagement`).

## Why it did not work until 1.3.0
- A file opened in another app got a read-only address (`FLAG_GRANT_READ_URI_PERMISSION` only, document flags 0, every mode but "r" refused). An editor
  could only save a copy elsewhere, unhidden.
- Files picked through Vault's place in the system picker took "w"/"wt" through a pipe: no seeking, no cutting, no size. "rw", "rwt", "wa" were refused, for good reason: through
  a pipe they would have cut a file down to what was written (review of 1.1.0, finding 2).
- When Vault locks (screen off is enough) every address dies, so an editor that saves later fails.

## How editors save (what has to work)
| Way | Who does it (examples) | Needs |
|---|---|---|
| stream, "w" / "wt" / "rwt": the whole file anew | text editors, Collabora Office ("w", only when the opening app gave write permission) | a write address; size 0 at the start |
| "rw" kept open, changed in place, often cut with `ftruncate` | PDF apps (Apryse/Xodo's `SecondaryFileFilter`), tag and EXIF writers | the old bytes, seeking, cutting |
| "wa": something added at the end | loggers, some note apps | the old bytes |
| the file descriptor taken out of Android's wrapper (`detachFd`) | native code | to be told when it is really closed |
| only by path, or only as a new file elsewhere | Google Photos, some galleries | not possible for any app that gives an address; goes outside Vault |

## Design
**A working copy that is a real file without a name.** Android's own bridge for made-up files (`openProxyFileDescriptor`) knows no `ftruncate` (AOSP `libappfuse/FuseAppLoop.cc`: lookup, getattr,
open, read, write, release, fsync; everything else "not implemented") and dies with Vault's process. So for writing, another app gets a normal file in Vault's private cache folder that is deleted from the
folder the moment it is opened: it has no name, nobody else can open it, and Android frees it when the last app closes it, also after a kill or a restart. Everything a normal file can do works.
Reading stays as it was: straight from the vault, nothing written.

1. Whole-file ways ("w", "wt", "rwt") start empty; the others get the old content copied in first (up to 128 MB; bigger files are refused for these as until now).
2. **Clean end or nothing.** Android tells how the other app closed the file. Only a clean close stores the new version in the file's place. An app that says it failed: nothing is stored. An app that was killed or
   crashed in the middle: the old version stays and what was written is put next to it as "name (unfinished save).ext". Nothing written, or an empty file: the old version stays.
3. In-place ways are also stored when the app has left the file alone for 5 seconds while it is still open (a PDF app keeps it open for hours).
4. Storing = as everywhere in Vault: new stored file under a temporary name, synced, read back and compared, renamed, synced; only then the index changes and the old stored file goes. Cut off anywhere: old, new, or both.
5. The next read or question by the other app waits until its last save is stored, so it sees what it saved.
6. **Locked meanwhile** (screen off, 15 minutes, swiped away, killed): the editor may go on saving but reads nothing. For each file opened for editing Vault keeps a small note `no_backup/edits/open/<code>`: a public key in the
   clear; sealed with the vault's key (or the encrypted folder's): the private key and which file it is. A save that comes while locked is encrypted with that public key into `no_backup/edits/late/`, so even Vault can't read it before the PIN
   (before the folder's password for an encrypted folder). At the next unlock it goes into the vault by step 4, before the vault is shown, and the sealed copy is deleted.
7. No room: refused when the editor opens the file to save (it says so itself and still has the text), so not after it thinks it has saved.
8. Encrypted folders: the same, and what is stored is encrypted as always. While such a file is edited its working copy lies unencrypted in Vault's private folder without a name; it is overwritten before it is let go.

**Which files:** all but films, music and e-books, which stay read only: they are looked at, and nothing about how they open changes. Pictures and PDFs can be edited.
**"Open with"** lists the apps that edit (`ACTION_EDIT`) beside those that show, in Android's own list (`EXTRA_ALTERNATE_INTENTS`).
**Recent apps:** an app that edits must keep its card, because Android ends a task that is left out of the list as soon as Tj presses Home, with everything typed in it. So for pictures and PDFs an app's editing screen (`ACTION_EDIT`)
keeps its card, and one that only shows them (`ACTION_VIEW`) has none, as since 1.2.0 (Tj wants no traces there). Documents and text kept theirs before already.

### Settled while building
- The file handed over is made in `cacheDir`, its name removed at once, and from then on reached as `/proc/self/fd/N` (opened again for each app, watched by a `FileObserver`). Its date is set to 2001 after the old content is in it, because Android's file
  clock is up to 10 ms coarse and a change right after that could look like none.
- A file keeps its address ("o:" code) through saves: `SaveBox.codeFor` looks for a small file under the code its new stored file would have. Otherwise an editor that still has it open and one opened later would not know of each other, and
  the first one's next save would come in as "name (2)".
- In place and still open: stored after 5 s of quiet, but not while it is shorter than it was last stored (it may be in the middle of being written anew); then only at a clean close.
- An app changing a file in place whose file was saved by another app meanwhile: its version goes next to the file at the end, never over the other's.
- Order of a save (`SaveBox.store`): the name of the new stored file is noted; it is written, checked and renamed; an older save that still waited goes; the index shows the new one; the old stored file goes; the note is that of the new one. Cut off
  anywhere, the address leads to the newest version there is, and an older save never comes over a newer one.
- Of several saves of one file the last one counts, also when an earlier one could only be stored later (`Edits.turns`, `newest`). A version made from older content than what is there now goes next to the file as "name (other save).ext"; what an app had
  written when it was cut off, as "name (unfinished save).ext".
- When Vault itself stores a file anew (moved over the border of an encrypted folder, encrypted, decrypted, upgraded), its address goes with it (`Vault.onStoredAnew`, `Edits.follow`): the next save lands encrypted where the file is now, never at its old place.
- A tap with a default app only looks (as in 1.3.0: `ACTION_VIEW`, no card in the recent apps for pictures and PDFs); it may save all the same. "Open with" is for editing.
- `no_backup/edits/going/`: an empty mark for as long as something an app wrote is not stored. One left by an earlier run means that Vault was ended in the middle; Vault says so once, at the next unlock.
- `VaultApp.app` is set in `attachBaseContext`: Android lets the provider answer before `onCreate`, exactly when an editor saves to a Vault that is not running.
- `d:` addresses (Android's picker): new, empty and very big files still come through the pipe as before 1.4.0; everything else through a working copy.
- Picture editors opened with "Open with" are told to save to the same place (`MediaStore.EXTRA_OUTPUT`, as galleries do): without it Fossify Paint asked where to save, and the picture ended up outside Vault (seen in the end-to-end run 32).
- Android's own "just once / always" list for documents stays as it was; only Vault's "Open with" list has the editing apps added.

## Thrown away
- Everything through the proxy bridge with the changes kept in memory: no `ftruncate`, breaks when Vault's process goes.
- A working copy with a name in the vault folder or the private folder: safer by a few tenths of a second against a kill right after a save, but a readable file would be left after a kill. Known limit instead: Vault killed in the moment between
  the editor's close and the end of step 4 (0.1 to 0.3 s for a document) loses that save; the old version stays.
- Staying unlocked while an editor is open: against "locks when the screen turns off", and Android kills Vault in the background on 2 GB anyway.

## The reviews: what was found and what became of it
Numbers P: `edit_and_save_reviews/saving.md`; A: `app.md`; F: `fixes.md` (the third one, of the fixes). Each was checked in the code first, and has a test unless it says otherwise.

| Finding | What could happen | Now |
|---|---|---|
| P2, F14 | an older save, stored late for want of room, replaces a newer one | saves have a turn; an older one goes beside, or is dropped when the same app saved again |
| P9 | the disk fills up while an app writes; the half file replaces the good one | free space looked at with every write and at the close; then it counts as unfinished |
| P13, A1 | Vault was killed, the editor saves, Android asks Vault before it has started: save lost without a word | `attachBaseContext`; end-to-end: 30 kills and saves in a row |
| P1, P11, A4, A10, F1, F9, F11, F15, F17 | file moved over the border of an encrypted folder (or encrypted, decrypted) while it is open elsewhere: next save lands unencrypted, or over another file, or nowhere | the address goes with the file, under `opLock`; never by the old path; a move that is locked in its last moment is undone |
| P14 | overtaken in-place version replaces a newer save at the next unlock | marked as overtaken there and then |
| P7 | app killed with a bare descriptor: half a file taken for whole | asked half a second later |
| P19, F10, F16 | a save that waited for room is thrown away, or waits on although there is room | goes in before the file is read again; tried again; kept beside when an app was given the older content |
| P16, F2 | killed or locked between "saved" and "noted": next save becomes "name (2)" | the new name is noted first |
| P3, A7 | a reader of an encrypted folder's working copy gets zeros | such a copy is never read from outside |
| P4, P5, P6, P10, P12, P15, F3, F4, F5, F13 | rare orders with two apps, no room or errors | fixed one by one |
| P18 | two versions after a kill: chance decides the name | the later one has the plain name |
| P17, A9 | an app that keeps the file open is ended by Android together with Vault (swiped away): what it wrote in the last 5 s is lost | can't be prevented without a notification that stays while editing (Tj's choice, not built); Vault says at the next unlock which file it was |
| A2 | a plain tap on a picture or PDF asked the app to edit and left its card | taps only look |
| A3, A8 | file names in the log and in messages over other apps | none any more; the one message with a name shows only inside the open Vault |
| A5 | Vault's own viewer took the reading right from an editor | fixed |
| A6 | notes could be exchanged, their length told the length of the name | bound to their address, filled up to whole kilobytes |
| P8 | Android 13+ shows no messages of an app in the background without notification permission | not changed: the tablet (Android 10) shows them |
| F12 | three apps on one file and Vault killed | known limit, Vault says so at the next unlock |

## Known limits
- An editor that can only save a separate copy puts it outside Vault, as with any file manager.
- Killed between an editor's close and the end of the store (0.1 to 0.3 s for a document): that save is lost, the old version stays. An app that keeps the file open: the last 5 s.
- An app that gives up partway, closes its file like any other and says nothing can't be told from one that finished (with a full disk it can).
- A guest who finds an editor still open can change that one file without the PIN. While a file of an encrypted folder is being edited, a working copy without a name lies unencrypted in Vault's private storage.
- Whoever can write Vault's private storage (root) can make a save that waits; it replaces the file at the next unlock.

## Test benches (JVM, no Android needed)
- `tools/localcheck`: the core. `SaveTest`, `SaveCutTest` (cut off at every step on the disk), `SaveFollowTest`.
- `tools/editcheck`: the real `Edits.kt` with a clock turned by hand; `bash random.sh COUNT [FROM]` for random orders of saving, crashing, locking, moving, kills and a full disk.
- `tools/providercheck`: the real `VaultProvider.kt` too, also with real threads (`threads.sh`).

## Test results (simulated tablets only; Tj's own tablet, phone and vault were never touched)
Signed release APK unless it says otherwise. "Runs" are those of the two workflows ("Clean close, end to end" and "Build, test, release").

| What | Android 10 (API 29) | Android 16 (API 36) |
|---|---|---|
| JVM: core 183, editing part 28, provider 9 tests | all pass | same code |
| JVM: random orders of saving, crashing, locking, moving, kills, full disk | 3 x 250 with the final code, 0 wrong (before the last fixes 3 x 2500); threads: 1641 whole and 1288 in-place saves, 0 wrong | same code |
| Device tests (debug build) | run 82: all 74 (8 classes and the pictures); run 83, final code: `EditTest`, `CleanCloseTest`, `TapToOpenTest`; run 80: `EditTest` 16, `DataSafetyDeviceTest` 7 | run 81: `EditTest` 16, `DataSafetyDeviceTest` 7 |
| `edit`: updated from 1.3.0, a stand-in editor in an app of its own: open, change, save, save while locked, to a killed Vault (30 in a row), editor killed in the middle, swiped away, 14 kills around a save | run 29: all pass | run 33: all pass (before the hint to picture editors was added) |
| `editors`: Markor (text), Fossify Paint (drawing) from F-Droid | run 36: both save back into the vault (run 32, before the hint where to save: Paint did not) | run 37: both save back (in run 36 Markor wanted a permission first that the test did not give) |
| `editspeed`: 1.3.0 against 1.4.0 | run 29, below | not run |
| `boxes`: encrypted folders, kills while encrypting | run 30: all pass | run 35: all pass |
| `use`, `vlc`, `kill`: the tests of 1.2.0 | runs 30, 31: all pass | runs 34, 35: all pass |

Speed against 1.3.0 (Android 10, updated on the same emulator, middle of 13 starts and 4 rounds):

| | run 29: 1.3.0 | 1.4.0 | run 30: 1.3.0 | 1.4.0 |
|---|---|---|---|---|
| start | 639 ms | 633 ms | 528 ms | 541 ms |
| open with the PIN | 0.50 s | 0.48 s | 0.51 s | 0.45 s |
| Vault's processor time for a round of everyday use | 8330 ms | 8630 ms | 6720 ms | 6900 ms |
| memory (PSS) | 46 MB | 44 MB | 45 MB | 40 MB |
| processor time in 20 s in the background | 10 ms | 10 ms | 10 ms | 0 ms |

All of it within what two rounds of the same version differ by. Nothing runs, waits or is watched while no file is open for editing (the thread `vault-edits` is made with the first one).
