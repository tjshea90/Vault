# Vault — working agreement

Tj's vault app for his Android 10 Go tablet (MT8168, armv7 32-bit, 2 GB RAM, Mali GPU). **No ADB ever** on
that tablet: everything is tested in CI (unit tests, an Android 10 x86 emulator), and Tj installs the APK from
the GitHub Release. Separate from the novig / Vigilant projects; nothing here touches them.

## Decided
- Framework views only, no AndroidX/Material in the APK (size, start time on Go). Kotlin, minSdk 29,
  targetSdk/compileSdk 36, AGP 8.13.2, Kotlin 2.3.10, Gradle 8.14.3.
- Storage: one copy of every file in a folder Tj picks through SAF (survives uninstall). Stored files in its
  hidden `.data` subfolder (1.0.4+; 1.0.3 kept them in the folder itself, still read and moved in the
  background). Random 20-hex names, 2048-byte header with the path sealed by AES-GCM. Format v2 (1.0.4+):
  header byte 9 = 1, metadata "v2", whole content XOR AES-CTR. v1 (1.0.3): only the first 64 KiB, re-scrambled
  in the background by `Vault.upgradeOne` (new copy checked before the old is removed). 1.0.3 refuses v2 headers.
  Format: `core/Blob.kt`. The PC tool `tools/recover_vault.py` must stay in step with it (CI checks both on the
  same fixture, which holds a v1 and v2 files). Never change the format without a migration that keeps the old
  copy until the new one is checked.
- Writes: always to a `.t-` temp name, checked, then renamed (`Vault.finish`); temps over an hour old are
  deleted at load. Renames rewrite only header bytes 44.. (the IV survives); a header that fails to open but
  has our salt is salvaged. Every mutation takes `Vault.opLock`.
- Thumbnails (app cache) and the last folder (prefs) are sealed with keys derived from the vault key.
- Recovery code: 20 Crockford base32 characters; keys by PBKDF2-SHA256 (12000). The PIN seals the code and keys
  in app prefs; `allowBackup=false`.
- File-manager access: `VaultProvider` (DocumentsProvider), roots only while unlocked; reads through
  `openProxyFileDescriptor` (seekable, never written out unscrambled).
- Import/export always copy, read back, check CRC32 and length, then remove the original. Never delete a volume
  root (docId ending in ":"); never take the vault's own folder into the vault.
- The permanent release key is committed in `signing/` (Tj's choice, 2026-12-16; the repo is private): every
  build signs with it, so updates install over each other. Never print the passwords, never make the repo
  public, never replace the key (a new key forces an uninstall). CI fails a release not signed CN=Vault.

## Checks without an Android SDK (this container cannot download it)
- `cd tools/localcheck && gradle -q test` — the core and its tests on the JVM.
- `cd tools/androidcheck && gradle -q compileKotlin compileDeviceTestKotlin` — type-checks all Android code and the on-device tests against Android 16's API.

## Handoff
`CHECKPOINT.md` says what is done and what comes next. Commit and push after every step.
