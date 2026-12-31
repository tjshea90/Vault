# Checkpoint — Vault (2026-12-29)

## Done
- App complete for a first try: scrambled storage with recovery code, chosen SAF folder, file-manager screens (list/grid, sort, search, folders, thumbnails, move in/out, copy/move, rename, delete, info), PIN lock that locks on screen-off and background, setup/restore, Share → Vault, storage provider (Vault shows in the system Files app and pickers while unlocked, seekable for video).
- CI green: unit tests (17), PC recovery tool restores byte for byte, 5 tests on an Android 10 emulator (tablet size), screen pictures pushed to the `screens` branch.
- v1.0.2: fixes importing (every picked/shared file was dropped, "Copied 0 files": `isDocumentUri(null, …)` threw on Android 10). On-device test `pickedFilesAreCopiedAndMovedIn`. https://github.com/tjshea90/Vault/releases/tag/v1.0.2
- v1.0.3: tapping a file opens it. Built-in viewer (ViewerActivity: pictures with zoom/swipe, video, music, PDF, text); other types go to another app; "Open with" in the viewer. Add files / Add a folder buttons in empty folders and the + menu. Emulator TapToOpenTest (4 tests), 10/10 pass. https://github.com/tjshea90/Vault/releases/tag/v1.0.3
- Release v1.0.1 (first with the permanent key in signing/): https://github.com/tjshea90/Vault/releases/tag/v1.0.1. v1.0.0 used a throwaway key.

