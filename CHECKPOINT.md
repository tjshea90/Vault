# Checkpoint — Vault (2026-12-16)

## Done
- App complete for a first try: scrambled storage with recovery code, chosen SAF folder, file-manager screens (list/grid, sort, search, folders, thumbnails, move in/out, copy/move, rename, delete, info), PIN lock that locks on screen-off and background, setup/restore, Share → Vault, storage provider (Vault shows in the system Files app and pickers while unlocked, seekable for video).
- CI green: unit tests (17), PC recovery tool restores byte for byte, 5 tests on an Android 10 emulator (tablet size), screen pictures pushed to the `screens` branch.
- Release v1.0.0: https://github.com/tjshea90/Vault/releases/tag/v1.0.0 (Vault-1.0.0.apk, 179 KB).

## Open
- Signing: release is signed with the CI runner's debug key (it changes per runner). A real key needs Tj's yes (auto mode refused creating it and storing it as Actions secrets). Each later release may need uninstall + reinstall until then; files survive in the folder and return with the recovery code.
- Unverified: whether File Manager+ lists third-party storage providers; FM+ shares cannot delete the original (the app says so).

## Next
- Wait for Tj's tablet test results; fix what he reports.
- On his yes: create a release keystore, store it only as Actions secrets VAULT_KEYSTORE_B64 / VAULT_KEYSTORE_PASSWORD / VAULT_KEY_PASSWORD / VAULT_KEY_ALIAS, rebuild.
