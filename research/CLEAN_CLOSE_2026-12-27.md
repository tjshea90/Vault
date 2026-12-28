# Clean when closed, and default apps (for 1.2.0)

Request: see `HANDOFF.md` (Tj, 2026-12-27). This file: findings, decisions, steps, test results. Read it before going on.

## Traces 1.1.1 leaves (read in the code, 2026-12-27)
| # | Trace | Where | What 1.2.0 does |
|---|---|---|---|
| 1 | Preview pictures of vault files | `cacheDir/thumbs/*.t`, sealed (AES-GCM) but on the disk until the file is deleted | Never written any more: kept in memory only, dropped at lock. Old ones deleted at the first start and at every lock |
| 2 | Real folder and file names given to other apps | the address of an opened file was `content://…/document/d:<folder>/<name>`, and the display name was the real one. Kept by VLC (history, resume), Android's recent-tasks files, the event log | Another app gets an opaque address (`o:<hash>.<ext>`, the same for the same file so a player can resume) and a neutral name ("Video 3f9a.mp4"). It stops working at lock and the permission is taken back |
| 3 | Windows left open over the PIN screen (details, delete and rename questions, reports with file names, even the recovery code) | dialogs were not closed when Vault locked | Closed at lock; a report that ends after the lock waits, in memory, for the next unlock |
| 4 | The folder Tj was in, as plain text | the activity's saved state (system memory) | Sealed with the vault's key |
| 5 | A half-written plain copy when a move out is cut off by a kill | `.vault-part-<hex>` in the destination folder | Noted while it is written; removed at the next start. Only a file that still has that temporary name is removed: at that point the vault still has the original |
| 6 | Swiping Vault away while another app reads a file from it | Android keeps the process alive, so the vault stayed unlocked for up to 15 minutes | Closing or swiping Vault away locks at once |
| 7 | A picture of an opened document in the recent apps list | external apps ran inside Vault's own task | They get their own task. For films, music, pictures, PDFs and books it is left out of the recents, unless that app was open already (then its own card stays); documents, text and other files keep a card, because Android may close a task that is left out while something is being typed |
| 8 | The keyboard learning names typed in search, rename, new folder | - | Asked not to (IME_FLAG_NO_PERSONALIZED_LEARNING) |

Kept on purpose (part of the vault, sealed with its key, unreadable without the PIN or code): `no_backup/index.bin` (the
list of names; it also gives a file its name back after a cut-off rename, so deleting it would weaken file safety and
slow opening), the sealed PIN data and the sealed last folder in the settings.
Not reachable by Vault: other apps' own history (VLC: Settings > "Playback history", or its Incognito mode), text Tj
copied to the clipboard, files Tj moved or saved out, the names an app saw when Tj picked a file through Vault's place in the
system picker (that way has to show real names).

## Decisions
- The best trace is one that is never written, so nothing about the vault's files goes to the disk outside the vault. That also
  makes "permanently" true on flash storage, where overwriting a file does not reliably destroy it.
- The clean-up (`core/Wipe.kt`, `Traces.kt`) only gets the app's private cache folder, never a vault path; it does not follow links
  and skips any folder that holds a vault.
- A file open in another app keeps playing while Vault is only in the background (as before: 15 minutes, longer while it is
  being read). Closing or swiping Vault away, "Lock now" and the screen turning off end it at once.
- Default apps: one choice per kind of file (`DefaultApps.kt`), kept as component + label in the settings.
  A missing app, or one that does not take the file, falls back to the usual way with a message.

## Independent review (2026-12-28, fresh agent, Opus at max effort) and what was done
Every finding was checked in the code before it was fixed. Numbers as in the review.
1. A power cut right after "Move out" with the vault on an SD card could leave only the hidden `.vault-part-` copy, which the next
   start then deleted (proven by the reviewer on ext4 images). Fixed twice over: the renamed copy is synced before the vault's
   goes (`Transfers.syncToDisk`), and a half copy is only ever deleted while the vault still has the file it was made from.
2. A stopped move in was counted as done ("1 file now in Vault"; old fault). Fixed, and Share says that it stopped.
3. Android closes a task that is left out of the recents once Tj goes on to another app; typing in it would be lost. Now only for
   films, music, pictures, PDFs and books; documents, text, archives and other files keep a recents card.
4. PIN typed, then Home or screen off before the vault was open: it stayed open (old). Locked at once now.
5. Vault's own picker had no FLAG_SECURE and stayed after the lock (old). Fixed.
6. Half copies on places without a plain path (SD card on Android 10, the Downloads place) were never removed. The permission for the
   picked folder is kept until the move is over there.
7. "Dr. Smith results" was passed on as an ending. Only known endings are passed on; each file gets a short code in its plain name.
8. Android's app list closed without a choice left Vault open for 15 minutes after leaving (old). Fixed.
9. Share's windows and a pick that came back after the lock showed names over the PIN screen (old). Fixed; the pick waits for the PIN.
10. A Word-only app got a spreadsheet as a Word file. The general type is only used for films, music, pictures, text and unknown files.
11. vob, rmvb, divx and others were not videos on Android 10. They follow the choice for videos now.
12. An app that is already open keeps its card in the recents: Vault can't change that (see results).
13. Closing with the viewer on top locked only after the delay. Fixed (`closing`).
14. Previews still queued at the lock are not made any more; the picker's previews are dropped too.
15. The search text is out of the saved state; Vault's own player uses the plain address, so names stay out of the log.
17. Folder kept after "Lock now"; Back at the top closes Vault on Android 12+ too; only readers of the open vault keep it open; apps that go
    by the ending are listed; "Make Vault faster?" is never shown twice.
