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
  (`docs/superpowers/specs/2026-12-15-calendar-android-design.md`, on its unmerged branch
  `spec/calendar-android`, not on `main`). Kotlin never reimplements a
  Calendar format.
- `Busnes-app/KyIdentity-server` owns sign-in, the keyring handoff and the `acr` contract.

## Local Contracts

- **Package ID:** `org.kysecurity.calendar`, shared by every released variant. Never change it. The one exception is the `staging` build type, `org.kysecurity.calendar.github.staging`, which is never released.
- **Platform:** `minSdk = 31`, `targetSdk = 36`.
- **Flavours:** dimensions `brand` (`krotri`, `ky`) × `channel` (`play`, `github`, `fdroid`). Valid
  variants are `krotriPlay`, `krotriGithub`, `krotriFdroid` and `kyFdroid`; `kyPlay` and `kyGithub`
  are never built.
- **No Google code** (Play Services, Firebase, ML Kit) in the `github` and `fdroid` channels. No
  analytics or telemetry in any build.
- **Brand:** `krotri` (default) reads `app/brand-build-krotri.json`: `Krotri Calendar`, launcher
  label `Calendar`, `Krotri Account`, Heather palettes, Krotri icons in `app/src/krotri/res/` (from
  `krotri-brand-assets/mobile/android/calendar`), operator line "Krotri, built on Ky Technologies.",
  built-in origin `https://calendar.krotri.app` (`BuildConfig.HOSTED_ORIGIN`) and no server address
  entry. `ky` reads `app/brand-build.json`: `KyCalendar`, `KyIdentity`, Busnes palettes, the Ky
  placeholder icon in `app/src/main/res/`, "Built on Ky Technologies."; its server address entry comes with its sign-in.
  Refresh both JSONs from ky-ui `origin/main` with `scripts/brand.mjs` (command in
  `app/build.gradle.kts`).
- **Signed-out screen:** brand name, sign-in (Krotri builds, `SignInConfig.hosted`; a Ky build says it
  comes later and shows no button), offline
  **Try demo** (`core/DemoCalendar.kt`: in memory only, no network, disk or Keystore) and the shared
  `ui/LegalFooter.kt` (EULA on Krotri only, privacy policy, operator line). The `KR-` store-review
  code arrives with native sign-in.
- **Hardening:** `allowBackup="false"`, `fullBackupContent="false"`, `dataExtractionRules` excluding
  every backup and transfer domain, `usesCleartextTraffic="false"`, system CAs only. Recents
  thumbnails are blocked on every screen (`setRecentsScreenshotEnabled(false)` on API 33+,
  `FLAG_SECURE` on 31–32); `FLAG_SECURE` on 33+ is an opt-in setting (design Q7).
- **Exported components** are exactly `allowedExportedComponents` in `app/build.gradle.kts`, enforced
  by `checkExportedComponents<Variant>`.
- **App Links only.** The app declares no custom URI scheme of its own (`SourceRulesTest`).
- **Keyring handoff (Wave 3 §2.3, Android design §3.2):** copied from KyMessages-for-Android:
  `core/keyring/` (`BrowserAllowList`, `CanonicalTranscript`, `KeyringOriginPolicy`,
  `KeyringProtocol`, `KeyringUiState`), `core/crypto/XWing.kt`, `keyring/CustomTabsBrowserResolver.kt`,
  `keyring/AndroidAppLinkPreflight.kt`, `KeyringCallbackActivity.kt`, `ui/KeyringLockScreen.kt` and
  their vectors. Calendar's changes: `core/Hosts.kt` in place of Chat's `PairPayload` host helpers,
  Calendar origins and the `kycalendar` client, a server-neutral `KeyringAdvert`, no Chat wrap
  secrets, and no device-lock unlock path.
  - `core/keyring/NativeSignIn.kt` accepts a callback only for the live pending flow (constant-time
    `state`, exact host, port 443 and path) and never touches the seed for anything else. A build
    without hosted sign-in has no callback host and accepts none. The first matching
    callback spends the flow: the sealed seed is deleted from disk at once and the flow is held only
    in memory, with the callback, handed out once for the exchange; later callbacks are dropped.
    `KeyringCallbackActivity` does this Keystore work off the main thread.
  - Calendar's slot envelope is sealed under the label `kycalendar`, purpose `slot-seed`
    (`KeyringProtocol.openSlotSeed`). `slot-seed-vector.json` is made with the web's own
    `keyring.js` by `scripts/slot-seed-vector.mjs`; remake it if the web's envelope changes.
  - `storage/PendingSeedStore.kt` is the pending-flow half of Chat's `KeyringSubkeyStore`: the
    ephemeral seed and PKCE verifier sealed per flow under Keystore (`setUnlockedDeviceRequired`).
    A failed save, and every clear, leaves no metadata, key alias or `.tmp` file behind
    (`PendingSeedStoreTest`, instrumented).
    **Calendar never stores the keyring subkey**: there is no subkey cache anywhere.
  - The `staging` build type (Krotri only; Ky has no hosted cell) pins `HOSTED_ORIGIN`
    `https://calendar.staging.krotri.app` and `id.staging.krotri.app`, and runs the JVM unit tests
    (`testKrotriPlayStagingUnitTest`). It is its own app, `org.kysecurity.calendar.github.staging`, next to
    the released one. `checkExportedComponents<Variant>` fails if any other build changes its package name,
    if a provider authority does not start with it, or if the callback App
    Link names any other host.
  - The sign-in page opens from the started `MainActivity` (`keyring/SignInBrowser.kt`), never from the
    application object: Android refuses that (`SignInBrowserTest`, instrumented).
  - The lock screen shows progress, with no sign-in action, while `KeyringUiState.inProgress`.
