# Encrypted folders with their own passwords (for 1.3.0)

Tj's order: see `HANDOFF.md` (2026-12-28). This file: design, findings, decisions, steps, reviews, test results. Read it before going on.

## Steps (the first open one is the exact next step)
- [x] Work branch, Tj's order in the handoff, this file
- [ ] Read the whole code; list every place where a name or content passes
- [ ] Design and file format, written down here
- [ ] Fresh cryptography review of the design; findings checked and settled
- [ ] Core (`core/`), JVM tests, PC recovery tool
- [ ] App: screens, provider, search, previews, background work
- [ ] Device tests, end-to-end tests (Android 10 and a new one), speed
- [ ] Fresh review of the finished change; findings checked and fixed
- [ ] README, CLAUDE.md, CHECKPOINT, HANDOFF; release 1.3.0; check it installs over 1.2.0
