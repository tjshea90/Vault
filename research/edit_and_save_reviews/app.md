# Review of "edit and save" (app side: secrecy, lock, Android behaviour, regression, crashes, words)
Reviewer: independent agent, started 2026-12-30. Copy reviewed: faaa384 against cfa2c3a (1.3.0).
Status lines first, findings below in the order they were found (the final order by weight is in the answer).

## Status
- [x] read: CLAUDE.md, README, EDIT_AND_SAVE, CLEAN_CLOSE, ENCRYPTED_FOLDERS, Edits.kt, SaveBox.kt, provider, DefaultApps, VaultApp, Unlock, Viewer
- [x] AOSP checks (29 and 36), JVM tests of my own (ReviewAppTest, 8 tests, all pass), SaveTest and androidcheck pass
- [x] all findings written (A1 to A10); order by weight: A1, A9, A10 (with A4), A2, A5, A3, A8, A7, A6

## Findings

### A1. HIGH. After Android killed Vault, an editor's save can vanish without an error (provider answers before VaultApp.onCreate)
- Where: VaultApp.kt:91-94 (`app = this` only in onCreate), used by Edits.kt:50-51 (`VaultApp.app`), VaultProvider.kt:221 (mayChange), 136 (vault()).
- What: Android publishes the providers of a new process BEFORE it calls Application.onCreate. The waiting editor is woken while Vault's main
  thread is still inside publishContentProviders. Its openOutputStream call then runs on a binder thread and meets `lateinit app` not set:
  UninitializedPropertyAccessException (a plain RuntimeException). Android can't send that kind over: the caller gets NULL, no exception.
  Kotlin editors that write `openOutputStream(uri)?.use { }` then say "saved" and nothing was saved; others crash on the null with the text in them.
