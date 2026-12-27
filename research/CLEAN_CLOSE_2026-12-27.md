# Clean when closed, and default apps (for 1.2.0)

Request: see `HANDOFF.md` (Tj, 2026-12-27). This file: findings, decisions, steps, test results. Read it before going on.

## Traces 1.1.1 leaves (read in the code, 2026-12-27)
| # | Trace | Where | What 1.2.0 does |
|---|---|---|---|
| 1 | Preview pictures of vault files | `cacheDir/thumbs/*.t`, sealed (AES-GCM) but on the disk until the file is deleted | Never written any more: kept in memory only, dropped at lock. Old ones deleted at the first start and at every lock |
| 2 | Real folder and file names given to other apps | the address of an opened file was `content://…/document/d:<folder>/<name>`, and the display name was the real one. Kept by VLC (history, resume), Android's recent-tasks files, the event log | Another app gets an opaque address (`o:<hash>.<ext>`, the same for the same file so a player can resume) and a neutral name ("Video.mp4"). It stops working at lock and the permission is taken back |
| 3 | Windows left open over the PIN screen (details, delete and rename questions, reports with file names, even the recovery code) | dialogs were not closed when Vault locked | Closed at lock; a report that ends after the lock waits, in memory, for the next unlock |
| 4 | The folder Tj was in, as plain text | the activity's saved state (system memory) | Sealed with the vault's key |
| 5 | A half-written plain copy when a move out is cut off by a kill | `.vault-part-<hex>` in the destination folder | Noted while it is written; removed at the next start. Only a file that still has that temporary name is removed: at that point the vault still has the original |
| 6 | Swiping Vault away while another app reads a file from it | Android keeps the process alive, so the vault stayed unlocked for up to 15 minutes | Closing or swiping Vault away locks at once |
| 7 | A picture of an opened document in the recent apps list | external apps ran inside Vault's own task | They get their own task, left out of the recents (checked on the emulator, see results) |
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

## Steps
- [x] Read the code, list the traces
- [ ] Code: Wipe, Traces, Thumbs in memory, opaque addresses, dialogs, lock on close
- [ ] Code: default apps
- [ ] Type check and JVM tests here
- [ ] Device tests (CleanCloseTest) and a shell test with real swipes, kills, restart, VLC, update over 1.1.1
- [ ] Before and after: start, open, memory
- [ ] Independent review; check each finding in the code
- [ ] README, CHECKPOINT, HANDOFF; merge to main; tag v1.2.0; check the release

## Results
(none yet)