- **Hosted session (`core/session/`, Krotri builds only):** `HostedAccount` wires these to Android.
  - The app never deletes an account. `AccountScreen` links a hosted account to its page at the issuer
    (`KeyringOriginPolicy.accountPageFor`); no other server has that link.
  - `HostedSignIn` keeps a session only after start, callback, exchange, binding claim and opening
    the handoff packet all succeed for the same account. Any later failure ends the new session on
    the server too. `cancel()`, which a sign-out calls first, never waits for a running step: the step
    sees it before it opens the browser and, under `SessionKeeper`'s lock, before a session is saved.
    One that comes while it is saved ends exactly that session again (`SessionKeeper.undo`) and
    deletes no store, unless it was part of a sign-out.
    Counting a cancel and taking the saved session is one step under one lock, and so is completing
    the sign-in, so a cancel comes wholly before or wholly after; `undo` runs outside that lock.
    The app key opens the account once, in memory (`core/open/AccountUnlock`), and is zeroed. The app key,
    what opens the account and the account's own keys are never stored; the calendars' keys are (below).
    A sign-in that fails leaves no key, and one for another account than the kept one stores nothing.
  - `SessionKeeper` owns the owner's rules. Local data and the session are deleted only by the
    person's own sign-out or removal of all data, or a confirmed revocation: the same final `401` from two routes
    (`/calendars`, then `/accounts/me/wraps`): `account_revoked` (account disabled or removed, or
    organisation deleted) or `device_revoked` (this sign-in ended on purpose, or this phone removed).
    One route alone, or one of each, only pauses. A `403` (also `device_revoked`, to be decided
    again before phones enrol), a plain `401`, a `5xx`, no network or an unreadable answer or file
    deletes nothing. `/api/auth/me` can't confirm
    a revocation: it answers `200` either way.
  - A `401` in the server's own format (`{"error": …}` without a code), or a revocation the second
    route neither confirms nor contradicts, pauses at once and survives a restart; the token stays in
    use and the next accepting answer ends the pause. Any other `401` is an outage.
  - A pause that can't be saved deletes the session file, so an older copy never opens after a
    restart; the data stays for that account's next sign-in. If that fails too, `hosted_paused`
    (`MarkFile`) makes the older session start paused until the server accepts it. While not even the
    mark can be set, the pass answers `Unreachable`, so it is retried, and every load tries again.
  - Access pauses when the phone restarts and 24 hours after the last request the server accepted was sent,
    and returns with the next valid answer. Only `elapsedRealtime` within one start of the phone
    (`BOOT_COUNT`) counts; the wall clock is stored with them but never decides. If one of the three
    can't be read, access waits for the server's next answer.
    `403 org_not_active` (a suspended organisation) pauses at once, is named as the reason on screen, and never deletes. No other refusal is shown as a suspension.
    `session_expired`, or `401 session_revoked` from both routes (signed out on the server; an older
    server says nothing else), pauses until the same account signs in again; another account is refused until
    the person signs out.
  - A session the server ended is still asked about for 100 days, by the background job and at every
    return to the app (`SessionKeeper.askAfterEnd`): only `401 account_revoked` or `401 device_revoked` from both routes changes
    anything, and it deletes. No answer ends the pause. The wall clock counts these days, because the
    phone may have restarted. A session file without the end's time (older versions) gets the time of its
    first load. The ended session is looked up once; its token goes with both questions and only it is ended.
  - A return to the app on a confirmation older than 15 minutes covers the hosted screen for up to
    3 seconds, counted once the session is loaded (`isCheckDue`, `awaitCheck`). Only an answer lifts it sooner: confirmed, paused or gone.
  - `hosted_removed` (`MarkFile`) remembers that a confirmed revocation deleted the account, so the
    sign-in screen says why after a restart too. The next sign-in clears it, and so does its sign-out.
  - Sign-out first sets a mark that needs no Keystore (`MarkFile`), naming the account's store and this
    one sign-in (`EndingMark`), and what the server knew, so an ending finished after a restart says
    the same as one finished at once. If the mark can't be set, the sign-out hasn't started, nothing
    is deleted and the person is told. Then the server is told, for at most 5 seconds, and
    then the stores and the session go whether it answered or not. One cut short never becomes active
    again: the next start finishes the deletion without asking the server, and nobody can sign in
    before. Only that account's files are deleted, and the mark goes last. A mark about another
    sign-in ends nothing of the stored one.
  - `hosted_account` (`MarkFile`) names the signed-in account's store, so signing out of a session
    that can't be read still deletes that account's store alone. Without that name the sign-in ends
    and every store stays: the app never guesses whose one is. While signed out with stores left, the
    sign-in screen offers "Remove all calendar data from this phone", which asks first
    (`SessionKeeper.removeAll`).
  - A mark that can't be read keeps everything: nothing is shown or deleted while it is read again,
    and the person's own sign-out settles it.
  - A confirmed revocation deletes nothing before its mark is on disk. If the mark can't be set, the
    stored session is paused or removed first and the mark is tried again.
  - `SyncedFile` writes out the directory after every rename and deletion, so what a mark or a sealed
    file reported as done is still done after a power loss.
  - A given-up token is **never kept** to end it later. When the server didn't confirm, the signed-out
    screen says that it may still accept the sign-in. A replaced sign-in's token is told once.
  - `Generation` is raised when an ending begins. A sync store (`GenerationStore`) belongs to one
    generation: every write checks it under one lock, so nothing begun before can write afterwards.
