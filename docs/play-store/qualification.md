# Google Play Release Qualification — Krotri Calendar

## Permissions & Policy Declarations

- `android.permission.INTERNET` — Reserved for HTTPS sync once native sign-in is enabled; unused in offline **Try demo** mode.
- `android.permission.HIDE_OVERLAY_WINDOWS` — Tapjacking protection on sensitive sign-in and key-verification flows.
- **No** `READ_CALENDAR` / `WRITE_CALENDAR` (events stay in Krotri Calendar's own encrypted Room database, never the system Calendar Provider).
- **No** location, contacts, storage, camera, or SMS permissions.

## Current Build Scope & Reviewer Access

- **Try demo (offline):** Tap **Try demo** on the sign-in screen to inspect Month, Week, Day, and Agenda views plus the event and task editor screens offline with zero network, disk, or Keystore writes.
- **Not yet enabled in this build:** Account sign-in (`C-1`), device enrollment / CW6 verified-client reset (`C-2`/`A-3`), saving edits, background push sync, and `KR-` review pairing remain disabled until `gocore/KyCalendar/mobile` exports device-enrollment, sealing, and `X-Ky-Device-Proof` signing APIs. Do not promote to Google Play Production until those land and store metadata / Data Safety are updated accordingly.

## Build & Signing Checklist

- `krotriPlay` release bundle (`.aab`) and `krotriGithub`/`krotriFdroid` APKs are built unsigned and then signed/tagged/published via `.github/workflows/release.yml` (`workflow_dispatch` on `main` with the `version` input; signing runs in `environment: release` without checking out repository code). `kyFdroid` is built and signed by the main F-Droid repository and is not published by this workflow.
- `checkGoCorePin`, `checkExportedComponents`, `arm64-v8a/libgojni.so`-only ABI checks (on both `.aab` and APKs), fixture scans (on both `.aab` and APKs), and zero-Google checks all run in CI and release workflows.
