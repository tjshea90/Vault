# Vault — working agreement

Tj's light vault app for his Android 10 Go tablet (MT8168, armv7 32-bit, 2 GB RAM, Mali GPU). **No ADB ever** on
that tablet: everything is tested in CI (unit tests, an Android 10 x86 emulator), and Tj installs the APK from
the GitHub Release. Separate from the novig / Vigilant projects; nothing here touches them.

## Decided
- Framework views only, no AndroidX/Material in the APK (size, start time on Go). Kotlin, minSdk 29,
  targetSdk/compileSdk 36, AGP 8.13.2, Kotlin 2.3.10, Gradle 8.14.3.
- Storage: one copy of every file in a folder Tj picks through SAF (survives uninstall). Random names, first
  64 KiB XOR AES-CTR, 2048-byte header with the path sealed by AES-GCM. Format: `core/Blob.kt`. The PC tool
  `tools/recover_vault.py` must stay in step with it (CI checks both on the same fixture).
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
- `cd tools/androidcheck && gradle -q compileKotlin` — type-checks all Android code against Android 16's API.

## Handoff
`CHECKPOINT.md` says what is done and what comes next. Commit and push after every step.
