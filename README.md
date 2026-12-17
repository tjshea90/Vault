# Vault

A small, private file vault for an Android 10 Go tablet (MT8168, 32-bit, 2 GB RAM). It works like a folder in a
file manager, and keeps what is inside out of sight of guests, the gallery and other file managers.

## How it hides files
- Everything is kept in **one folder you choose** on the tablet's storage. The stored files sit in a hidden
  `.data` folder inside it, each under a random name with no extension, with their **whole content scrambled**
  (AES-256-CTR) and the real name and folder sealed in the file's header (AES-GCM). `.nomedia` files keep the
  gallery and players out. A file manager shows the folder as empty; even with hidden files shown, it sees
  only meaningless files.
- Nothing can be read without the PIN or the recovery code: not the files, not their names, not the folder
  names, not the thumbnails (sealed too) and not the last folder you were in. Opening a file reads it through
  Vault, which unscrambles it on the fly: nothing is ever written out in the clear. When Vault locks, an app it
  opened a file in can read no more of it.
- Big movies still start and seek at once: unscrambling is done only for the part being read (measured speed is
  in Settings > About).
- Files saved by 1.0.3 had only their first 64 KB scrambled. From 1.0.4 they are re-scrambled whole in the
  background, one at a time (new copy written and checked first, then the old one removed). Settings > About
  says how many are left.
- Limits: someone with root on the tablet could try PINs without the wait; a guest can still delete the folder,
  so give it a dull name.

## Keeping files safe
- Every copy (into the vault, out of it, inside it) is written under a hidden temporary name, read back and
  checked, and only then given its real name; the original is removed only after that. A crash, a power cut or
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
- **Move files in:** the + button (files or a whole folder), or **Share → Move to Vault** from File Manager+,
  the gallery or any app. Each file is copied, read back and checked before the original is removed.
- **Use it like a folder:** list or grid, sort, search, breadcrumbs, long-press to select, then copy, move,
  rename, delete, details, open with, or move out of the vault.
- **Watch and read in place:** tap a movie or document; it opens in your usual player or reader, seekable.
- **From other apps:** while Vault is unlocked, the system file picker and Files app show a **Vault** place, so
  any app that uses the picker can open from it or save into it. It disappears when Vault locks.
- **Lock:** a PIN. Vault locks when the screen turns off, and when you leave it (right away by default; up to
  15 minutes in Settings). It does not lock while a movie or document it opened is still playing.

## Building
GitHub Actions builds every push: unit tests (including scramble, wipe, restore with the code only), the computer
recovery tool against the same files, the release APK, and on-device tests on an Android 10 emulator. A tag
`v1.2.3` (or "Run workflow" with a version) publishes the APK as a Release. No libraries ship in the APK.
