# Vault

A light, private file vault for an Android 10 Go tablet (MT8168, 32-bit, 2 GB RAM). It works like a folder in a
file manager, and keeps what is inside out of sight of guests, the gallery and other file managers.

## How it hides files
- Everything is kept in **one folder you choose** on the tablet's storage. Inside it, every file has a random
  name with no extension, the first 64 KB of each file is scrambled (AES-CTR), and the real name and folder are
  sealed in the file's header (AES-GCM). A `.nomedia` file keeps the gallery out. Another app sees only a folder
  of meaningless files.
- Opening a file reads it through Vault, which unscrambles it on the fly: nothing is ever written out in the
  clear. Big movies start and seek instantly, because only the first 64 KB needs unscrambling.
- This is hiding, not bank-grade security: it stops people browsing, not a determined expert with your PIN-less
  tablet and time. A guest can still delete the folder, so give it a dull name.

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