Not changed: the viewer's file list in its intent (system memory only, gone when Vault locks); permissions other apps keep for files Tj picked
through the system picker (taking them back could cost an unsaved edit).

## Second independent review (2026-12-28, of the fixes above) and what was done
No way found to lose, cut or hide a stored file or an original. Six smaller points, each checked in the code:
1. Back pressed before a PDF showed crashed the viewer (old, `work` was shut down already). Fixed.
2. Endings that Android's list lacks (ovpn, kdbx, ass, gpx...) were no longer passed on. A fixed list of them is (`Files.otherExt`).
3. Android's own list of apps drops the wish to stay out of the recents. For files that are looked at and that Vault has no
   viewer for, the list of "Open with" is shown instead, which keeps it (`DefaultApps.asks`).
4. PIN typed, screen off and on again before the vault was open: it opened without a new PIN. Fixed (`VaultApp.locks`).
5. A share waiting behind another long job was not stopped by the lock (old). Fixed.
6. Kept as it is: a music app that stops when its card goes may stop once another app is opened. Its card would show the
   song's title, and Tj asked for no traces; VLC goes on playing.

## Found by the end-to-end test
- With VLC open already, a video from Vault joined VLC's own task, and its card in the recent apps showed a picture of the video
  (Android 10). Files that are looked at now always get a new task (`FLAG_ACTIVITY_MULTIPLE_TASK`). Android then also takes the
  older card of that app off the list; the app itself is still there.
- A kill in the very moment Vault tests whether its folder can be written left an empty `.w-...` file in it (old). The test file now
  always has one name, and the next start removes it.
- A kill in the first moment of a move out (the copy made, still empty, its note not written yet) left that empty hidden file for good. On the
  tablet's own storage the note is now written before the copy is made. Through the picker alone (SD card on Android 10) the address is only
  known once the file is there, so an empty hidden file can still stay in that one moment; it holds nothing.
- Android 14 and later keep a prepared copy of the app's code in its cache folder (`oat_primary`), for a faster start. The clean-up
  leaves that alone: it holds nothing of any file, and Android would have to make it again after every lock.

## Steps
- [x] Read the code, list the traces
- [x] Code: Wipe, Traces, Thumbs in memory, opaque addresses, dialogs, lock on close
- [x] Code: default apps
- [x] Type check and JVM tests here
- [x] Device tests (CleanCloseTest) and a shell test with real swipes, kills, restart, VLC, update over 1.1.1
- [x] Before and after: start, open, memory
- [x] Two independent reviews; each finding checked in the code; fixed (above)
- [x] README, CHECKPOINT, HANDOFF; merge to main; tag v1.2.0; check the release

## Results (final code; made-up files; emulators, not Tj's devices)
Device tests (Android 10 emulator, CI run 52211508259): all pass (OnDevice 5, SafStore 5, TapToOpen 4, CleanClose 19, FileStore 5, DataSafety 7,
Screenshot 1). JVM tests: all pass. Recovery with the computer tool, also with a damaged key file: byte for byte.

End to end (`tools/clean_close/e2e.py`, release APKs, 240 files, 347 MB, runs 52205424256, 52208882359, 52211509626, 52216001304):
- Update 1.1.1 -> new, same PIN: no stored byte changed; the old preview pictures are gone before the PIN is typed. Android 10 and 16.
- 1.1.1 left: 14 sealed previews, the real name of an opened file in the log and with the player. New version: nothing in any file of the
  device (all of /data searched as root, 8 and 16 bit text), in the log, the recent tasks or the permissions Android holds.
- A real swipe in the recent apps while VLC plays: locked 0.3 s after it (Android 10); VLC can read no more; the next start asks for the PIN. Android
  16: 0.2 s after a real swipe in an earlier round; in the last round the slow emulator took no swipe, so the card was removed by the call the recents
  screen itself makes: locked, PIN asked for, no trace.
- The Home button: locked within 2.5 s on Android 10, 3 to 4.5 s on the slow Android 16 emulator (the test's own commands take most of that).
- 16 kills at random moments, a move out killed in its first moment and half-way, a restart: no stored byte changed; the half copy is gone at the next start; all
  240 files come back byte for byte on a computer with only the recovery code.
- VLC already open: the same film from Vault played 6 of 6 times, as with 1.1.1 (6 of 6), and VLC has no card with the film's picture any more.

Speed, Android 10 emulator, median (1.1.1 / new): cold start 752 / 778 ms (13 starts each, spread 710 to 890), opening the vault 0.71 / 0.70 s, memory
39 / 40 MB, nothing used in the background (0 / 10 ms in 20 s). Looking through 60 photos and 14 clips right after opening costs Vault 6.5 / 10.6 s
of processor time (the whole device 23.8 / 29.7 s): previews are not on the disk any more, so they are made again after each unlock, as 1.1.1 did
the first time a folder was opened. That is the price of leaving nothing behind.

Not tested: Tj's own tablet, phone and vault; other players and readers than VLC; an SD card (only by the reviewer's simulation of a power cut).