- **Kept calendar keys (`core/open/`, `storage/KeystoreKeys`, `storage/AccountStores`):** so that calendars open
  without a sign-in, each account has two sealed files in `noBackupFilesDir`, never backed up.
  - `calendar_keys.<store ID>.bin`: the calendars' keys, bound to one sign-in's ID, which comes from the
    session and never from the file. Its Keystore key works only while the phone is unlocked. Nothing is
    stored or opened on a phone without a screen lock (`PhoneLock.secure`), and nothing is deleted for it.
  - `calendar_floor.<store ID>.bin`: the account and calendars as last verified. No secret; usable while
    locked. Only the person's own sign-out or removal deletes it. A confirmed revocation deletes keys, rows and
    session and keeps the floor. One that is missing beside kept keys, or doesn't open, is never taken
    for a new phone: `AccountChanged` shows nothing, deletes nothing and refuses a new sign-in.
  - `SealedRecord`: every write makes a new key, the file names it, then the key before is deleted, so an
    earlier copy of the file doesn't open. While that key can't be deleted, the record isn't used, and the next
    call tries again. Clean-up touches only keys of that record's own prefix. A
    write cut short leaves the earlier or the new version, whole, and the next use deletes the spare key.
  - Order: floor, then keys, then session. The floor is written only when it says something new, and
    through `Generation.commit`, so nothing begun before an ending writes after it. An ending deletes at once
    also while such a write hangs, but stays unfinished (`Generation.settled`) and deletes again.
  - `CalendarOpener` holds the open keys, only while somebody looks: `want()` on the main thread, then
    `refresh()` off it; every sync refreshes too; `close()` at `onStop`, sign-out and removal lets go of all.
    Lock order: `opening`, then the keeper's lock, then the store's and `Generation`'s, then files; the
    opener's own lock is a leaf. A wipe never takes `opening`.
  - Only the account's own, unarchived, never shared calendars open (`ServerCalendar.own`); the Go core
    decides, and its fixed words are `Refusal`. A sign-in hands it the account's calendars without a wrap too, so
    that the floor holds their records. A refusal closes that calendar alone, except `account`.
- **Signing key (`core/open/PhoneWriter`, `storage/KeystoreSigningKeys`):** each sign-in makes a P-256 key in the
  Keystore, which can't be read out and signs only while the phone is unlocked. The Go core vouches for it at that
  moment (`AccountUnlock`), and the server takes changes to the person's own, never shared calendars by it.
  - `calendar_writer.<store ID>.bin` names the key and its sign-in; it holds no secret. `WriterProofs` signs only for
    the sign-in the key was made in.
  - Whatever goes wrong with it, the sign-in goes on and the calendars are for reading: `EditLock.SIGN_IN`. A key
    the server clearly refused is deleted; with no clear answer it stays, and a refused save tells.
  - A sign-out and a confirmed removal delete the key, its file and the kept text (`AccountStoresTest`).