- Proof (AOSP android10-release): ActivityThread.handleBindApplication 6445 installContentProviders, 6460 callApplicationOnCreate; ActivityManagerService.publishContentProviders
  7391-7396: dst.notifyAll() first, then updateOomAdjLocked (all still before Vault's main thread gets back); Parcel.writeException 1892-1898 (code 0: throws again);
  Binder.execTransactInternal 1022-1040; android_util_Binder.cpp 366-402 (exception -> UNKNOWN_TRANSACTION, empty reply); ContentProviderNative.openAssetFile 629-635 (has=0 -> null);
  ContentResolver 1521-1525 and 1229 (null).
- How likely: only when Vault's process is gone (often on 2 GB). It is a race of a few ms, both orders happen. In 1.3.0 the same exception could happen but did no harm (locked = refused anyway).
- Smallest fix: set `app` (and `settings`) in `attachBaseContext` after super, not in onCreate. Test: kill the process, save, 30 times or more in a row, each must be in late/.

### A2. MEDIUM-HIGH (secrecy, a decision to look at again). A PDF or picture that is only LOOKED at with a default app can now be read by a guest after the lock
- Where: DefaultApps.kt:169 (`edit = g.edit && g.look && takes(.., ACTION_EDIT)`), :124-130 (list: edit first for look kinds), :145-146 (WRITE also on VIEW).
- 1.3.0: a tap on a PDF/picture with a default app = ACTION_VIEW, read only, EXCLUDE_FROM_RECENTS + MULTIPLE_TASK: no card, Android ends the task when Tj goes on, reading dies at the lock.
- Now, when the app's one screen also declares ACTION_EDIT: ACTION_EDIT, WRITE, no EXCLUDE, no MULTIPLE_TASK. So (1) its card with a picture of the page stays in the recent apps after the lock
  (Android also keeps that picture on disk); (2) an app that opens "rw" has a whole readable copy that goes on working after the lock: a guest taps the card and can leaf through all of it;
  (3) without MULTIPLE_TASK it joins a task of that app that is there already (the very thing found with VLC in 1.2.0).
- HANDOFF.md says "everything only looked at open exactly as before", README "after closing or locking, that app can read no more". Not true for these.
- How likely: needs a default app (or "Open with") whose viewing screen also declares EDIT. Real ones: Document Viewer (org.ebookdroid, a pure viewer: VIEW+EDIT for application/pdf in one filter), PSPDFKit-based readers
  (VIEW+EDIT on one screen), Image Toolbox, Fossify Paint. Not: AOSP Gallery, Fossify Gallery (own edit screen), Librera, MuPDF, Aves.
- Smallest fix: a plain tap with a default app stays as in 1.3.0 for look kinds (drop the `edit =` argument in openIn, and give WRITE for look kinds only with ACTION_EDIT); editing is what
  "Open with" is for. Then a card only stays where Tj chose to edit from the list.

(A1, more on how likely) Not only when memory is short: swiping Vault away ends its process at once when no other app holds a file of it open
(ActivityStackSupervisor.cleanUpRemovedTaskLocked -> ActivityManagerService.killProcessesForRemovedTask, "remove task"). Text and Office editors hold nothing open between load and save. So
"open in the editor, swipe Vault away, save in the editor" is always a cold start of Vault by its provider, and meets this race.

### A3. LOW-MEDIUM. Real file names, also of encrypted folders, go into Android's log (new; 1.3.0 never logged one)
- Where: Edits.kt:365 and :322 (`Log.w(.., x)` in store/keep), Edits.kt:382 (deliver). x can be NoSpaceException("Not enough free space for <name>") from Vault.needRoom/importStream/Boxes.write, or
  "Could not finish storing <name>", "The stored copy of <name> did not match".
- CLAUDE.md: "put no real name into ... a log line"; for encrypted folders also "no name ... a log line, an exception".
- Proof: JVM test in my copy (ReviewAppTest.namesInWhatIsLogged): the exceptions handed to exactly these lines read "Not enough free space for Divorce letter.docx" and "... for Bank codes.txt" (the second is in an encrypted folder).
- How likely: whenever a save meets full storage (a small tablet), and again every 30 s for 20 minutes, and at every unlock. Who can read it: a computer over USB, bug reports, makers' log tools; no normal app.
- Smallest fix: log only x.javaClass.simpleName (and errno), not x and its text, in these three lines.
(correction to A3: names can only come through lines 365 and 382; 322 logs errors of the waiting box, whose texts hold no name)

### A4. LOW-MEDIUM. An address given out before a folder was encrypted reads the file again after that (undoes point 7 of the 1.3.0 review)
- Where: VaultProvider.kt:147-149 (`v.find(o)` with no look at the folder), Vault.kt find() (falls back to path + size + date, on purpose also "because its folder was encrypted").
- Scenario: a text is open in an editor (its card stays), Tj encrypts the folder it is in. 1.3.0: `takeIf { it.box === g.box }` refused from then on. Now: whenever the encrypted folder is open, that app reads the file in it by
  the old address, also days later. A save from it while the folder is locked waits under a note sealed with the PIN's key only, not the folder's password (and that working copy is not overwritten: `secret` is false).
- Proof: JVM test addressFromBeforeTheEncryption in my copy: "folder open: Docs/plan.txt, encrypted=true: plan 1"; "read with the vault's key alone: written after encrypting".
- Smallest fix: in entryOf `v.find(o)?.takeIf { it.box === o.box }` (reading ends, saving still works and goes in encrypted when the folder is open).

### A5. LOW-MEDIUM. Vault's own PDF viewer can take the reading permission away from an editor that still has the PDF
- Where: VaultProvider.kt:78 (edit is only remembered in `opened`, which the lock empties), :91, VaultApp.kt:222-224; ViewerActivity.kt:188, 329.
- Scenario: PDF open in an editing app; screen off (lock); PIN; Tj taps the same PDF in Vault (own viewer: addressFor(edit=false), same address); lock again: closeOpened returns it as "not to be changed" and READ is revoked for every app.
  The editor keeps WRITE only: its next query or read is a SecurityException ("Permission Denial: reading"), for good. Many apps don't catch that one.
- Proof: UriGrantsManagerService.revokeUriPermission 822-842 + UriPermission.revokeModes 201-214 (all targets, READ only, owners included); ContentProvider.enforceReadPermissionInner 728.
- Smallest fix: `edit || opened[id]?.edit == true || Edits.saves.has(code)` in addressFor.

### A6. LOW. Notes are not bound to the address they are stored under, and their length tells the length of the name
- SaveBox.kt note()/open(): the sealed part covers box id and public key, not the code. Two notes exchanged by someone who can write Vault's private files: the address of A leads to B, and a save of A that waited replaces B (JVM test notesExchanged).
  The "same address" file (VSAVESM1) is plain text and believed as it is.
- Note of a file in an encrypted folder: 260 bytes for a name of 5 letters, 287 for 32 (test lengthOfTheNote). The design of 1.3.0 pads names "so the length of a name does not show".
- Only root can get there, so no danger for guests; but the format is new, now it costs nothing: add the code to the seal's extra data and fill the body up to a fixed length.
- By design, and worth a line in the research file: whoever can write there can make a valid waiting save for any noted file (the public key is in the clear), also for an encrypted folder without its password, and
  can put an old one back (test replayAndForge); such a save replaces the present version, which is deleted.

### A7. LOW. Who reads a file of an encrypted folder while another app changes it in place gets zeros at the end
- Where: Edits.kt:123/201 (`reading` hands out the working copy itself), :245-253 (drop() overwrites that same copy with zeros when `secret`).
- Scenario: a PDF of an encrypted folder is open "rw" in an editing app; Vault's own viewer (or another app) reads the same address and gets a descriptor of the working copy; the editing app closes, the copy is stored, then overwritten:
  the reader's remaining pages are blank, a copying app gets zeros without any error.
- Smallest fix: `reader()` returns null when `secret`; then the stored version is read through the bridge as before.

### A8. LOW. The messages
- Edits.kt:351-352, 387-388: the real file name in a message that can show over another app or after the lock (CLAUDE.md: every window with names is closed by the lock). The name isn't needed.
- Several are too long for the 3.5 s a long toast stays (113 characters + name, 122, 102, ~100 + name).
- A complete version that is put beside another app's is also named "(unfinished save)", and an app that only forgot to close is told as "stopped in the middle of saving".
- Android 13+: none of them shows while Vault is in the background (no notification permission); Android 12+: cut to two lines. The tablet (Android 10) shows them.

### A9. MEDIUM. Swiping Vault away ends every app that still has a file of Vault OPEN, and what it wrote in the last 5 seconds is lost without a trace
- Where: Edits.kt (in-place work lives only in Vault's process: own descriptor of an unlinked file, IDLE_MS 5 s before it is stored). HANDOFF "saving works also after Vault locked or was killed meanwhile" and research
  "Android frees it when the last app closes it, also after a kill" hold only for apps that close the file between loading and saving.
- What Android 10 does: a client that opened a file of a provider holds the provider "stable" until it closes that descriptor (ContentResolver.openAssetFileDescriptor, ParcelFileDescriptorInner 3357-3372).
  Swiping Vault's card out: cleanUpRemovedTaskLocked 1806-1869 -> killProcessesForRemovedTask 18019-18033: Vault's process is ended at once when it is in the background group. It is, although the other app has the file open: a provider
  takes over its client's group (OomAdjuster 1482), and an app that was left for the recent apps is itself in the background group (1062-1069). Then removeDyingProviderLocked 13615-13623: capp.kill("depends on provider ... in dying proc ...").
  So the editing app dies with Vault: what it had only in memory is gone; what it had written since the last 5 quiet seconds is gone too (the file has no name and both holders are dead). No "(unfinished save)", no message. Android 16 the same (ContentProviderHelper 1845-1856).
  An app that took the bare descriptor (detachFd, which gives the provider free: ParcelFileDescriptor 712-725) is not killed: it goes on "saving" into a file nobody stores.
- Scenario: open a PDF in an app that keeps it open (the design names Apryse/Xodo), draw, press the recent-apps button (the app writes now), swipe Vault away within 5 s to lock it, as the README tells to. The old version stays, the drawing is lost.
- How likely: only apps that hold the file open (PDF and drawing apps; not text or Office apps), but swiping away is a usual way to close Vault. In 1.3.0 such an app was killed too, but could not have saved anything.
- No test covers it: "hold" is only followed by the end of the editor, never of Vault.
- Smallest fix: none in code that costs nothing. Say it plainly (README, message to Tj): "close the file in the other app before you swipe Vault away", and correct the two sentences. A real fix is a foreground service while a file is open in place
  (cleanUpRemovedTaskLocked leaves such a process alone); it needs a notification, so that is Tj's decision.

### A10. MEDIUM (takes A4 in). The note of an address is not renewed when Vault itself stores the file anew across the border of an encrypted folder
All four are proved by JVM tests in my copy (app/src/test/java/com/tjshea/vault/core/ReviewAppTest.kt, run in tools/localcheck). Condition for all: an editor still has the file (its card is in the recent apps) and saves again after Tj did this in Vault.
- (a) SECRECY, file MOVED INTO an encrypted folder: SaveBox.origin still says the old path and no folder, Vault.find finds nothing, Vault.save (Vault.kt:664-667) puts the newest text back at the OLD place as a normal file.
  Test: "the save went to Divorce letter.docx, encrypted=false; inside the encrypted folder is still one"; "read with the PIN alone: the newest text". No message.
- (b) LOSS, encryption of the folder TURNED OFF: the note is sealed with the folder's key and names a folder that is gone. SaveBox.origin = null, so Edits.store:367-369 keeps the save and says "The encrypted folder is locked. What you saved is kept
  and goes in when you open the folder." It never goes in (SaveBox.deliver:232 skips it each time), and nobody can open it any more: the folder's key was deleted with the folder.
  Test: "delivered now: 0 / at the next unlock: 0; folders with a password left: 0; still waiting after the clean-up: 1; the file holds: four".
- (c) SECRECY, folder ENCRYPTED: see A4.
- (d) file MOVED OUT of an encrypted folder: the save makes a new file at the old place inside the encrypted folder, the moved one stays old. Not lost, but Tj looks at the old text.
- Likely: seldom, but nothing odd is needed: edit, go back to Vault, move the file into the safe folder, go on in the editor by its card.
- Smallest fix, one for all: where Vault stores an entry anew under other keys (Boxes.swap and the move across a border), ask the code before (codeFor(old)) and, if it has a note, note(v, code, new) after: note() already makes new keys when the folder is another one.
  The address then follows the file. For (c) also entryOf: takeIf { it.box === o.box } for notes that could not be renewed.

### Additions
- A1, why the race is really lost: the waiting editor is woken inside publishContentProviders (7391-7395), then Vault's main thread waits for updateOomAdjLocked over all processes. The editor's way (its own binder call, checkPermission, checkUriPermission with a lock of its own:
  UriGrantsManagerService 114, 1332) needs nothing the first one holds. The author's e2e has the case once ("a killed Vault takes the save as well"): lost, it reads "failed java.lang.NullPointerException"; the 14 rounds of kills count "the old version" as right, so they don't show it.
- A2, correction of the fix: only drop the `edit =` argument in openIn (DefaultApps.kt:169). WRITE has to stay on VIEW, else PDF apps that declare only VIEW could never save. A further effect of ACTION_EDIT on a plain tap: an app may open in its edit mode.
- A8: when nothing can go in (no room), the message comes twice at each unlock and the whole save is read twice (Unlock.kt:34 and VaultApp.kt:143 both deliver). Lengths: 352 112 + name, 389 121, 370 102, 388 99 + name.

### To tell Tj / README sentences that are not true any more (no bugs)
- README 17-18 "nothing is ever written out in the clear", "When Vault locks, an app it opened a file in can read no more of it"; 90-91 "does not lock while a ... document it opened is still in use" (files open "rw" are not counted, VaultProvider.openReads: Vault locks after 15 minutes),
  "after closing or locking, that app can read no more"; the text about encrypted folders ("Every byte of its files ... are locked"): a file of one that is edited lies in the clear, without a name, while it is open.
- A guest who finds an editor still open can change that one file without the PIN (goes in at the next unlock, the old version is deleted).
- The address of a file opened to be edited can be read again after each unlock, as long as that app's screen lives (in 1.3.0 it was dead after a lock).

### Checked and found right
- Modes and permissions: WRITE is asked for every mode with a "w", READ for the others (ContentProvider 585-598); nothing by "o:" can be deleted, renamed, listed or copied; made-up and long ids do no harm; getType without a permission says only the ending.
- While locked: "r", "rw", "wa" and thumbnails are refused, "w/wt/rwt" start empty, a question tells only the plain name, the type, and size and time of that app's own waiting save.
- Android's list of apps: per screen the first intent counts, started as Vault, so both permissions work (Android 10: ResolverListController 137-162, ActivityTaskManagerService 1365-1391; Android 16 read in a public copy of IntentResolver: ResolverListController 145-173, DisplayResolveInfo.startAsCaller).
- Taking READ back touches neither WRITE nor other files; no lasting permissions are given.
- Films, music, books: same addresses, flags and way as in 1.3.0; one look at a small file more.
- The seal of the waiting saves: one-time keys, head, address and "unfinished" bound; changed, cut or renamed ones are refused.
- Order of locks; the main thread never waits for STORE or for the edits' thread; exceptions on both new threads are caught; the viewer's listener is taken away in onPause.
- settle(): Android looks at closed files before each message (MessageQueue 336-365), so the order holds. Strictly there are some microseconds between that look and taking the message: "always" (Edits.kt:134) would be true with two posts one after the other.
- Start: two listings of small folders on the io thread; idle: nothing.
- After Vault is swiped away or killed, a save that was closed has 20 s of better standing (recent-provider), so storing it is not cut off by the freezer of newer Androids.
- (A9 on Android 16: killProcessesForRemovedTask 17014-17032 and OomAdjuster 3619-3622, the same with other words.)
- (A10, for the fix: not while a save of that address still waits, because note() makes new keys for another folder and the waiting one could not be opened any more: deliver it first.)
- (20 s: ActivityManagerConstants 87 on Android 10, 208 on Android 16; set only when the editor is in front at the close, ActivityManagerService 6637-6644.)

