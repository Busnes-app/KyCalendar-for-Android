# KyCalendar for Android

Native Android client (`org.kysecurity.calendar`) for end-to-end encrypted
[KyCalendar](https://github.com/Busnes-app/KyCalendar) calendars, built with Material 3 and Jetpack
Compose.

This is pre-release software under active development. The draft design is
[2026-12-15-calendar-android-design.md](https://github.com/Busnes-app/KyCalendar/blob/spec/calendar-android/docs/superpowers/specs/2026-12-15-calendar-android-design.md)
on KyCalendar's `spec/calendar-android` branch, not yet merged to `main`. Report bugs or request
features in [Issues](https://github.com/Busnes-app/KyCalendar-for-Android/issues).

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

The Calendar client core is Go, built from source into an AAR on every build: the
`gocore/KyCalendar` submodule pins its commit, and nothing prebuilt is downloaded. You need:

- the submodule: clone with `--recurse-submodules`, or run `git submodule update --init`;
- the Go version named in `gocore/KyCalendar/go.mod` (builds use `GOTOOLCHAIN=local`);
- the NDK named in `gocore/NDK_VERSION`, under your Android SDK or at `ANDROID_NDK_HOME`.

To move to a newer KyCalendar, check out the commit in `gocore/KyCalendar` and commit the new
gitlink; `./gradlew checkGoCorePin` fails while the checkout, the gitlink and the built AAR
disagree.

Requires JDK 25 and Android SDK API 36 (`compileSdk = 36.1`, `minSdk = 31`, `targetSdk = 36`).

```bash
./gradlew testKrotriPlayDebugUnitTest testKyFdroidDebugUnitTest lintKrotriPlayDebug :app:assembleRelease
```

## Security

See [SECURITY.md](SECURITY.md) for private vulnerability reporting.

## License

MIT. See [LICENSE](LICENSE).
