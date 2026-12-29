# Encrypted folders with their own passwords (for 1.3.0)

Tj's order: see `HANDOFF.md` (2026-12-28). This file: design, findings, decisions, steps, reviews, test results. Read it before going on.
In the code an encrypted folder is called a **box** (`core/Box*.kt`); on the screen it is "encrypted folder".

## Steps (the first open one is the exact next step)
- [x] Work branch, Tj's order in the handoff, this file
- [x] Read the whole code; list every place where a name or content passes (section "Leaks")
- [x] Design and file format, written down here
- [x] Fresh cryptography review of the design; findings checked and settled (section "Design review"); this text is the design after it
- [x] Core (`core/`), JVM tests, PC recovery tool. Results: section "Test results"
- [x] App: screens, provider, search, previews, background work (written and type-checked)
- [x] Device tests, end-to-end tests (Android 10 and a new one), speed
- [x] Fresh review of the finished change (two agents); findings checked and fixed (section "Review of the finished change")
- [x] README, CLAUDE.md, CHECKPOINT, HANDOFF; release 1.3.0; it installs over 1.2.0 (end-to-end part `boxes`)

Local checks in a cloud session: Maven Central may answer 429; a Gradle init script in `~/.gradle/init.d` that points
`https://repo.maven.apache.org/maven2` to Google's official mirror `https://maven-central.storage-download.googleapis.com/maven2/` helps (not in the repo).

## What it must withstand
Attackers, strongest first:
1. Someone with a copy of the vault folder (another app with storage access, an SD card reader, a computer). They have every stored file, now or at
   several times, and can also change, swap, cut, or put back files.
2. The same, who also knows the vault's PIN or recovery code (or got the keys out of the app's private storage as root). Then **only the folder's
   password** protects the box. All strength claims are made for this case.
Not in scope: someone who controls the running, unlocked app (root while it is open, a keyboard or accessibility app that reads along, the screen), or an app Tj
opens a file with. Not hidden: that boxes exist, how many stored files they have and how big each is, and when they were changed on the disk.

## Keys
- `VK`: the vault's existing 256-bit key (`VaultKeys.enc`, from the 100-bit random recovery code). Subkeys by HMAC-SHA256(VK, label), as elsewhere in Vault.
- `BK`: 32 random bytes (SecureRandom) per box, made once, never changed. Only ever stored wrapped.
- Password bytes: Unicode NFC, UTF-8. No trimming. A new password needs at least 8 characters, may not be digits only (eight digits last about 19 hours on one graphics
  card) and may not begin or end with a space.
- A new password is typed twice, and the **second** entry must open the new record as read back from the disk (scrypt, unwrap, same BK) before the record counts, so before any source
  file or older record goes. That catches a typo and a wrong computation.
