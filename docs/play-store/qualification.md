# Google Play Release Qualification — Krotri Calendar

## Permissions & Policy Declarations

- `android.permission.INTERNET` — HTTPS sync with the user's Krotri Calendar server.
- `android.permission.HIDE_OVERLAY_WINDOWS` — Tapjacking protection on sensitive sign-in and key-verification flows.
- **No** `READ_CALENDAR` / `WRITE_CALENDAR` (events stay in Krotri Calendar's own encrypted Room database, never the system Calendar Provider).
- **No** location, contacts, storage, camera, or SMS permissions.

## App Access for Google Play Reviewers

- **Try demo (offline):** Tap **Try demo** on the sign-in screen to inspect Month, Week, Day, and Agenda views plus the event and task editors offline with zero network, disk, or Keystore writes.
- Native sign-in, device enrollment (`C-2`/`A-3`), and `KR-` review pairing remain gated on the Go core exposing device-enrollment/sealing/signing APIs in `gocore/KyCalendar/mobile`.

## Build & Signing Checklist

- `krotriPlay` release bundle (`.aab`) and `krotriGithub`/`krotriFdroid`/`kyFdroid` APKs are built and signed via `.github/workflows/release.yml` (tag `v*`, `environment: release`).
- `checkGoCorePin`, `checkExportedComponents`, `arm64-v8a/libgojni.so`-only check, and zero-Google checks all run in CI and release workflows.
