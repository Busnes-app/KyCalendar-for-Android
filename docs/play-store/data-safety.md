# Google Play Data Safety — Krotri Calendar

## Summary

- **Does your app collect or share any of the required user data types?** **Yes** — an account identifier, needed for sign-in. Nothing is shared with third parties.
- **Is all user data encrypted in transit?** Yes (HTTPS only; cleartext traffic is off).
- **Can users ask for their data to be deleted?** Yes. **Delete your account** in the app opens the signed-in person's Krotri Account page, where they delete it. Without the app: `https://krotri.com/privacy.html`.
- **Data types:**
  - **Personal info → User IDs:** the Krotri Account a person signs in with. Required to use the app with an account; **Try demo** needs none. Purposes: app functionality and account management. Not shared.
  - **Calendar → Calendar events:** not collected by this version. It downloads and decrypts the person's own calendars and sends no event. Declare it before a version that saves events: titles, places and notes are end-to-end encrypted, but the server can read when an event starts and ends.
- **Third-party SDKs:** no Google Play Services, Firebase, advertising, crash reporting or analytics SDKs in any variant.

## What the app sends

- At sign-in: a one-time public key and the one-time values that tie the browser's answer to this app (`core/session/AuthApi.kt`). The person signs in on the account page in their browser; the app never sees the password.
- After sign-in: the session token with each request for calendars and encrypted objects (`core/sync/HttpSyncApi.kt`).
- In **Try demo**: nothing. It touches no network, disk or Keystore (`SourceRulesTest`).

## Security practices

- Never reads or writes Android's system Calendar Provider.
- `android:allowBackup="false"`, `android:fullBackupContent="false"`, `android:usesCleartextTraffic="false"`, and strict `data_extraction_rules.xml`.
- Recents thumbnails blocked on every screen (`setRecentsScreenshotEnabled(false)` on API 33+, `FLAG_SECURE` on API 31–32).

## On the phone

- Reminders are worked out on the phone. No reminder, reminder choice or notification setting is sent anywhere.
- After the phone's first unlock since a restart, the app can read these while the phone is locked again, so that reminders come on time: the account's own address, the person's reminder choices, and what the server itself can read about events, such as when they start and end. All of it is encrypted in the app's private storage and never backed up.
- Titles, places and notes can't be read while the phone is locked: their keys work only while it is unlocked. A reminder shows only a time.
- The address and the reminder choices are deleted when the person signs out and when the server confirms that this phone or account was removed.