- `KEK = scrypt(password, salt = 32 random bytes, N = 2^15, r = 8, p = 3, 32 bytes)` (RFC 7914; one of OWASP's listed minimum settings, 32 MiB). RAR5 uses
  PBKDF2-HMAC-SHA256 with 32,768 rounds. Published hashcat numbers for one RTX 4090: RAR5 280,000 guesses/s; scrypt N=2^14 r=8 p=1 7,126/s, so
  about 1,200/s for ours (6 times the work): roughly 200 times slower to guess than RAR5 (236 with hashcat 6.2.6, 173 with 8.0.0).
  Why not Argon2id: Android has none, a pure Java one works in 64-bit steps, slow on the tablet's 32-bit system; scrypt's core is 32-bit.
  Android 10 has no public scrypt either: `core/Scrypt.kt` holds the RFC's algorithm (Salsa20/8, BlockMix, ROMix; its two one-round PBKDF2 steps through
  the platform's HmacSHA256), tested against the RFC's vectors, against Bouncy Castle and against OpenSSL (Python) with random input. The parameters are
  stored in the record (accepted range when reading: N 2^14..2^17, r = 8, p 1..16), so they can be raised later.
- From BK, by HKDF-SHA256 (RFC 5869, empty salt): `K_content = HKDF(BK, info "vault-box-4 content")`, `K_names = HKDF(BK, "vault-box-4 names")`,
  `K_open = HKDF(BK, "vault-box-4 open")` (32 bytes each).
- The password, KEK, BK and subkeys are never written anywhere open: not in settings, the index, logs, saved state or messages. In memory they live only while
  needed (password, KEK) or while the box is open (subkeys), and the arrays are overwritten afterwards (as far as Java allows: strings of the text box and copies inside
  the platform's ciphers can't be). **Every operation takes its own copy of the subkeys at its start and wipes that at its end**: locking wipes the box's own, never one that a write still
  uses (else a file could be sealed with a key of zeros). Out of memory during scrypt is said as such, never as "wrong password".

## Box record (file with a random stored name in `.data`, 4096 bytes, written once, never changed in place)
```
0    "TJVCKEY4"                       8
8    1, 0, 0, 0                       4   (version)
12   vault salt                      16   (as in every stored file, so a lost .vk can be rebuilt)
28   nonce                           12
40   AES-256-GCM(HMAC(VK,"vault-box-record"), nonce, body 4040 bytes, AAD = bytes 0..28)   4056
```
Body (fixed length, zero padded): box id 16 | generation 8 | state 1 | kdf id 1 (1 = scrypt) | log2 N 1 | r 1 | p 1 | kdf salt 32 |
wrap nonce 12 | AES-256-GCM(KEK, wrap nonce, BK, AAD = "vault-box-4 key" ‖ box id ‖ kdf id, log2 N, r, p ‖ kdf salt) 48 | path length 2 | path of the folder in the vault.
- So an outsider without VK can't even start guessing the password; with VK the password is guessed through scrypt.
- The outer seal tells a damaged record from a wrong password: outer opens, inner does not = wrong password.
- States: 0 normal, 2 encryption being turned off, 3 retired (deleted or turned off; its path is blank).
- Someone with VK can forge state, generation and path. So **turning off is never continued unasked**: "Turning encryption off was not finished. Finish, or keep it encrypted?"
- **Three copies** of the record, each its own file. A change (new password, new path, new state) first reads the records again under `OP_LOCK`, writes three new files with generation + 1 under temporary
  names, syncs, reads back (a new password: opened with its second entry), renames (the first rename is the moment it counts), syncs, and only then deletes the older generation. Loading takes the highest
  generation that opens; missing copies are written again; older generations are deleted only when the newest has at least two good copies. A record that can't be read is never deleted.
- **Retired records are never deleted** (12 KB per box): a wrong clock or a listing with an error can then never cost files their key. If stored files of that box turn up, the box comes back, locked.
- Two boxes with one path: the second is shown under a numbered name. Box files whose record is missing are counted and named as such, and never deleted.

## Stored file of a box, format v4 (files and sub-folders)
Three header blocks of 4096 bytes (k = 0, 1, 2), then the content segments. Each block holds everything needed to route and decrypt, so one destroyed block (a rename rewrites a whole
block in place) loses neither content nor, but for block 2, more than one name slot:
```
k*4096 + 0     "TJVCRYP4"                      8     the same 72 bytes in all three blocks
         8     4, 0, 0, 0                      4
         12    vault salt                     16
         28    routing nonce                  12
         40    AES-256-GCM(HMAC(VK,"vault-box-route"), routing nonce, box id, AAD = bytes 0..28 ‖ stream header)   32
         72    name slot (blocks 0 and 1; block 2: zeros and never rewritten)   1976
         2048  zeros
         4056  Tink stream header: 0x28 | stream salt 32 random bytes | nonce prefix 7 random bytes      40   (the same in all three)
12288  content segments
```
- **Content: exactly Google Tink's AES-GCM-HKDF streaming AEAD** (published, reviewed construction): HKDF-SHA256, 32-byte keys, ciphertext segments of 65,536 bytes, first segment
  offset 12248, input key `K_content`, associated data `"vault-box-4" ‖ box id`. File key = HKDF(K_content, salt = stream salt, info = associated data); nonce = prefix ‖ segment number (4 bytes)
  ‖ 1 for the last segment else 0; 16-byte tag per segment. Every file has its own key, so no nonce is ever used twice; a changed, moved, dropped or added segment and a cut-off
  file are noticed when read. From segment 1 on, segments start at multiples of 64 KiB in the file, so any place in a film is one aligned 64 KiB read away. The JVM
  tests read our files with Tink itself and the other way round (Tink is a test dependency only; nothing ships in the APK).
- A bad tag is an error (an exception), never a quiet end. The length sealed in the name slot must fit the stored length, else the file is reported as damaged. Conscrypt wants 65,536 bytes of room for a segment.
- **Name slots:** nonce 12 | AES-256-GCM(K_names, nonce, 1948 bytes, AAD = the block's bytes 0..72 ‖ block number ‖ stream header). Plain text: sequence 8 | kind 1 (0 file, 1 folder) | modified 8 | content length 8 |
  path length 2 | path inside the box | zeros. Always the same length, so the length of a name does not show. A rename writes the slot that is older (sequence + 1), syncs, reads back; a write cut off
  leaves the other slot whole. The higher sequence that opens wins. Both unreadable: the content is still there ("Recovered files/<stored name>" inside the box).
- The path is relative to the box, so renaming or moving the box, or a folder above it, touches only the record.
- A sub-folder is a file of the same kind with empty content, so it looks like an empty file from outside.
- Write order for a new file: temporary name; 12288 zero bytes; segments; sync; header; sync; read back whole (tags, CRC-32 and length against the source); rename; sync. Only then may the source go.
- Changing the content always writes a new stored file (new salt, new key).

Known limits, to be told: the box's own name and the folders above it are readable with the PIN; how many files there are and the exact size of each show from outside (a known file can be recognised by its
size; RAR shows only the total); someone who can write to the vault folder can delete a stored file or put an older copy of it back, unnoticed (as with any encrypted file). After a password change, a
copy of the storage made before can still be opened with the old password, and then also gives the key of files added later: with a leaked password, make a new encrypted folder and move the files.
**Old copies on the chip:** encrypting a folder that already has files deletes their old stored copies (light scrambling: the middle of a big file is open), but the chip may keep those bytes in spare blocks until it reuses them. On the
tablet's own storage only a lab, or someone with root, might get at them; on an SD card ordinary undelete tools can. The same is true of the original that was moved in. Overwriting first does not
help reliably on flash storage and costs a second full write, so Vault does not pretend to.

## Safe order of the big operations
Rule for all: the new copy is written, synced, read back and checked before the old one is removed; every cut leaves each file readable at least once.
- **New encrypted folder:** the record only.
- **Encrypt an existing folder:** (1) record; (2) sub-folders and files one by one: box copy, then the normal stored file is deleted. There is no "encrypting" state: a normal stored file under a box's path
  says it. Cut off anywhere: the box is shown as "not finished"; opening it (password) goes on. A normal file and a box file with the same path, size and date, and the same content, are one file whose old copy
  was not removed yet: then only the old one is removed.
- **Turn encryption off:** record with state 2; files one by one the other way round; when a fresh listing shows no stored file of the box any more, a normal folder record, then the box's record is retired.
- **Change password:** old password proven, BK wrapped anew under a new salt, new record generation. No file is touched.
- **Move or copy across the border** (normal to box, box to normal, box to box): copy, check, then (move) delete the source. Inside one box a move only writes name slots.
- **Move in from the tablet:** a file can't be renamed into a box; it is copied, encrypted, checked, then the original is deleted.
- Normal stored files that sit under a box's path (unfinished work) are "pending": hidden while the box is locked and counted on its row; shown when open.
- While a box is unfinished: no renaming, moving or adding in it, and no renaming or moving of it or a folder above it. Opening, moving out, deleting and finishing work.
- Not possible, on purpose: a box inside a box; encrypting the vault's top; copying a whole box (its files can be copied); moving a locked box into another box.
- Deleting a box works locked too (a forgotten password must not hold the space for ever) after a clear warning. `Vault.delete` refuses **any** path with a box at or below it, open or locked, unless told so expressly; other
  apps (the storage provider) never can, and such folders are not offered for deletion there. Pending normal files of a deleted box stay, as normal files.
- After "Move out" a box is only removed when a fresh listing shows no stored file of it.
- The inbox never fills a box: a folder of the same name becomes "Name (2)".
- Copying inside a box encrypts anew (a copy of the stored bytes would show that two files are equal).
- "Move everything out" leaves locked boxes alone and says so.

## Leaks: every place a name or content passes, and what is done
| Place | For a box |
|---|---|
| Sealed name list `no_backup/index.bin` (key: VK) | only stored name, length, date and box id; never a path inside a box |
| Last folder in the settings, folder in the saved state (sealed with VK) | cut at the box: the folder above it |
| Search, folder lists, counts | a locked box's files are not in the index at all; search says that locked folders are not searched; the count shown in the system picker leaves boxes out |
| Previews (memory only) | dropped when the box or Vault locks; none kept for a file whose box is closed |
| Vault's place in the system file picker | boxes are never shown there, open or not, and never reachable by its addresses: Android's own Files app writes the folders it showed to its database |
| Files opened in another app (`o:` addresses) | as for all files: plain name, address made with `K_open`; stops working when the box or Vault locks |
| Viewer: path and neighbours in its intent and saved state (system memory) | handed over inside the app instead |
| Import picker's title in its intent | the box's own name, never a sub-folder's |
| Code that takes "not v3" for "old" (`upgradeOne`, `writeName`, `copyFile`, `scramblerFor`, `checkContent`, `load`) | box files never get there; each refuses an unknown format |
| Clean-up on close | only ever the app's cache; nothing of a box is there |
| Export: empty-looking folder deleted after "Move out" | a locked box is refused, never taken for an empty folder |
| Inbox: stored files lying in the vault folder itself count as Tj's unless known | the new magics are known there too |
| Keyboard, autofill, screenshots | password box: no learning, no autofill, secure window |
| Report of a job that ended after the lock (shown after the PIN) | a job that touched a box reports numbers only, no names |
| Locking only the box | clip, search results, previews and addresses given out are dropped |
| Note of a move out under way (`no_backup/parts`) | holds the path of the open copy being written, which itself lies there; gone when it is finished |
| Error texts and log | no names of a box's files in exceptions that can reach the log |
| Recovery tool | asks for each box's password; names what it could not open and ends with an error code then |

## In the app
- Folder's menu: "Encrypt…", or for a box "Lock", "Change password", "Turn off encryption". + menu: "New encrypted folder".
- Before the first one: a page in plain words (a forgotten password can't be reset by anyone, the recovery code does not help; a short one can be guessed; what still shows; a copy elsewhere first).
  The two sentences about forgetting and guessing stand in every "set a password" window.
- A tap on a locked box asks for its password. Boxes lock when Vault locks, or with "Lock".
- Leaving a box: "These files will no longer be protected by the folder's password" before a move or copy out of it.

## Design review (2026-12-28, fresh agent, Opus at max effort)
Verdict: the encryption is sound and the content format is Tink's; "do not build it as written", because rules around it could open or lose a whole box. Each point was checked in the code; all were taken over:
1. HIGH: state "decrypting" could be forged with VK, and the app would have continued by itself. Now asked. 2. HIGH: nothing proved a new password before the originals went. Now typed twice and proven from the disk.
3. HIGH: wiping keys at the lock while a job writes could seal a file with a zero key. Each operation has its own copy. 4. HIGH: deletes that take a box unseen (system Files app, move out, pending files). Express flag.
5. MEDIUM: the only salt stood in the block every rename rewrites. Three blocks now. 6. MEDIUM: the 30-day clean-up of retired records was the only way to lose a last key; equal generations. Never deleted; read again under the lock.
7. MEDIUM: more code takes "not v3" for "old" (`writeName` would have destroyed both names). 8. MEDIUM: the inbox could fill a box with light files. 9. LOW: temporaries, copies, cut-off files, a lost `.vk` with only boxes left, room for a segment
in Conscrypt, `maxmem` in Python, damaged films in the computer tool. 10. LOW: four more leak rows. 11. LOW: things to tell Tj. Cut on its advice: "created"/"written" fields, the "encrypting" state, scrypt above 2^17.
Tried by the reviewer and found good: no faster test of a password than scrypt plus one GCM; nonces; key commitment does not matter here; 40,000 modelled runs with cuts, partial listings, clock jumps and two Vault objects.

## Review of the finished change (2026-12-28, two fresh agents, Opus at max effort)
One on lost or damaged files, one on leaks, screens and regressions. **No way found in which the app as it runs loses or damages a file** (about 17,000 runs
with a second operation started in the middle of another, 1.2.0's own code let loose on a vault with boxes, a 4.3 GB file, 198 cut-off vaults through the PC tool), and
nothing different outside boxes (1,150 random runs of 45 steps against 1.2.0's core gave the same answers). Each point below was checked in the code first; tests: `BoxReviewTest`.
1. While a folder that HOLDS a box was renamed or moved, the box had its new place at once and its files' entries only at the end: until then other apps could find
   names, a lock left them in the search, and what was added went in the light way. Now record first, then box and entries in one step (`moveTo`); a job that was meant for a box
   goes there or nowhere (`into`).
2. Encrypt pressed while a rename of that folder still ran: an empty box, and Tj told "encrypted". The folder is looked at again when the password is ready.
3. A normal picture opened from a search handed paths of box files to Android (viewer's neighbours). Now a number, as for box files.
4. Words: deleting an unfinished box said "everything is removed" (what was not encrypted yet stays); "goes on by itself" for turning off (it asks); details said "Encrypted" for a file that is not yet; an old
   copy with the old password also opens files added after a change of the password. All said right now.
5. A move into a box that is refused half-way (all looked at first now); a stopped move said "0 files"; a report after "Move out" took an emptied box for a locked one (`gone`).
6. Password window: "Done" pressed twice ran the step twice; two taps opened two windows; after a wrong password new letters were added to the old ones; the message was hidden by the keyboard in landscape; Cancel at the last
   moment was not honoured; screen readers read the label instead of the typed text.
7. Lock of one box: all previews go now (also those made before its files were encrypted). An address given out for a file before it was encrypted does not come alive again.
8. Core, rare: two Vault objects could each remove one copy (can't overlap today); equal generations when a password change met a rename; one file that did not fit stopped all smaller ones; a damaged copy hid the good
   one; an old copy that could not be deleted kept "turn off" from ending until the vault was opened again; a box claiming a normal folder's number; a cut-off copy of a retired box stayed for ever.
9. PC tool: one unreadable sector at the start of any file ended it (a regression, 1.2.0's went on); the last whole part of a file cut off at a 64 KB border was lost. Android 10 with an SD card: an original that can't be deleted
   by its path is now deleted through the picker's address, as for normal folders.
Third look, at the fixes alone (fresh agent, 2026-12-29; 14,632 runs of moves with locks, adds and errors in between, 2,100 runs of going on after failed steps): the core holds. Four points, all fixed:
a. **Serious, made by fix 1:** with an encrypted folder open, adding files to a normal folder above it (the top of the vault, say) was refused: `Transfers` took the first box "touched" for the one meant. Now `Job.into` is exactly the box the
   target is in. No test had filled a job as the screen does; `whatWasPickedForALockedFolder...` does now, and the reviewer's harness ran the real `Transfers` on the corrected code: all targets right.
b. A folder renamed while "Move ... into Private?" was on the screen: the box found for the question is handed on, not looked up again by its path. c. The second of two password windows in a row was swallowed (`asking`). d. PC tool: an unreadable block in
   a header left the file out although the other two blocks were whole, or ended the tool.
Not changed: an app that has a normal file open while its folder gets encrypted can read that one on until Vault locks.

## Test results
Core, on a computer (JVM), 2026-12-28. Run them: `cd tools/localcheck && gradle test` (or `./gradlew testDebugUnitTest` in CI).
- `BoxFormatTest` (19): scrypt = RFC 7914 and Bouncy Castle (also at Vault's own setting); HKDF = Bouncy Castle; Google Tink 1.18.0 reads what Vault
  writes and Vault reads what Tink writes, at 17 sizes around every border; any flipped bit, swapped, cut or foreign segment is an error, never wrong
  bytes; a rename cut off at any byte leaves the old or the new name.
- `BoxCutTest` and its three sisters (19 operations): cut off at every step on the disk (killed, four kinds of power cut), one failing step, full disk, cut
  once more while going on. Nothing lost, nothing wrong, and work that is gone on with ends as if nothing had happened. That these tests notice a missing
  sync was checked by taking three syncs out (each was found).
- `BoxFuzzTest`: random mixes of 25 operations with cuts and errors: 1,600 runs without a loss (120 in every normal run: `-Dvault.fuzz=N -Dvault.fuzzFrom=N`);
  one thread writing while another locks and opens the folder and a third reads.
- `BoxTest` (28): the everyday way, what is refused, locking in mid-work, no name or content in the raw storage nor for someone with the vault's key, normal
  files byte for byte and date for date untouched, lost and damaged records, blocks and names.
- PC tool: fixture with three encrypted folders, right with and without the key file; without passwords it restores the rest, names what it did not open, exit 2.
- `BoxReviewTest` (15): every point of the reviews of the finished change that a test can prove. With the fixes taken out again, each test noticed.
- After the fixes: all 142 JVM tests, 1,600 more random runs (seeds from 9000), the reviewer's 4,302 runs of two things at once (nothing beside the folder it was meant for).
On an emulator with Android 10 (x86, 2 GB, 96 MB for an app), real `EncryptedFoldersTest` (11), `SafStoreTest` (storage framework, 6) and all older device tests pass, 2026-12-29.
Speed there (a fast computer; the tablet is slower, its own numbers stand in Vault under Settings > About): password step 0.22 s; opening a folder with 310 files 0.27 s;
in and checked 120 to 144 MB/s (normal 293 to 298); out 351 to 383 MB/s (normal 867 to 900); a jump in a big file 0.13 ms. Memory of the password step: 32 MB for its duration.
End to end with the real APKs (`tools/clean_close/e2e.py`, part `boxes`: a vault of 1.2.0 with 240 files, updated; 61 papers and a film encrypted), 2026-12-29:
Android 16: the update changed no stored byte; Vault killed 6 times in the middle of encrypting, every file outside the same each time, all 301 files back byte for byte with the PC tool; without the password it
names the folder and restores the other 240; no name or content of the folder in the raw vault folder nor anywhere else on the device after the lock (files, databases, logs, recent apps, permissions); the film
plays in VLC. Outside encrypted folders, 1.2.0 / this version / this version with a locked folder in the vault: start 1983 / 1766 / 1725 ms, open 3.40 / 3.27 / 3.29 s, Vault's processor time
6080 / 6100 / 6080 ms, memory 42 / 46 / 46 MB (single values 27 to 54 in each), 20 s in the background 0 / 0 / 0 ms. Android 10: 857 / 835 ms, 0.59 / 0.55 s, 9320 / 8950 ms, 40 / 41 MB, 10 / 0 ms.
Android 10, the same (two runs, both clean): 6 kills, all 301 files back; film in VLC; start 890 / 895 / 851 ms and 885 / 830 / 676 ms, open 0.64 / 0.76 / 0.93 s and 0.57 / 0.95 / 0.52 s, memory 40 / 41 / 41 and 41 / 45 / 42 MB; a folder open 32 MB.
One earlier run on Android 10 stopped without a word at the film until its 45 minutes were over; two repeats passed, and another machine hung the same way before Android had even started, so it is put down to GitHub's machines.
`use` on Android 16 passed on 2026-12-28 with the code of 2b4b41d; two later runs broke off while the OLD version was used, because the emulator's own System UI hung.
**Final code (d982cfc, app code = 7a0ceb9; 2026-12-29, runs 52439163729 and 52439835937):** all 58 device tests on Android 10 pass. End to end: `boxes`, `use`, `kill`, `vlc` on Android 10 and `use`, `kill` on Android 16 clean.
`boxes` 29: 6 kills, all 301 files back; outside: start 471 (1.2.0) / 468 (nothing encrypted) / 428 ms (with a locked encrypted folder), open 0.41 / 0.73 / 0.40 s, memory 41 / 45 MB, background 10 / 10 / 10 ms in 20 s; an encrypted folder open 36 MB.
`vlc` 36 (twice) and `boxes` 36 failed one and the same check, everything else in them passed (6 kills, all 301 files back; start 652 / 656 ms, memory 51 / 41 MB): VLC's **very first** start on the Android 16 emulator was still loading (its spinning
cone in the picture) when the test stopped waiting, and played seconds later and in all 6 later rounds. Not the app: the code that opens and serves files is the same as in the runs that passed the evening before, and there it had also been a matter of one
or two seconds (from the choice of VLC to playing: up to 39 s then, over 39 and 41 s now). The test now waits up to 60 s and says how long it took.
Repeated with that (runs 52444252989, 52445970655): `boxes` 36 and `vlc` 36 clean; the film played 20 s and 56 s after VLC's first screens. Because 56 s is long, the new part `first` measures 1.2.0 and the new version on ONE device, VLC's data wiped
before each start: Android 10 (run 52450783690) 1.2.0 14 s [16, 14, 14, 14, 14], new 15 s [15, 15, 15, 14, 14]; Android 16 (run 52452485744) 1.2.0 64 s [68, 62, 66, 63, 64], new 62 s [62, 61, 58, 66, 66]: the same.
Found there: 77 MB right after a password, because Android had not taken the password step's 32 MB back; now Vault gives them back at once.
The plain Android 10 emulator gives an app 16 MB, less than Android 10 allows on a tablet (48 to 96): the password step fails there with "Not enough memory"; CI sets 96 (`tools/emulator_heap.sh`).
Found by them and fixed: a delete that failed half-way still listed deleted files; a record or folder counted before its name was surely on the disk; an
encrypted file whose first block is destroyed was not recognised; a file or folder finished while its folder was being locked could have been listed.
