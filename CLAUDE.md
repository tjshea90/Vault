# Vault — working agreement

## READ FIRST: the tablet these apps run on, `TABLET_SPEC.md`

**Before any audit, review, code change or build, open [`TABLET_SPEC.md`](TABLET_SPEC.md): all of it before an audit or a release, otherwise section 1 and every section your work touches.** Optimize for exactly this hardware and Android version, and judge findings against it. Put this in the brief of every worker and subagent.
This tablet is the only device the app is for.

The limits that break apps most often (the file has the rest, with evidence):
- Alps 711, MediaTek MT8168B: 4 slow Cortex-A53 cores on one shared clock, 2 GB RAM, **32-bit only** (`armeabi-v7a`).
- **Android 10 Go, API 29.** Java heap 128 MB, no `largeHeap`. Aim for 90 MB PSS or less and an installed size under 40 MB. Storage is nearly full.
- **Not available:** Google Play services, drawing over other apps, notification listeners, picture-in-picture, Vulkan (use OpenGL ES).
- Screen 600x1024 at 170 dpi: 564 dp wide in portrait, so `sw600dp` never applies. Font scale 1.2. Three-button navigation.
- **65.3 Hz, so 15.3 ms per frame;** never hard-code 16.67 ms. The GPU has one core: no blur, little overdraw. Animator scales can be 0.
- Only the accelerometer works, and `hasSystemFeature()` is wrong about sensors and the front camera. No AV1 and no 10-bit video.
- The system WebView is Chromium 74 for good: `?.` and `??` stop a whole script.
- Accessibility services always run, so every frequent screen change costs extra processor time.

Where an older hardware note in this repository differs, `TABLET_SPEC.md` wins, unless a later measurement on the tablet is written down. This repository's own rules win over advice in the spec (its `adb` commands, for example, are no permission to use ADB where a rule here forbids it). Values marked "live" change: read them at runtime.

**Before any work: read every standing rule in this file first** ("Standing rules for all work" below and all the others; Tj, 2026-12-26).

Tj's vault app for his Android 10 Go tablet (MT8168, armv7 32-bit, 2 GB RAM, Mali GPU). **No ADB ever** on
that tablet: everything is tested in CI (unit tests, an Android 10 x86 emulator), and Tj installs the APK from
the GitHub Release. Separate from the novig / Vigilant projects; nothing here touches them.

## Decided
- Framework views only, no AndroidX/Material in the APK (size, start time on Go). Kotlin, minSdk 29,
  targetSdk/compileSdk 36, AGP 8.13.2, Kotlin 2.3.10, Gradle 8.14.3.
