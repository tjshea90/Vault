# Checkpoint

## Done
- Core: scrambled store, recovery code, folders, import/export with checks, copy/move/rename/delete, encrypted
  index cache; 17 JVM tests pass. PC recovery tool restores a test vault byte for byte.
- Android app: setup (folder, code, confirm, PIN) and restore/forgot PIN; lock screen with lockout; browser
  (list/grid, sort, search, breadcrumbs, multi-select, paste bar, details, settings, check every file);
  move files or folders in, move out or save copies; share target "Move to Vault"; VaultProvider for players and
  the system picker; thumbnails. Type-checks clean against Android 16.
- CI workflow `.github/workflows/build.yml` (build, tests, recovery check, APK, emulator tests, releases).

## In progress / next
1. Get CI green (first run on GitHub).
2. Release signing key: auto mode refused creating it and storing it as Actions secrets. Waiting for Tj's yes;
   until then CI signs with a debug key (installs fine; a later properly signed version needs an uninstall,
   which is harmless because the files live in the vault folder and come back with the recovery code).
3. Release v1.0.0 and report to Tj (what to try on the tablet, File Manager+ notes, storage choice).
