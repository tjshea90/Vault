# Open, edit and save files in other apps (for 1.4.0)

Tj's order: see `HANDOFF.md` (2026-12-30). This file: facts, design, decisions, steps, reviews, test results. Read it before going on.

## Steps (the first open one is the exact next step)
- [x] Work branch `claude/vault-edit-and-save-o0brx1` from `main` cfa2c3a; whole save path read; this design
- [x] Core: `Vault.save` (replace a file's content safely, also in an encrypted folder), `core/SaveBox.kt` (saves kept while locked), JVM tests with cuts (`SaveTest.kt`)
- [x] App: `Edits.kt` (working copies, storing back), provider, open/edit intents, viewer shows the new version, lock and unlock
- [ ] Device tests with a stand-in editor in another process (`EditTest`, `TestEditorActivity`): written; run them with
      `gh api -X POST repos/tjshea90/Vault/actions/workflows/build.yml/dispatches -f ref=<branch> -f 'inputs[tests]=EditTest DataSafetyDeviceTest'` (and `-f 'inputs[api]=36'`)
- [ ] End-to-end part `edit` with real editors (`tools/clean_close/e2e.py`), with kills, and updated from v1.3.0
- [x] Two independent reviews of faaa384 (2026-12-30, 22:20 and 23:10Z): all they wrote is in `research/edit_and_save_reviews/`. **Next: fix what is real in them (list below), then test again.**
- [ ] Independent review of the save path (data loss) and of the app side (lock, traces, permissions); findings checked and fixed
- [ ] Compare with 1.3.0: start, open, memory, idle; all older tests green on Android 10 and 16
- [ ] README, CLAUDE.md, CHECKPOINT, HANDOFF; merge to `main`; release 1.4.0; check that it installs over 1.3.0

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
6. **Locked meanwhile** (screen off, 15 minutes, swiped away, killed): the editor may go on saving but reads nothing. For each file opened for editing Vault keeps a small note `no_backup/open/<code>`: a public key in the
   clear; sealed with the vault's key (or the encrypted folder's): the private key and which file it is. A save that comes while locked is encrypted with that public key into `no_backup/late/`, so even Vault can't read it before the PIN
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
- Order after a save: old waiting save removed, then the note, so that a kill in between can never put an older save over a newer one.
- `d:` addresses (Android's picker): new, empty and very big files still come through the pipe as before 1.4.0; everything else through a working copy.
- Android's own "just once / always" list for documents stays as it was; only Vault's "Open with" list has the editing apps added.

## Thrown away
- Everything through the proxy bridge with the changes kept in memory: no `ftruncate`, breaks when Vault's process goes.
- A working copy with a name in the vault folder or the private folder: safer by a few tenths of a second against a kill right after a save, but a readable file would be left after a kill. Known limit instead: Vault killed in the moment between
  the editor's close and the end of step 4 (0.1 to 0.3 s for a document) loses that save; the old version stays.
- Staying unlocked while an editor is open: against "locks when the screen turns off", and Android kills Vault in the background on 2 GB anyway.
