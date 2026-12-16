# KyCalendar for Android

Native Android client (`org.kysecurity.calendar`) for end-to-end encrypted
[KyCalendar](https://github.com/Busnes-app/KyCalendar) calendars, built with Material 3 and Jetpack
Compose.

This is pre-release software under active development. The design lives in KyCalendar's
`docs/superpowers/specs/2026-12-15-calendar-android-design.md`. Report bugs or request features in
[Issues](https://github.com/Busnes-app/KyCalendar-for-Android/issues).

## Build flavours

Brand (`krotri` / `ky`) is separate from the distribution channel (`play` / `github` / `fdroid`):

| Variant | Brand | Channel |
| --- | --- | --- |
| `krotriPlay` | Krotri Calendar | Google Play |
| `krotriGithub` | Krotri Calendar | GitHub Releases |
| `krotriFdroid` | Krotri Calendar | Krotri F-Droid repository |
| `kyFdroid` | KyCalendar | Main F-Droid repository |

The GitHub and F-Droid variants contain no Google Play Services or Firebase code.

## Building and testing

Requires JDK 25 and Android SDK API 36 (`compileSdk = 36.1`, `minSdk = 31`, `targetSdk = 36`).

```bash
./gradlew testKrotriPlayDebugUnitTest testKyFdroidDebugUnitTest lintKrotriPlayDebug :app:assembleRelease
```

## Security

See [SECURITY.md](SECURITY.md) for private vulnerability reporting.

## License

MIT. See [LICENSE](LICENSE).
