# Encrypted folders with their own passwords (for 1.3.0)

Tj's order: see `HANDOFF.md` (2026-12-28). This file: design, findings, decisions, steps, reviews, test results. Read it before going on.
In the code an encrypted folder is called a **box** (`core/Box*.kt`); on the screen it is "encrypted folder".

## Steps (the first open one is the exact next step)
- [x] Work branch, Tj's order in the handoff, this file
- [x] Read the whole code; list every place where a name or content passes (section "Leaks")
- [x] Design and file format, written down here (draft 1)
- [ ] Fresh cryptography review of the design; findings checked and settled
- [ ] Core (`core/`), JVM tests, PC recovery tool
- [ ] App: screens, provider, search, previews, background work
- [ ] Device tests, end-to-end tests (Android 10 and a new one), speed
- [ ] Fresh review of the finished change; findings checked and fixed
- [ ] README, CLAUDE.md, CHECKPOINT, HANDOFF; release 1.3.0; check it installs over 1.2.0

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
- Password bytes: Unicode NFC, UTF-8. No trimming. A new password needs at least 8 characters and may not begin or end with a space.
- `KEK = scrypt(password, salt = 32 random bytes, N = 2^15, r = 8, p = 3, 32 bytes)` (RFC 7914; one of OWASP's listed minimum settings, 32 MiB). RAR5 uses
  PBKDF2-HMAC-SHA256 with 32,768 rounds. Published hashcat numbers for one RTX 4090: RAR5 280,000 guesses/s; scrypt N=2^14 r=8 p=1 7,126/s, so
  about 1,200/s for ours (6 times the work): some 230 times slower to guess than RAR5.
  Why not Argon2id: Android has none, a pure Java one works in 64-bit steps, slow on the tablet's 32-bit system; scrypt's core is 32-bit.
  Android 10 has no public scrypt either: `core/Scrypt.kt` holds the RFC's algorithm (Salsa20/8, BlockMix, ROMix; its two one-round PBKDF2 steps through
  the platform's HmacSHA256), tested against the RFC's vectors, against Bouncy Castle and against OpenSSL (Python) with random input. The parameters are
  stored in the record (accepted range when reading: N 2^14..2^20, r = 8, p 1..16), so they can be raised later.
- From BK, by HKDF-SHA256 (RFC 5869, empty salt): `K_content = HKDF(BK, info "vault-box-4 content")`, `K_names = HKDF(BK, "vault-box-4 names")`,
  `K_open = HKDF(BK, "vault-box-4 open")` (32 bytes each).
- The password, KEK, BK and subkeys are never written anywhere open: not in settings, the index, logs, saved state or messages. In memory they live only while
  needed (password, KEK) or while the box is open (subkeys), and the arrays are overwritten afterwards (as far as Java allows: strings of the text box and copies inside
  the platform's ciphers can't be).

## Box record (file with a random stored name in `.data`, 4096 bytes, written once, never changed in place)
```
0    "TJVCKEY4"                       8
8    1, 0, 0, 0                       4   (version)
12   vault salt                      16   (as in every stored file, so a lost .vk can be rebuilt)
28   nonce                           12
40   AES-256-GCM(HMAC(VK,"vault-box-record"), nonce, body 4040 bytes, AAD = bytes 0..28)   4056
```
Body (fixed length, zero padded): box id 16 | generation 8 | state 1 | created ms 8 | written ms 8 | kdf id 1 (1 = scrypt) | log2 N 1 | r 1 | p 1 | kdf salt 32 |
wrap nonce 12 | AES-256-GCM(KEK, wrap nonce, BK, AAD = "vault-box-4 key" ‖ box id ‖ kdf id, log2 N, r, p ‖ kdf salt) 48 | path length 2 | path of the folder in the vault.
- So an outsider without VK can't even start guessing the password; with VK the password is guessed through scrypt.
- The outer seal tells a damaged record from a wrong password: outer opens, inner does not = wrong password.
- States: 0 ready, 1 encrypting (normal files under its path are still to be encrypted), 2 decrypting, 3 retired (deleted or turned off).
- **Three copies** of the record, each its own file. A change (new password, new path, new state) writes three new files with generation + 1 under temporary names, syncs,
  reads back, renames (the first rename is the moment it counts), syncs, and only then deletes the older generation. Loading takes the highest generation that opens; missing
  copies are written again; older generations are deleted only when the newest has at least two good copies.
- Retired records are kept 30 days. If stored files of that box still turn up, the box comes back (locked), so a listing that missed files never costs them their key.

## Stored file of a box, format v4 (files and sub-folders)
```
0     "TJVCRYP4"                      8
8     4, 0, 0, 0                      4
12    vault salt                     16
28    routing nonce                  12
40    AES-256-GCM(HMAC(VK,"vault-box-route"), routing nonce, box id, AAD = bytes 0..28 ‖ 4056..4096)   32
72    name slot A                  1976
2048  name slot B                  1976
4024  zero                           32
4056  Tink stream header: 0x28 | stream salt 32 random bytes | nonce prefix 7 random bytes      40
4096  content segments
```
- **Content: exactly Google Tink's AES-GCM-HKDF streaming AEAD** (published, reviewed construction): HKDF-SHA256, 32-byte keys, ciphertext segments of 65,536 bytes, first segment
  offset 4056, input key `K_content`, associated data `"vault-box-4" ‖ box id`. File key = HKDF(K_content, salt = stream salt, info = associated data); nonce = prefix ‖ segment number (4 bytes)
  ‖ 1 for the last segment else 0; 16-byte tag per segment. Every file has its own key, so no nonce is ever used twice; a changed, moved, dropped or added segment and a cut-off
  file are noticed when read. From segment 1 on, segments start at multiples of 64 KiB in the file, so any place in a film is one aligned 64 KiB read away. The JVM
  tests read our files with Tink itself and the other way round (Tink is a test dependency only; nothing ships in the APK).
- **Name slots:** nonce 12 | AES-256-GCM(K_names, nonce, 1948 bytes, AAD = bytes 0..72 ‖ slot letter ‖ bytes 4056..4096). Plain text: sequence 8 | kind 1 (0 file, 1 folder) | modified 8 | content length 8 |
  path length 2 | path inside the box | zeros. Always the same length, so the length of a name does not show. A rename writes the slot that is older (sequence + 1), syncs, reads back; a write cut off
  leaves the other slot whole. The higher sequence that opens wins. Both unreadable: the content is still there ("Recovered files/<stored name>" inside the box).
- The path is relative to the box, so renaming or moving the box, or a folder above it, touches only the record.
- A sub-folder is a file of the same kind with empty content, so it looks like an empty file from outside.
- Write order for a new file: temporary name; 4096 zero bytes; segments; sync; header; sync; read back whole (tags, CRC-32 and length against the source); rename; sync. Only then may the source go.
- Changing the content always writes a new stored file (new salt, new key).

Known limits, to be told: someone who can write to the vault folder can delete a stored file or put an older copy of it back, unnoticed (as with any encrypted file). After a password change, a
copy of the storage made before can still be opened with the old password, and then also gives the key of files added later. Old open copies may stay in the chip's spare blocks (below).

## Safe order of the big operations
Rule for all: the new copy is written, synced, read back and checked before the old one is removed; every cut leaves each file readable at least once.
- **New encrypted folder:** the record only.
- **Encrypt an existing folder:** (1) record, state encrypting; (2) sub-folders and files one by one: box copy, then the normal stored file is deleted; (3) state ready. Cut off anywhere: the box is shown as "not finished";
  opening it (password) goes on. A normal file and a box file with the same path, size and date, and the same content, are one file whose old copy was not removed yet: then only the old one is removed.
- **Turn encryption off:** the same the other way round (state decrypting), then a normal folder record, then the box's record is retired.
- **Change password:** old password proven, BK wrapped anew under a new salt, new record generation. No file is touched.
- **Move or copy across the border** (normal to box, box to normal, box to box): copy, check, then (move) delete the source. Inside one box a move only writes name slots.
- **Move in from the tablet:** a file can't be renamed into a box; it is copied, encrypted, checked, then the original is deleted.
- Normal stored files that sit under a box's path (unfinished work) are "pending": hidden while the box is locked and counted on its row; shown when open.
- While a box is unfinished: no renaming, moving or adding in it, and no renaming or moving of it or a folder above it. Opening, moving out, deleting and finishing work.
- Not possible, on purpose: a box inside a box; encrypting the vault's top; copying a whole box (its files can be copied); moving a locked box into another box.
- Deleting a box works locked too (a forgotten password must not hold the space for ever) after a clear warning: `Vault.delete` refuses a locked box unless told so expressly.
- "Move everything out" leaves locked boxes alone and says so.

## Leaks: every place a name or content passes, and what is done
| Place | For a box |
|---|---|
| Sealed name list `no_backup/index.bin` (key: VK) | only stored name, length, date and box id; never a path inside a box |
| Last folder in the settings, folder in the saved state (sealed with VK) | cut at the box: the folder above it |
| Search, folder lists, counts | a locked box's files are not in the index at all; search says that locked folders are not searched |
| Previews (memory only) | dropped when the box or Vault locks; none kept for a file whose box is closed |
| Vault's place in the system file picker | boxes are never shown there, open or not, and never reachable by its addresses: Android's own Files app writes the folders it showed to its database |
| Files opened in another app (`o:` addresses) | as for all files: plain name, address made with `K_open`; stops working when the box or Vault locks |
| Viewer: path and neighbours in its intent and saved state (system memory) | handed over inside the app instead |
| Import picker's title in its intent | the box's own name, never a sub-folder's |
| Background upkeep (`upgradeOne`: everything that is "not v3" is re-stored as v3!) | only formats 1 and 2, never 4 |
| Clean-up on close | only ever the app's cache; nothing of a box is there |
| Export: empty-looking folder deleted after "Move out" | a locked box is refused, never taken for an empty folder |
| Inbox: stored files lying in the vault folder itself count as Tj's unless known | the new magics are known there too |
| Keyboard, autofill, screenshots | password box: no learning, no autofill, secure window |
| Error texts and log | no names of a box's files in exceptions that can reach the log |
| Recovery tool | asks for each box's password; names what it could not open and ends with an error code then |

## In the app
- Folder's menu: "Encrypt…", or for a box "Lock", "Change password", "Turn off encryption". + menu: "New encrypted folder".
- Before the first one: a page in plain words (a forgotten password can't be reset by anyone, the recovery code does not help; a short one can be guessed; what still shows; a copy elsewhere first).
  The two sentences about forgetting and guessing stand in every "set a password" window.
- A tap on a locked box asks for its password. Boxes lock when Vault locks, or with "Lock".
- Leaving a box: "These files will no longer be protected by the folder's password" before a move or copy out of it.
