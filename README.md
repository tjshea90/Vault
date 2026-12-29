# Vault

A small, private file vault for an Android 10 Go tablet (MT8168, 32-bit, 2 GB RAM). It works like a folder in a
file manager, and keeps what is inside out of sight of guests, the gallery and other file managers.

## How it hides files
- Everything is kept in **one folder you choose** on the tablet's storage. The stored files sit in a hidden
  `.data` folder inside it, each under a random name with no extension. `.nomedia` files keep the gallery and
  players out. A file manager shows the folder as empty; even with hidden files shown, it sees only meaningless
  files.
- **Light scrambling (1.1.0):** the real name and folder of every file are sealed (AES-GCM) in a footer at the end
  of the stored file, and the first 1 MB and last 256 KB of its content are scrambled with a per-file key. That is
  enough that nothing can be opened, previewed or recognised (pictures, films, documents and archives all need
  their start or end), and it costs almost nothing: the tablet unscrambles at most 1.25 MB per file and reads the
  rest as it is. The goal is hiding from file managers, the gallery and guests, not strong encryption: someone
  with a computer and skill could read the middle of a large file. For strong encryption see "Encrypted folders".
- Opening a file reads it through Vault, which unscrambles on the fly: nothing is ever written out in the clear.
  When Vault locks, an app it opened a file in can read no more of it.
- Files saved by 1.0.3 and 1.0.4 still open. They are re-stored in the light format in the background, one at a
  time (new copy written and checked first, then the old one removed), so they open as fast as new ones.
- **Nothing is left behind (1.2.0).** Previews are kept in memory only and are gone when Vault locks. Closing Vault or
  swiping it out of the recent apps locks it and cleans up at once, also while another app is playing something from it.
  Other apps never get a real name or folder: they see an address without a name and a plain title such as
  "Video 3f9a.mp4". The clean-up only ever touches Vault's own cache folder, never the vault. A half-written copy of a
  move out that was cut off is removed at the next start, only while the vault still has the file.
- What Vault can't clean: what other apps keep themselves (VLC has "Incognito mode" in its menu and "Playback history"
  in its settings), text you copied, and files you moved out.
- Limits: someone with root on the tablet could try PINs without the wait; a guest can still delete the folder,
  so give it a dull name.

## Encrypted folders (1.3.0)
Any folder in the vault can get **a password of its own** and strong encryption, comparable to a RAR archive with encrypted
names. Everything outside such folders stays exactly as described above.
- **Make one:** long-press a folder > ⋮ > **Encrypt with a password…**, or + > **New encrypted folder**. Folders may share a
  password or have different ones. Tap it and type the password to open it; then it works like any other folder. It locks
  when Vault locks, or with ⋮ > **Lock this folder**. The long-press menu also has **Change password** and **Turn off encryption**.
- **What it does:** every byte of each file and every file and folder name in it is encrypted with AES-256 (AES-GCM, so
  changed or damaged data is noticed and never shown as right). Nothing is compressed. Files are decrypted only while they are
  read, 64 KB at a time, so films start and seek at once, and nothing is written out decrypted.
- **If you forget the password, the files are gone.** Nobody can reset it and the recovery code does not help. A short password
  can be guessed by someone with a copy of the storage: use a long one (four or five random words), not a PIN. The
  password step is slow on purpose (scrypt).
- **What still shows without the password:** that the folder is there, its own name, how many files it has and about how big
  each is. Someone with the tablet can also delete the folder.
- **What Vault can't take back:** old copies of files that were in the vault or on the tablet before they were encrypted can stay on the
  storage chip until that space is used again, and an app that opened a file may keep a copy of its own.
- Encrypting a folder writes each file anew and checks it before the old copy goes; stopped or cut off at any moment, it
  goes on when you open the folder the next time. Moving files in or out of it does the same, so big films take a while.
- On a computer, the recovery tool asks for each folder's password (or `--passwords FILE`, one per line).

## Keeping files safe
- Every copy (into the vault, out of it, inside it) is written under a hidden temporary name, read back and
  checked, and only then given its real name; the original is removed only after that.
- A file **moved in** by renaming is never copied: a sealed note is written first, the file is renamed into the
  hidden folder, a backup of its scrambled start and end is appended, then the scrambling is done in place and
  the backup dropped. A crash or power cut at any moment is finished the next time Vault opens (or by the computer
  tool), from the backup or from the start; nothing is ever scrambled twice or cut short. A crash, a power cut or
  a full disk leaves the original whole, and the unfinished copy is cleaned up later.
- Renames and moves rewrite only the sealed name. If even that is cut off, the content is kept and the file
  comes back under its last known name, or in **Recovered files**.
- A damaged or missing key file is rebuilt from the stored files when you open the vault.

## Getting your files back
- **Forgot the PIN, or the app was removed or broke:** install Vault again, choose **I have a recovery code**,
  pick the same folder, type the 20-character code. Every file comes back as it was.
- **On a computer, without the app:** copy the vault folder off the tablet, then
  `pip install cryptography` and `python3 tools/recover_vault.py VAULT_FOLDER CODE OUTPUT_FOLDER`.
- The recovery code is shown once at setup (and again in Settings, behind the PIN). Write it on paper.

## Using it
- **Faster storage access (asked once):** let Vault use the tablet's files directly. Then whole folders can be
  added, files move in **instantly** (they are renamed into the vault, not copied: a 4 GB film takes as long as a
  photo), and everything lists and opens faster. Without it Vault still works through the file picker, copying.
- **Add files and folders:** the + button opens Vault's own picker of the tablet's storage: tick files and whole
  folders (with everything inside), then **Move into Vault** (or **Copy in**). Folders keep their structure.
- **With File Manager+:** move (or copy) files or whole folders into the vault's folder, the dull-named one you
  picked. The next time Vault opens, it hides them, keeping their folders. Something still being copied there waits
  a minute and is hidden after. Vault asks the first time.
- **From another app:** "Add from another app" (File Manager+'s picker, files only), or **Share → Move to Vault**.
  With storage access these are moved in instantly too when the file is on the tablet's own storage.
- **Use it like a folder:** list or grid, sort, search, breadcrumbs, long-press to select, then copy, move,
  rename, delete, details, open with, or move out of the vault.
- **Watch and read in place:** tap a movie or document; it opens at once, seekable.
- **Default apps (1.2.0):** ⋮ > **Settings** > **Default apps**: choose per kind of file (videos, music, pictures, PDF, text,
  documents, books, archives, other) what a tap opens it with: Vault's own viewer, "Ask me each time" or an app, for
  example VLC for all videos. **Open with** still asks each time.
- **From other apps:** while Vault is unlocked, the system file picker and Files app show a **Vault** place. Other apps can open
  files there and save whole new versions; a save that fails or writes nothing keeps the old copy.
- **Lock:** a PIN. Vault locks when the screen turns off, and when you leave it (right away by default; up to
  15 minutes in Settings). Closing it or swiping it away always locks at once. If you only go to another app, it does
  not lock while a movie or document it opened is still in use; after closing or locking, that app can read no more.

## Building
GitHub Actions builds every push: unit tests (including scramble, wipe, restore with the code only), the computer
recovery tool against the same files, the release APK, and on-device tests on an Android 10 emulator. A tag
`v1.2.3` (or "Run workflow" with a version) publishes the APK as a Release. No libraries ship in the APK.