- **Late parts (`LocalStore.checked`, `LateParts`):** a part added to an entry under a key that was already replaced is
  told by comparing with the last reading, so every version the server gives goes through `checked` before it is
  stored, opened or sealed over. `ServerObject.late` null means not checked: never opened and never "nothing late".
  `newestKey` moves only after a whole reading, in one transaction with the feed's last token and the end of
  `restoring` (`LocalStore.readToEnd`).
- **Reminders (`core/remind/`, `remind/`, `ui/ReminderControls.kt`):** Android notifications worked out on
  the phone, with no push and no server. Only in builds with hosted sign-in.
  - `Reminders.tick()` works out everything again from the store: what rings, what stays on screen, and the one
    alarm. Everything that may change them calls it: each sync, the alarm, a restart, another time or zone,
    an update, and Android's leave to show them. It runs off the main thread. It sets an alarm for another try before it looks at the events, and reads
    them a few at a time (`LocalStore.eachWithoutSealed`): Android may stop the app during a long look. Every alarm
    wakes the phone, also the daily look with nothing to ring.
  - A reminder says only when something starts, never which event or calendar. It is private on the
    lock screen, where its public version names only the channel.
  - What rang is remembered for each start (`ReminderChoices.rang`, for a day), so a late sync still reminds. Events that
    start together ring once for each time the person chose for them. What Android wouldn't show hasn't rung.
  - A changed choice doesn't ring for what is already due, and passes over only the events it concerns
    (`ReminderChoices.passed`, by event, for a day).
  - Only the account's own, never shared calendars remind, and no cancelled, declined or quarantined event.
  - `reminders.<store ID>.bin` holds the account's own address (the Go core needs it to see what the person
    declined), the reminder choices, by event ID, when they changed in the last day, and the starts of what rang in it. It is sealed, never backed up, never sent, and usable while the
    phone is locked, after its first unlock. A sign-out and a confirmed removal both delete it, also where the floor
    stays (`AccountStoresTest`). Nothing opened goes in there.
  - Without that address nothing rings and nothing is asked: only a sign-in brings it. One that couldn't be saved is
    kept in memory and saved at a later tick. A file that can't be read is never replaced and changes nothing on screen;
    `Problem` tells the person, also of a choice that wasn't saved.
  - What a tick writes or shows goes through `Generation.commit`, so nothing appears after an ending; a write that
    outlasts one shows nothing and clears again. A wipe calls only `clear()`. `ticking` is taken before the keeper's lock, never inside it.
  - Android's question about notifications comes only after the app's own explanation and a yes there.
- **Offline store and sync (design §5.1, §5.2):** `core/sync/SyncEngine.kt` is pure Kotlin behind
  `SyncApi`, `Verifier` (the Go core), `Merger`, `LockState` and `LocalStore`.
  - Pull only reads and works locked; rows are kept as served and unverified. The sync token moves
    only once every change on a page is applied: any fetch failure but `404` stops the pull.
  - The server's feed forgets changes older than 90 days. So a start without a token, and a `410`,
    start over: `SyncEngine.startOver` finds the feed's newest token without applying anything, then
    stores it and marks every row stale in one transaction. `SyncEngine.restore` reads the full list
    of object names (`SyncApi.names`) and fetches every listed row that is missing, damaged or stale,
    and only then does the feed go on from that token. Unlisted rows are marked stale too, not deleted:
    the list comes in pages, and an object renamed between two of them is in neither. What is still
    stale once the feed was read to its end is deleted, in one transaction with the end of `restoring`;
    until then the stored rows stay, and verified ones stay in sight. A row read is no longer stale,
    so a run cut short goes on where it stopped. A damaged row alone is repaired the same way,
    without a new token: any read that meets one sets `restoring`. A pull opens every row
    (`LocalStore.checkRows`) only the first time after the store is opened, never at each pass. The outbox and quarantine stay.
  - A feed or list that doesn't end is left, and the pass is retried later: a token or name given
    twice, more promised behind an empty page, over `MAX_PAGES` or `MAX_NAMES`. The order of the names
    isn't checked: it is the server's database's collation.
  - A pass stores the whole calendar list and pulls the account's own live calendars only
    (`ServerCalendar.own`). `pullKeys` reads what opening needs: the account's signed chains (with
    the sealed pins), those calendars' chains and every calendar key wrapped to the account. Chains
    only grow: they are read from the stored head, a gap is refused and a stored record is never
    replaced. A calendar or wrap the server stops listing is kept, but not given out:
    without a wrap listed now the core trusts no kept key of that version.
  - Verification runs only unlocked, and only on calendars whose keys were all read after their rows
    (`KeyPull.ready`); other rows stay unverified and wait, and so does a row without a UID (left by store
    version 1) until it is read again. A verifier answers `Good`, `Bad` or `KeyMissing`.
    Only `Bad` goes to quarantine, never shown or sent back, and the same bytes served again stay out.
    `KeyMissing` (the row names a key version not held yet) leaves the row hidden and unverified, and
    every pass checks it again: a verifier must never answer `Bad` for want of a key. Quarantine removes only the failed version, never a
    newer one stored since.
  - Edits and push run only unlocked. The outbox replays strictly from its head with `If-Match`; a
    `412` rebases the op in place (at most three times); `409 reset_in_progress` holds the whole
    outbox in order.
  - `storage/CalendarStore.kt` is the Room store (`objects`, `quarantine`, `outbox`, `sync_state`,
    `calendars`, `chains`, `wraps`), one database per account; it never holds opened content or an
    opened key, and neither do logs, notifications or previews. What the server serves readable about an event (name, UID, skeleton, component, worker
    keys, queued writes) is sealed by `core/sync/RowSeal`, and a keyed hash stands in for the name.
    Its random key is in the account's own `store_key.<store ID>.bin` (`storage/AccountStores.kt`),
    usable while the phone is locked; it is never a calendar key. Calendar IDs, colours, roles,
    ETags, sizes, sync state and chain records stay readable. A key that can't be read, or
    is missing beside its database, opens nothing and deletes nothing: a new key is made only for an
    account without a database. `CalendarDatabase.open` reads from the database before it counts as
    open, and keeps a damaged file, which Android would delete. For either, `OpenSync.unopenable`
    tells the person, after more than one failure, that signing out and in again mends it. A wipe
    deletes the key first and touches no other account. A row that doesn't open is left out until the next pull repairs it. A queued write
    is sealed to its number, and one that doesn't open stops the queue. Schemas are committed in `app/schemas/`; every version after the first release gets a migration that
    keeps rows and queued writes. `AccountStoresTest` and `RoomLocalStoreTest` (instrumented) hold
    the store to these rules and to the `LocalStore` contract.
