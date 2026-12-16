# Engineering principles

- Require automated tests for major new functionality, each proven to fail with its change
  reverted. Fix valid compiler and linter warnings; document false positives in source or
  `app/lint.xml`. Never silently ignore them.

**Boundary discipline.** Validate, narrow types and handle errors at system boundaries: URIs,
intents, server responses, persisted blobs and the Go core's JSON results. Inside the boundary,
trust the types.

**Separate before serializing shared state.** Give independent state its own owned file or key
rather than sharing mutable state across actors.

# DOX framework

- AGENTS.md files are binding work contracts for their subtrees.
- Read this file and every child `AGENTS.md` on the route to the files you edit before changing
  them.
- Update the nearest owning `AGENTS.md` whenever scope, contracts, workflows or verification
  change.

## Purpose

`Busnes-app/KyCalendar-for-Android` is the native Android client (`org.kysecurity.calendar`) for
end-to-end encrypted KyCalendar calendars: its own UI and its own encrypted store, never the system
calendar provider.

## Ownership

- This repository owns the Android app: Gradle build, brand × channel flavours, UI, local store,
  sync client, reminders, CI and store metadata.
- `Busnes-app/KyCalendar` owns the wire formats, the Calendar client core (Go, shipped to Android as
  a `gomobile bind` AAR) and the design spec
  (`docs/superpowers/specs/2026-12-15-calendar-android-design.md`). Kotlin never reimplements a
  Calendar format.
- `Busnes-app/KyIdentity-server` owns sign-in, the keyring handoff and the `acr` contract.

## Local Contracts

- **Package ID:** `org.kysecurity.calendar`, shared by every variant. Never change it.
- **Platform:** `minSdk = 31`, `targetSdk = 36`.
- **Flavours:** dimensions `brand` (`krotri`, `ky`) × `channel` (`play`, `github`, `fdroid`). Valid
  variants are `krotriPlay`, `krotriGithub`, `krotriFdroid` and `kyFdroid`; `kyPlay` and `kyGithub`
  are never built.
- **No Google code** (Play Services, Firebase, ML Kit) in the `github` and `fdroid` channels. No
  analytics or telemetry in any build.
- **App Links only.** The app declares no custom URI scheme of its own.
- **Repository is public:** no secrets, signing keys or real account data in commits, tests or PR
  text.

## Work Guidance

- Copy patterns from `KyNotes-for-Android` (shell, flavours, CI) and `KyMessages-for-Android`
  (keyring handoff) rather than inventing new ones.
- Changes land through pull requests from worktrees at `.claude/worktrees/<name>`.
- Run Gradle and emulator work memory-capped:
  `systemd-run --user --scope -q -p MemoryMax=8G -p MemorySwapMax=0 -- ./gradlew …`.
- Instrumented tests run on the designated test phone only, selected with `ANDROID_SERIAL`.

## Verification

- CI (`.github/workflows/ci.yml`) checks that the DOX and licence files are present.

## Child DOX Index

None yet.
