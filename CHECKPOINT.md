# Checkpoint — Vault (2026-12-16)

## Done
- App complete for a first try: scrambled storage with recovery code, chosen SAF folder, file-manager screens (list/grid, sort, search, folders, thumbnails, move in/out, copy/move, rename, delete, info), PIN lock that locks on screen-off and background, setup/restore, Share → Vault, storage provider (Vault shows in the system Files app and pickers while unlocked, seekable for video).
- CI green: unit tests (17), PC recovery tool restores byte for byte, 5 tests on an Android 10 emulator (tablet size), screen pictures pushed to the `screens` branch.
- Release v1.0.1 (first with the permanent key in signing/): https://github.com/tjshea90/Vault/releases/tag/v1.0.1. v1.0.0 used a throwaway key.

## Open
- Signing: permanent key in signing/ from version 1.0.1. 1.0.0 used a throwaway key, so moving to 1.0.1 needs one uninstall.
- Unverified: whether File Manager+ lists third-party storage providers; FM+ shares cannot delete the original (the app says so).

## Next
- Wait for Tj's tablet test results; fix what he reports.
