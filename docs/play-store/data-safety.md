# Google Play Data Safety — Krotri Calendar (Current Preview Build)

## Summary (Current Build)

- **Does your app collect or share any of the required user data types?** **No** — in the current released builds, sign-in is not offered (it exists in the internal `staging` build only) and only offline in-memory **Try demo** mode is active. No account credentials, calendar entries, diagnostics, or device identifiers are collected, stored on disk, or transmitted.
- **Does your app share user data with third parties?** No.
- **Zero third-party SDKs:** No Google Play Services, Firebase, advertising, crash reporting, or analytics SDKs in any variant.

## Security Practices

- In-memory demo mode (`DemoCalendar`) touches no network, disk, or Keystore (`SourceRulesTest`).
- Never reads or writes Android's system Calendar Provider.
- `android:allowBackup="false"`, `android:fullBackupContent="false"`, `android:usesCleartextTraffic="false"`, and strict `data_extraction_rules.xml`.
- Recents thumbnails blocked on every screen (`setRecentsScreenshotEnabled(false)` on API 33+, `FLAG_SECURE` on API 31–32).

> **Important:** Before publishing a build with native sign-in (`C-1`), device enrollment (`C-2`/`A-3`), and encrypted sync enabled, update this declaration in Play Console to disclose the account session identifier and end-to-end encrypted calendar/task sync data (encrypted in transit via HTTPS with certificate-strength floor, with account/data deletion via `https://krotri.com/privacy.html`).