- Storage: one copy of every file in a folder Tj picks through SAF (survives uninstall). Stored files in its
  hidden `.data` subfolder (1.0.4+; 1.0.3 kept them in the folder itself, still read and moved in the
  background). Random 20-hex names. Format v3 (1.1.0+, Tj 2026-12-19: "very simple and extremely lightweight ...
  hiding, not strong encryption"): content first, only the first 1 MiB and last 256 KiB XORed with a 64 KiB per-file
  pad (AES-CTR keystream of the file's IV), 2048-byte footer at the end with the path sealed by AES-GCM. v2 (1.0.4:
  2048-byte header, whole content AES-CTR) and v1 (1.0.3: header, first 64 KiB) still read and re-stored as v3 in
  the background by `Vault.upgradeOne` (new copy checked before the old is removed). Folder records stay v2 headers.
  Format: `core/Blob.kt`. The PC tool `tools/recover_vault.py` must stay in step with it (CI checks both on the
  same fixture: v1, v2, v3, moved-in files and cut-off moves). Never change the format without a migration that
  keeps the old copy until the new one is checked.
- Moving in by renaming (`Vault.adopt`): journal `.j-<id>` (path, length, IV) -> rename to `.data/.m-<id>` ->
  (`.k-<id>` if the length changed) -> backup appended + synced -> footer state 1 + synced -> head/tail written ->
  state 0 -> backup dropped (new footer at L, truncate) -> rename to `<id>` -> journals deleted. `load()` finishes
  any `.m-` (`finishPendingMoves`); moves under way in this process (`inFlight`, shared `OP_LOCK`) are never touched.
  A move that cannot finish while the file is still unchanged is put back where it was (`moveBack`, `undoMove`). A
  recovery notes any new length/IV in `.k-` before converting. Orphan notes are kept a month unless the stored file
  exists (a missed listing must never cost a move its note). A failed read-back is reported, never accepted.
  Only used with direct storage access (FileBlobStore); through SAF, inbox files are copied, checked, deleted.
- Direct storage access (1.1.0, asked once): READ/WRITE_EXTERNAL_STORAGE + requestLegacyExternalStorage on
  Android 10 (MANAGE_EXTERNAL_STORAGE on 11+). `Stores.open` then uses FileBlobStore on the folder's plain path
  (checked: same key file both ways). Inbox: anything Tj puts in the vault folder itself (not dot-names, not 20-hex
  files with a vault header/footer) is hidden on open after Tj's first yes, tied to that folder
  (`Settings.inboxFolder`); files modified in the last minute wait. Never in a shared folder (`Stores.sharedFolder`:
  a storage root, or DCIM/Download/Android... itself), never a folder holding a `.vk`, never `Android/` with data/obb. The own picker
  (`ImportActivity`) never shows dot-names, `Android` at a storage root, or any folder holding a `.vk`.
- Writes: always to a `.t-` temp name, checked, then renamed (`Vault.finish`); temps over an hour old are
  removed at load unless they are a complete, checked v3 file (then kept). Renames rewrite only the sealed name
  (v1/v2 header bytes 44.., v3 footer bytes 56..2040); a damaged name of our salt is salvaged. Every mutation takes
  `Vault.opLock`.
- Recovery code: 20 Crockford base32 characters; keys by PBKDF2-SHA256 (12000). The PIN seals the code and keys
  in app prefs; `allowBackup=false`. A damaged or mismatched `.vk` never locks the vault: the salts in the stored
  files are tried (app and PC tool) and the `.vk` rewritten. Setup refuses Android/data|obb|media and `.data`, and
  asks before switching away from a set-up vault.
- File-manager access: `VaultProvider` (DocumentsProvider), roots only while unlocked; reads through
  `openProxyFileDescriptor` (seekable, never written out unscrambled). New, empty and very big files saved through Android's
  picker come in through a pipe on their own thread, committed only when the writer closed cleanly (`checkError`), never an
  empty save over a file with content; every other write goes the way below. A short read is an error, never a quiet end. Vault's own pickers pass EXTRA_EXCLUDE_SELF and `Transfers` refuses
  its authority as a source or destination.
- Clean when closed (1.2.0, Tj 2026-12-27; `research/CLEAN_CLOSE_2026-12-27.md`): nothing about the vault's files is
  written outside the vault. Previews live in memory only (`Thumbs`: bounded, dropped at lock). Other apps get
  `o:<hmac>.<ending>` addresses and plain names, never a real name or folder (`VaultProvider.addressFor`); put no real name
  into an intent that goes to another app, a log line, the saved state or a file. Closing or swiping Vault away locks at
  once, whatever another app is reading (`VaultApp`, `closing`). Every window that shows names goes through `Ui.dialog`, so
  that the lock closes it. The clean-up (`core/Wipe`, `Traces.sweep`) may only ever get the app's `cacheDir`: never give it, or
  write a new one that takes, a path in the vault. `Traces.removeParts` deletes a half-written export only by its exact
  temporary name and only while the vault still lists the file it was made from. `no_backup/index.bin` stays: it is
  sealed, and gives a file its name back after a cut-off rename.
- Default apps (1.2.0, `DefaultApps.kt`): one choice per kind of file, kept as component + label. Endings Android 10 does
  not know as videos are in its own list. Only kinds that are looked at (videos, music, pictures, PDF, books) are left out
  of the recent apps: Android closes such a task by itself, which would lose typed text in an editor.
- Editing in other apps (1.4.0, Tj 2026-12-30: "open and edit files then save them just like I can on a regular file manager"; design, findings and limits:
  `research/EDIT_AND_SAVE_2026-12-30.md`). `Edits.kt`: the other app writes to a real file in `cacheDir` whose name is removed at once; stored only after a clean
  close (or 5 s of quiet in a file kept open), else next to the file. `core/SaveBox.kt`: a note per edited file (public key open, the rest sealed) and the saves that come
  while Vault is locked, encrypted. Rules to keep: the old stored file goes only after the new one is synced and read back; an older save never replaces a newer one; the
  address of a file goes with it whenever Vault stores it anew (`Vault.onStoredAnew`), and never leads to another file that has its old name; what belongs to an
  encrypted folder waits for that folder, never lands in a normal one; no file name in a log line or a message over another app; `VaultApp.app` is set in `attachBaseContext`.
  Lock order: `Edits.STORE`, `Vault.opLock`, `SaveBox`, `Vault.lock`; never wait for `STORE` on the main thread. Before a change here is released: `tools/editcheck` and
  `tools/providercheck` (random orders with kills and a full disk, real threads), the device tests `EditTest`, and the end-to-end part `edit`.
- Encrypted folders (1.3.0, Tj 2026-12-28: "selected folders only to have their own password and strong encryption, but no
  compression ... The rest ... should behave normally as they already do with no changes"; design, format, limits and reviews:
  `research/ENCRYPTED_FOLDERS_2026-12-28.md`). In the code such a folder is a "box" (`core/Boxes.kt`, `BoxFormat.kt`, `Scrypt.kt`;
  screens `EncryptedFolders.kt`). Password -> scrypt (N 2^15, r 8, p 3, 32 MB) -> opens the box's random key in its record
  (`TJVCKEY4`, 3 copies, never changed in place, never deleted while it is the last one; a retired one stays for ever). Files: format v4
  (`TJVCRYP4`: 12 KB header, then Google Tink's AES-GCM-HKDF streaming format, 64 KB parts). Rules to keep: a source goes only after its copy is
  synced under its real name and read back; a box's files are in the index only while it is open and always under its path
  (`Boxes.place`, `moveTo`); whoever works with keys has a copy of its own (`Boxes.take`); what is meant for a box goes there or
  nowhere (`into`); other apps never see a box, open or not (`VaultProvider.plainPath`); no name of a box's file in an intent, the saved state,
  a log line, an exception or a report shown after its lock (`Job.touched`); a box is never deleted without `withBoxes`; turning
  encryption off is never gone on with unasked. Never raise or change the scrypt numbers without keeping the old ones readable (they stand in the record).
- Import/export copy, read back, check CRC32 and length, then remove the original, except a move on the same
  storage with direct access, which renames (above). Never delete a volume root (docId ending in ":"); never take
  the vault's own folder (or any folder holding a `.vk`) into the vault. A long job is cancelled when the vault
  locks, and unlocking waits for it to stop (`VaultApp.running`, `waitForJobs`).
- **Release check first, every time (Tj, 2026-12-26; rule 3 of "Standing rules for all work" in `CLAUDE.md`):** before a `v*` tag, which publishes a release, compare with the last released version. Nothing that worked may be broken, slower or gone, and no more battery, CPU or RAM than needed (look for battery leaks and races). Write what was tested, and what was not, into the handoff.
- The permanent release key is committed in `signing/` (Tj's choice, 2026-12-16, when the repo was private): every
  build signs with it, so updates install over each other. Never print the passwords, never make the repo
  public, never replace the key (a plain new key forces an uninstall). CI fails a release not signed CN=Vault.
- **The repo is public since 2026-12-29 (Tj did it, to get free builds);** look at `gh api repos/tjshea90/Vault --jq .visibility`
  before you rely on either. While it is public, everybody can read the files, the history, the build logs, artifacts and
  pictures, and has the signing key and its password: never let any of these show anything of Tj's vault, and install only
  APKs from this repo's own releases page. Changing the visibility or the key is Tj's decision, never a session's.

## Checks without an Android SDK (this container cannot download it)
- `cd tools/localcheck && gradle -q test` — the core and its tests on the JVM.
- `cd tools/editcheck && gradle -q test && bash random.sh 300`, `cd tools/providercheck && gradle -q test --tests '*ProviderTest*'` — files edited in other apps.
- `cd tools/androidcheck && gradle -q compileKotlin compileDeviceTestKotlin` — type-checks all Android code and the on-device tests against Android 16's API.

## Handoff
`CHECKPOINT.md` says what is done and what comes next. Commit and push after every step.

## Cut-off handoff rule (Tj, 2026-12-20, permanent)

Any session can be cut off by a usage limit at any moment, and the next session may be a different Claude account that has nothing but this GitHub repo. So:
- **Before any work:** read `CLAUDE.md` and `HANDOFF.md`, then `CHECKPOINT.md`.
- **During work:** commit and push to your work branch after every finished step, never only at the end. A push to `main` runs the tests and builds; only a `v*` tag publishes a release. Work that is not pushed does not exist for the next account.
- **Keep the handoff current at every push:** `HANDOFF.md` (the entry point) and `CHECKPOINT.md` (done and released versions) must together always say what is done, what is in progress, the exact next step, the files touched and how to resume (branch and commands). If something in them is no longer true, fix it in the same push.

## Audit and improvement rule (Tj, 2026-12-21, permanent)

Added on top of the standing rules in this file; it changes and removes none of them. In Tj's words:

> If I ask claude to audit or look for improvements in apps, do not make up improvements if there are none or if they are likely to cause regressions. It is a legitimate response for claude to respond that it could not find updates or changes worth building into the app. Updates and changes must be legitimate and worth building, and unlikely to cause regressions or problems or slow down the app or waste battery.

## Standing rules for all work (Tj, 2026-12-26, permanent)

Added on top of every other rule in this file; it changes and removes none of them. Where another rule here is stricter (a limit on subagents or on releases, for example), that one stands.
**Every session, on any account, reads all the standing rules by itself before any work starts: this section, the cut-off handoff rule, the audit and improvement rule and the rest of this file.** Tj should never have to ask for it. Copy them into the brief of every worker, thread and subagent. Rules 1 to 3 are in Tj's words:

**1. Tools, skills and plugins**

> for any app changes or builds or updates, claude may use any tool, skill, or plugin which can help claude complete the task in any way, such as by improving build quality, speed, efficient claude usage, gui improvements, android coding knowledge and efficiency, or anything else that can improve claude's ability to complete the task and any part of the task. For this, claude may review all current plugins and skills, and also request or make a card for additional plugins and skills not already connected which I can approve. If claude can automatically use plugins and skills without my approval, do so.

**2. A saving system before any work, and frequent checkpoints**

> ALWAYS, for any medium or large task, frequently save progress and data and checkpoint. Claude may save progress, data, checkpoints, and handoffs to the github repo and/or the vps. Always assume that claude usage can run out at any time and interrupt claude in the middle of any task. A fresh claude account and session with zero context should be able to pick up and continue what claude was working on when it was interrupted by usage limits. Ensure that claude sets up and uses a frequent checkpoint, data and progress and note saving system BEFORE beginning any work. Ensure that claude is made aware that it can be stopped abruptly by usage limits at any time and it must frequently save notes, findings, data, and checkpoint all progress for future claude accounts and sessions to resume work without loss of progress or data. This includes, but is not limited to, all findings and reports and research and emulator logs and findings, notes, code changes, code changes in progress, checkpoints, what is done and what needs to be done, etc.

**3. No harm before any release**

> For all future prompts in which I ask for any changes, updates, builds, reviews which result in new builds, our anything else resulting in a new app build and release for any of my apps, before the update is released, ensure that any changes, updates, or new features in the app do not cause regression, slow down the app or any features unnecessarily, break or slow down any features in the app, cause the app to use more battery cpu or ram than necessary (look for battery leaks and races), or otherwise negatively affect the app in any way. Updates to my apps should be positive only and never negatively affect the app. It is claude's discretion whether to thoroughly test the full app comprehensively to satisfy this requirement (such as after any major or important updates which could affect multiple parts of the app), or a small-scale quick test (light testing or targeted testing after small app changes unlikely to cause problems). Make sure that claude automatically sees this standing rule and the other standing rules on every session immediately before any work is started on any project. Make sure claude abides these standing rules and the prior standing rules set before starting any code session or build or change to any of my projects, apps, or github repos. Claude should read all of the rules automatically without any input from me.

**4. Models and effort** (Tj, 2026-12-19, the model updated 2026-12-21): "claude code workers should be deployed at Opus 5.6 at Their maximum Effort level. Agents and subagents should be opus 5.6 max". This holds wherever a model or an effort can be chosen; a session that can't choose its own carries on with the one it has. The best code quality comes before time and usage.

**5. Big Java jobs** (Tj, 2026-12-20): for a large job in Java code (many files, or a big round of changes), install the Java language server (jdtls) at the start of the session, so that the jdtls-lsp plugin catches errors while editing. Small jobs skip it, because the GitHub Actions build still catches compile errors.

**6. Review findings** (Tj, 2026-12-12): "Do not assume correctness". Check every finding in the code before you fix it.

**A new repository** gets all of these rules in its `CLAUDE.md`, and a `HANDOFF.md`, with its first commit.
