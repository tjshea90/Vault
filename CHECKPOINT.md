# Checkpoint — Vault (2026-12-16)

## Done
- App complete for a first try: scrambled storage with recovery code, chosen SAF folder, file-manager screens (list/grid, sort, search, folders, thumbnails, move in/out, copy/move, rename, delete, info), PIN lock that locks on screen-off and background, setup/restore, Share → Vault, storage provider (Vault shows in the system Files app and pickers while unlocked, seekable for video).
- CI green: unit tests (17), PC recovery tool restores byte for byte, 5 tests on an Android 10 emulator (tablet size), screen pictures pushed to the `screens` branch.
- v1.0.2: fixes importing (every picked/shared file was dropped, "Copied 0 files": `isDocumentUri(null, …)` threw on Android 10). On-device test `pickedFilesAreCopiedAndMovedIn`. https://github.com/tjshea90/Vault/releases/tag/v1.0.2
- v1.0.3: tapping a file opens it. Built-in viewer (ViewerActivity: pictures with zoom/swipe, video, music, PDF, text); other types go to another app; "Open with" in the viewer. Add files / Add a folder buttons in empty folders and the + menu. Emulator TapToOpenTest (4 tests), 10/10 pass. https://github.com/tjshea90/Vault/releases/tag/v1.0.3
- Release v1.0.1 (first with the permanent key in signing/): https://github.com/tjshea90/Vault/releases/tag/v1.0.1. v1.0.0 used a throwaway key.

## Open
- Signing: permanent key in signing/ from version 1.0.1. 1.0.0 used a throwaway key, so moving to 1.0.1 needs one uninstall.
- Unverified: whether File Manager+ lists third-party storage providers; FM+ shares cannot delete the original (the app says so).

## Next
- Tj installs 1.0.3 over 1.0.2; fix what he reports next. Unverified: whether File Manager+ can browse Vault's provider.