- 1.0.4 (audit, 2026-12-17): whole-content scrambling (format v2) with a background upgrade of 1.0.3 files; stored files in a hidden `.data` folder; every copy through a temp name + check; renames rewrite only the name (salvage if cut off); key file rebuilt if damaged; sealed thumbnails and last folder; reads stop when locked; PIN lockout in Settings; export via a hidden temp name; speed and upgrade progress in Settings > About; PC tool reads v1, v2 and both layouts. 28 JVM tests, 14 emulator tests (new SafStoreTest runs the real storage path through a debug-only folder provider; CI now runs the test classes one by one with a time limit, because Gradle's connected run hung). Released: https://github.com/tjshea90/Vault/releases/tag/v1.0.4 (versionCode 31, same key, CN=Vault).

- 1.1.0 (released 2026-12-19, versionCode 42, CN=Vault: https://github.com/tjshea90/Vault/releases/tag/v1.1.0; Tj: import whole folders from File Manager+, behave like a plain folder, very light
  scrambling, as fast as a file manager): format v3 (only start/end scrambled, footer), files moved in by renaming
  (crash-safe journal + backup), direct storage access (asked once), own picker for files and whole folders
  (ImportActivity), the vault folder as an inbox for File Manager+ (hidden on open after a first yes), FM+ picker and
  share paths moved in instantly, v1/v2 re-stored as v3 in the background, gallery index told about moved files.
  An independent review's findings fixed (two Vault objects, files growing or still copying, setup on a non-empty
  folder, Android folder, twins in the PC tool). 43 JVM tests; PC tool restores the fixture byte for byte;
  emulator: all device tests pass (FileStoreTest: direct access on Android 10, 64 MB moved in instantly). The viewer
  reads pictures and text straight from the vault (Android's file bridge failed intermittently on the emulator); the
  provider retries the bridge and no longer leaks its open count.

- 1.1.1 (released 2026-12-19, versionCode 51, CN=Vault: https://github.com/tjshea90/Vault/releases/tag/v1.1.1; Tj: "full pass to make sure nothing will corrupt files or cause data loss"): three
  independent reviews (storage core, app, recovery; notes in the task folder review-*.md). Fixed: damaged .vk no
  longer locks the vault (salts from the files; PC tool too), cut-off recoveries note their length/IV, failed
  read-backs reported, unfinished moves put back, orphan notes kept a month, Tj's own 20-hex/dot files left alone,
  vaults never swallowed (inbox and folder import), inbox never sweeps shared folders and its yes is per folder,
  selection dropped when the list changes + names in the delete prompt, provider saves only whole and clean, own
  place never a source, files still being written not moved in, exports fsynced before the vault copy goes,
  setup asks before switching vaults and refuses Android/data and .data, lockout capped against clock changes,
  names capped without splitting emoji, PC tool: odd names, big files streamed, unreadable files named + exit code,
  output inside the vault refused. Tests: DataSafetyTest (JVM, 10), DataSafetyDeviceTest (emulator, 7), CI
  recovery also with a damaged .vk.

- 1.2.0 (released 2026-12-28, versionCode 65, CN=Vault: https://github.com/tjshea90/Vault/releases/tag/v1.2.0; Tj, 2026-12-27: "as soon as I close the app or swipe it out of my recent apps, it immediately and
  permanently deletes all cache, temporary files, and any traces", without touching the vault, and "allow me to choose which
  apps to open my files with by default"): nothing about the vault's files is written outside the vault any more (previews in
  memory only, addresses and names for other apps that say nothing, the open folder sealed in the saved state); closing or
  swiping Vault away locks and cleans at once, also while another app reads; every window closes at the lock; half-written
  copies of a move out that was cut off are removed at the next start. Settings > Default apps: one choice per kind of file.
  Found and fixed on the way (older faults): a stopped move in counted as done, a power cut right after a move out could leave the
  copy under its hidden name, the vault staying open when Tj left while it was opening or closed Android's app list, Vault's
  own picker not protected and staying after the lock, a PDF left before it showed crashed the viewer, a share waiting behind another
  job not stopped by the lock, Back at the top on Android 12+ only hid Vault. Two independent reviews. Findings, decisions and
  test results: `research/CLEAN_CLOSE_2026-12-27.md`. New end-to-end test with the real APKs and VLC: `tools/clean_close/e2e.py`.

- 1.3.0 (released 2026-12-29, versionCode 74, CN=Vault: https://github.com/tjshea90/Vault/releases/tag/v1.3.0; Tj, 2026-12-28: "the goal is for selected folders only to have their own password and strong encryption, but no compression ... The rest
  of the files and folders outside these encrypted ones should behave normally as they already do with no changes"): encrypted folders. AES-256
  over every byte and every name, a password per folder (scrypt), Google Tink's streaming format, so films seek. Encrypt an existing folder, make a
  new one, lock, change the password, turn it off; every step can be cut off and goes on later. Other apps never see such a folder; the computer
  recovery tool opens it with its password. Design reviewed before the code, the finished change by two fresh reviewers. Design, format, limits, reviews, tests and speeds:
  `research/ENCRYPTED_FOLDERS_2026-12-28.md`. New: `core/Boxes.kt`, `BoxFormat.kt`, `Scrypt.kt`, `EncryptedFolders.kt`, tests `Box*Test`, `EncryptedFoldersTest`,
  end-to-end part `boxes`.

- 1.4.0 (released 2026-12-31, versionCode 85, CN=Vault: https://github.com/tjshea90/Vault/releases/tag/v1.4.0; Tj, 2026-12-30: "I want to be able to open and edit files then save them just like I can on a regular file manager"): files opened from Vault in another app can be changed there and saved back
  into Vault. The other app works in a copy without a name in Vault's private storage; only when it is done is the new version stored, checked and put in the old one's place, so a save that is cut off never empties or damages a
  file. Saves that come while Vault is locked or closed are kept encrypted and go in at the next PIN. Works in encrypted folders too. Films, music and e-books stay read only. Three independent reviews. Design, limits, reviews, tests and speeds:
  `research/EDIT_AND_SAVE_2026-12-30.md`. New: `Edits.kt`, `core/SaveBox.kt`, tests `SaveTest`, `SaveCutTest`, `SaveFollowTest`, `EditTest`, benches `tools/editcheck` and `tools/providercheck`, end-to-end parts `edit`, `editors`, `editspeed`.

## Open
- Signing: permanent key in signing/ from version 1.0.1. 1.0.0 used a throwaway key, so moving to 1.0.1 needs one uninstall.
- Unverified: whether File Manager+ lists third-party storage providers; FM+ shares cannot delete the original (the app says so).

## Next
- Tj installs 1.4.0 over 1.3.0 and tries it with an unimportant text file first: long press, "Open with…", an editor, change, save, back in Vault. Of interest: which editors Tj uses, and whether each saves back.
- Tj installs 1.3.0 over 1.2.0, tries an encrypted folder with a few unimportant files first, then with a copy of the important ones kept elsewhere. Of interest from the
  tablet: how long "One moment" takes at a password, and the speeds in Settings > About this vault.
- From 1.2.0, still to check: picks VLC under Settings > Default apps > Videos, plays a video, swipes Vault away and sees that
  the PIN is asked for again. Previews are made anew after each unlock: is that fast enough on the tablet?
- From 1.1.1, still to check: old files open; About shows the full folder path; add a folder; move a
  folder into the vault folder with File Manager+ and reopen; delete a few selected files and see their names listed.
- Unverified on the real tablet: File Manager+'s own picker paths (pathOfUri), real speed on the MT8168, rename on
  its real storage (falls back to copying if it fails). Known, not fixed (no loss): a save from another app into the
  Vault place is confirmed to that app before Vault has finished storing it (since 1.4.0 that app sees its new version all the same).