- **Release ABI:** `arm64-v8a` only; debug builds keep every ABI for the emulator.
- **Play upload:** the last job of `release.yml`, `publish-play`, sends the signed bundle to Play's
  internal track as a draft, which somebody rolls out in the console. Without
  `PLAY_SERVICE_ACCOUNT_JSON` in the `release` environment it only warns.
  It runs after the GitHub release is public. If it fails, rerun that job alone within 7 days,
  while the `play-bundle` artifact is kept, or upload the release's `*-play.aab` in the console
  by hand. Never run the whole workflow again: the version is used.
- **Test bundles:** `release.yml` with `bundle_only` signs and hands over the same `play-bundle`
  artifact, but skips the attestation, the tag and the GitHub release. Play takes a `versionCode`
  once, so raise it before the next upload or release.
- **Release signing & store metadata:** `.github/workflows/release.yml` runs only via
  `workflow_dispatch` on `main` with the target `version` input (never by pushing a tag by hand;
  protected by `concurrency: release`). The unsigned `validate-and-build` job checks out the exact
  dispatched commit (`github.sha`), verifies `github.sha` is on `main`, checks `version` equals
  `app/build.gradle.kts`'s `versionName`, verifies `versionCode` strictly exceeds and `versionName`
  does not decrease below previous `v*` releases, confirms tag/release `v<version>` does not exist,
  builds unsigned Krotri artifacts (`krotriPlay` AAB, `krotriGithub` APK, and `krotriFdroid` APK
  for our own F-Droid repo), and runs `checkGoCorePin`, `checkExportedComponents*Release`,
  zero-Google, `arm64-v8a`-only, and fixture checks. A dedicated read-only `inspect-unsigned` job
  (`permissions: { contents: read }`, no `id-token`, no signing environment, no repository checkout)
  downloads the unsigned bundle and APKs, validates each archive's canonical ZIP structure
  (full entry decompression + CRC-32 with fixed entry-count, size, and compression-ratio limits;
  refusing prepended/trailing data, archive comments, unexplained gaps, ZIP64, local/central
  header mismatches, encryption, methods other than stored/deflated, unsafe names, and case-only
  collisions outside `aapt2 optimize`'s mixed-case short names under `res/`), inspects them with
  pinned `aapt2` (`build-tools` `36.0.0`) and SHA-256-pinned Google `bundletool` (`applicationId`,
  `versionName`, `versionCode`, non-debuggable, `arm64-v8a`-only native libs, no extra modules,
  no fixtures, checksums, and manifest `org.kysecurity.release.brand` /
  `org.kysecurity.release.channel` consistency across the three variants — note this manifest
  label check catches mislabelled or swapped files and does **not** prove which flavor produced
  the code against a compromised build dependency, which is mitigated by
  `gradle/verification-metadata.xml`, commit-pinned Actions, and review), and outputs the three
  verified SHA-256 digests. The separate `sign-and-publish` job runs in `environment: release`
  with no repository checkout and pinned Android `build-tools` (`36.0.0`, `zipalign`/`apksigner`
  only — no `bundletool` or `aapt2` parsing): before loading any key it re-checks `main`
  ancestry, reads the expected signing certificate SHA-256 from
  `gradle/release-signing-cert-sha256.txt` at `github.sha` (failing closed if unset), and
  verifies that the exact unsigned files match the three SHA-256 digests from `inspect-unsigned`
  before atomically staging them into `verified-unsigned/`. It then verifies the keystore
  certificate SHA-256 before signing, signs the AAB (`jarsigner -sigfile RELEASE` +
  `jar verified.`) and APKs (`zipalign -P 16` + `apksigner` v2/v3 only, `--v1-signing-enabled
  false`), verifies the certificate SHA-256 on every signed file, verifies via a single entry
  point that every ZIP entry's name and decompressed content SHA-256 is unchanged across all
  three signed artifacts (allowing only `META-INF/MANIFEST.MF`, `META-INF/RELEASE.SF`, and one
  of `META-INF/RELEASE.{RSA,EC,DSA}` on the Play AAB and zero added ZIP entries on APKs, while
  rejecting duplicate entry names), attests provenance for `github.sha`, re-checks `main`
  ancestry, creates `refs/tags/v<version>` at `github.sha` via the Git Refs API and reads it
  back, creates a draft release (`--verify-tag --draft`), uploads and verifies asset
  names/sizes/digests, and finally publishes the draft (`kyFdroid` is built and signed by the
  main F-Droid repository and is not published by this workflow). The canonical verification
  logic lives in `scripts/release_verify.py` and is tested against hostile fixtures (and checked
  for exact heredoc + call-site parity with `release.yml`) in CI via
  `scripts/test_release_verify.py`.
  - **Halfway recovery (if `sign-and-publish` fails after attesting or creating the tag or draft release):**
    a failed release can leave a public provenance record behind, which is harmless and stays. Once
    `refs/tags/v<version>` is created, it is public on GitHub and **must never be deleted or moved**.
    **Never** publish a partial draft release (delete only the unfinished draft release if needed).
    Fix the underlying failure, leave the tag immutable, and bump `versionCode` + `versionName` on
    `main` for a new release.
  - Local release builds can still optionally pass `KY_RELEASE_STORE_FILE` et al. via
    `signingConfigs.release`. Store listing, Data Safety, and reviewer qualification notes live in
    `docs/play-store/` and `fastlane/metadata/android/en-US/`.
- **Dependency verification:** a dependency change regenerates `gradle/verification-metadata.xml`
  locally (`./gradlew --write-verification-metadata sha256` with the CI task list) in its own
  commit, then reruns that task list with an empty `GRADLE_USER_HOME`: a warm cache hides BOM and
  parent POMs that CI fetches. Hash any artifact it still reports from Maven Central or Google's
  Maven directly; never add a blanket `trust`. Never regenerate in CI.
- **Network:** sync goes through `core/sync/HttpSyncApi` on a `DeviceTls` client: HTTPS only,
  the platform trust store plus `CertFloor`, redirects never followed, a bearer token and never a
  cookie. A write without a proof (`X-Ky-Phone-Writer-Proof`, a new one for every request) or without
  naming exactly one version (an ETag, or that there is none yet) is never sent. An ETag here is the server's plain hex SHA-256, unquoted, and goes back in `If-Match` as
  it came. Plain loopback HTTP exists only in unit tests.
  `RecordedServerTest` replays answers KyCalendar's own handlers gave (`kycalendar-server/sync.json`): when a
  route or field changes, record them again from the real server, never write its answers by hand.
- **Background sync:** `sync/SyncScheduling` runs one shared `SyncRunner` from three triggers: a
  hourly network-constrained WorkManager job (`UpdatedReceiver` schedules it after an app update too), an expedited job per wake (`syncNow`), and a 60 s loop
  while `MainActivity` is started. A pass pulls and verifies only; it never pushes. After a change was
  saved, a pass that waits for a running one reads everything again and plans the reminders. The Application provides the runner (`SyncHost`). None while
  signed in means that the store doesn't open: the session alone is checked (`SyncHost.checkSession`),
  the schedule stays armed, the worker retries within
  `MAX_ATTEMPTS`, and the loop tries at each interval. Signed out, nothing runs.
  A pass that didn't get everything is said on the calendar screen (`HostedAccount.behind`).
  Each pass starts with a session check (`SessionKeeper.checked`). The runner leaves every
  row unverified: `CalendarOpener` checks each one when it opens it, and again when any part of it that the
  core is given has changed, whatever its ETag says.
- **Calendar views:** month, week, work week, day and agenda (`ui/CalendarScreen` `CalendarView`, in
  picker order) lay out from `core/view` (pure Kotlin, tested on the JVM) over expanded
  `Occurrence`s; the views never read a Calendar format. Work week (owner, 2026-12-21) is the week
  view's time grid over `CalendarLayout.workWeek`: the Monday of the locale's week holding the
  anchor and the four days after it, so always Monday to Friday; it steps a week at a time. The
  chosen view is saved by name (`rememberSaveable`, `viewFor`), never by ordinal. Every event is one
  semantics node, a button where it opens, with the design §10 spoken label (title, date, time, calendar name), and targets
  are at least 48 dp.
  Synced events reach the views through `core/view/SyncedOccurrences`: each stored object's
  skeleton is expanded by the Go core (`GoCoreExpander`, `Mobile.expandSkeleton`) over the visible
  window and read strictly (`OccurrenceJson`); a row is shown only once
  it opened with its calendar's key in this process, quarantined rows never, and one bad object never hides the rest.
  `ui/HostedCalendar` shows them, and nothing of them while covered or closed; it keeps the place. An event
  opens to a dialog of plain text, with the web's sentences about where it comes from.
- **Readability (360 dp phone, font scales 1.0–2.0):**
  - Titles are the platform's localized date ranges (`DateUtils.formatDateRange`: "Dec 21 – 25",
    the year only outside this year by `CalendarLayout.titleNeedsYear`; TalkBack hears the whole
    range with its year). From 1.5x the title takes its own row.
  - The view picker is a row of equal-height segments with one-line labels in full. When all five
    fit (1x on 360 dp) they fill the width in proportion to their measured labels; otherwise the
    row scrolls, only as far as the chosen view needs.
  - Time grids size the hour gutter to the widest measured label, scale the hour height with the
    font, and keep day columns at least 44 dp × font scale. Beyond that only the days and their
    headings scroll sideways (one shared scroll state, reset when the view changes); the hour
    gutter stays put. Day headings stack the weekday over the date. A grid opens at
    `CalendarLayout.openingMinute`: 8 AM, or the hour of an earlier event on a visible day.
  - Wrapped text goes through `ui/CalendarText.kt` `WordSafeText`: it breaks only between words
    (`TextBreaks`) and otherwise shows one ellipsized line. `CalendarTextMetrics` records each
    layout for `CalendarReadabilityTest` (instrumented, 360 dp at 1.0, 1.5 and 2.0) only while a
    test turns `recording` on; the app never records.
  - Instrumented tests bring a node into view with `scrollIntoView()` (androidTest), which scrolls
    only when a scrolling ancestor holds it: the picker does not scroll at 1x.
