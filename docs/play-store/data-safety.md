# Google Play Data Safety — Krotri Calendar

## Summary

- **Does your app collect or share any of the required user data types?** Yes (encrypted calendar and task sync blobs and account session identifiers strictly to sync with the user's Krotri Calendar server; zero sharing with third parties).
- **Is all of the user data collected by your app encrypted in transit?** Yes (HTTPS only with certificate-strength floor and system CAs; cleartext disabled).
- **Do you provide a way for users to request that their data is deleted?** Yes (via Krotri Account settings and `https://krotri.com/privacy.html`, plus local sign-out wipe).

## Data Types

| Category | Type | Collected | Shared | Purpose | Ephemeral / Optional |
|---|---|---|---|---|---|
| Personal info | Account identifier | Yes | No | App functionality, Account management | Required for signed-in accounts (not used in Try demo) |
| Calendar | Encrypted events and tasks | Yes | No | App functionality (end-to-end encrypted sync) | User-created |
| App info and performance | Crash logs / diagnostics | No | No | — | Zero crash/analytics SDKs |

## Security Practices

- End-to-end encrypted local Room store (`CalendarStore`) never writes events to the Android system Calendar Provider.
- Zero Google Play Services, Firebase, advertising, or analytics SDKs in any variant.
- `android:allowBackup="false"`, `android:fullBackupContent="false"`, and strict `data_extraction_rules.xml`.
- Recents thumbnails blocked on every screen (`setRecentsScreenshotEnabled(false)` on API 33+, `FLAG_SECURE` on API 31–32).