- **Go core:** `gocore/KyCalendar` (a submodule; its gitlink is the one record of the KyCalendar
  commit) is built into `calendarcore.aar` by `buildGoCore` (`scripts/build-gocore.sh`: gomobile and
  gobind from that source's `go.mod`, `GOTOOLCHAIN=local`, the NDK in `gocore/NDK_VERSION`). Never
  depend on a prebuilt AAR. The script links with 16 KB segments, which phones with 16 KB memory
  pages and Google Play need, and fails on any other size. `checkGoCorePin` fails when the checkout,
  the gitlink and the built AAR's commit stamp disagree or the checkout has local changes.
- **Event editor:** `ui/EventEditorScreen` edits an `EventDraft` (`core/view`), whose `toFields()`
  is the Go core's `calendar.EventFields` JSON and whose `problems()` mirror
  `calendar.ParseEventInput` so the form never offers what the core refuses; the Go core checks
  again and builds the event. All-day end dates are inclusive in the form, exclusive for the core.
  In Try demo Save stays disabled, with the reason shown.
- **Changing hosted entries (`ui/HostedEditing`, `ui/TaskListScreen`, `core/edit`):** `HostedCalendar` offers it only
  when it is given an `Editing`. `AccountEditing` is the real one; builds without hosted sign-in have none.
  - `StoredEntry` reads the core's JSON of an opened entry. `EditLock` is why one can't be changed here: a shared or
    subscribed calendar, guests, a booking, a room, text of somebody else, or one that can't be read.
  - What the form can't show stays as it is: `RepeatPreset.CUSTOM` offers no preset, and a task sends only what was changed.
  - `EditSession` reads the entry from the server before every save or deletion, and seals only over the version the
    person saw. A lost answer is looked up, never sent blindly again. Every failure keeps the text; `Step` and `Problem`
    say what happened, and only the person chooses between two versions.
  - From the tap on Save until its outcome the form is locked (`Work.sending`), and what is sent is the text at the tap.
  - A save, deletion, or entry found deleted elsewhere is reflected here at once (`LocalCopy`, `LocalStore.replace`) and the reminders are planned
    from it, before the editor closes and without a request. A row a pass stored meanwhile isn't replaced, and a sync pass that fetched an older version before a save uses `LocalStore.etag` + `LocalStore.replace` so it does not overwrite the newer row.
  - One `Work` at a time (`begin`, `end`). Its text, and a save or deletion under way, is kept in
    `calendar_draft.<store ID>.bin` (`DraftKeeper`, `ui/WorkDraft`), sealed under a key that works only while the phone
    is unlocked: every second while typing, when the screen goes, and before anything is sent. What can't be kept isn't
    sent. It is never in saved state or logs.
  - After the app's process ended, the editor opens with that text. A save or deletion cut short is looked up, not sent again.
  - A text ends at the tap: `calendar_draft_over.<store ID>.bin` is on disk before `AccountEditing.end` returns (or the draft file itself is unlinked via `SealedRecord.dropFile` if writing the mark fails, e.g. disk full), and the
    next start deletes the text instead of offering it. The editor closes once the text is off the disk (`Work.ending`). When it can't be removed, the editor stays with the text and says so (`Work.stuck`); after a save it closes anyway.
  - `DraftKeeper.Turn` is taken when a write or deletion is asked for: the newest decides, and a deletion that failed
    never offers the text again. A text belongs to the account it was begun in (`DraftKeeper.Home`), also while
    access is paused, and isn't looked up again. The same account's next sign-in goes on with it; another account can't open it.
  - A try that worked stays with its session, so that text kept late is still known as saved.
  - Once an ending has begun (`Generation`), a text of that sign-in leaves memory and the screen, kept or not, also while
    it is being sent (`AccountEditing.forget`, and `show` for whatever is left), and nothing is begun or brought back for
    it. A session's requests take a token only while its own sign-in stands, so none ever goes out as another account.
- **Repository is public:** no secrets, signing keys or real account data in commits, tests or PR
  text.

## Work Guidance

- Copy patterns from `KyNotes-for-Android` (shell, flavours, CI) and `KyMessages-for-Android`
  (keyring handoff) rather than inventing new ones.
- Changes land through pull requests from worktrees at `.claude/worktrees/<name>`.
- Run Gradle and emulator work memory-capped:
  `systemd-run --user --scope -q -p MemoryMax=8G -p MemorySwapMax=0 -- ./gradlew …`.
- Instrumented tests run on CI's emulator or on the designated test phone, selected with `ANDROID_SERIAL`.

## Verification

- CI (`.github/workflows/ci.yml`): `repository files` (DOX and licence files), `unit tests and
  lint`, `device tests` (an emulator runs the classes named in `scripts/run-device-tests.sh`, and each
  must have run) and `release build (unsigned)`; CodeQL in `codeql.yml`. Locally:
  ```bash
  ./gradlew \
    testKrotriPlayDebugUnitTest testKrotriGithubDebugUnitTest testKrotriFdroidDebugUnitTest testKyFdroidDebugUnitTest \
    testKrotriPlayStagingUnitTest \
    lintKrotriPlayDebug lintKrotriGithubDebug lintKrotriFdroidDebug lintKyFdroidDebug \
    checkExportedComponentsKrotriPlayRelease checkExportedComponentsKyFdroidRelease \
    checkExportedComponentsKrotriPlayStaging :app:assembleRelease
  ```
- `screenshots.yml` runs `scripts/capture-screenshots.sh` when either file changes, or by hand. It takes
  the store listing's phone pictures from Try demo; the chosen ones are in
  `store/play/en-US/images/phoneScreenshots/`.
- `checkGoCorePin` (CI, unit-test job) and the release job's check that every release APK carries
  `lib/arm64-v8a/libgojni.so` and no other ABI.
- `app/lint.xml` documents every suppressed lint check.
- Instrumented tests run on the test phone (`ANDROID_SERIAL`, unlocked first), for example:
  `./gradlew connectedKrotriPlayDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=org.kysecurity.calendar.storage.RoomLocalStoreTest`.
- Compose semantics tests (`app/src/androidTest`) run on the test phone at font scales 1.0, 1.5 and
  2.0: `connectedKrotriPlayDebugAndroidTest`. The test host activity is unexported in
  `app/src/debug/AndroidManifest.xml`, so the exported-components gate stays exact.

## Child DOX Index

None yet.
