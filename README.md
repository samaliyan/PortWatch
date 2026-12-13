# PortWatch

Android app to watch your servers and get an alert when something goes down.

## What it checks

- **Ping**: is the machine online (skipped while a VPN is on)
- **TCP ports**: is the port open, like `telnet host port`
- **Protocol checks**:
  - **HTTP / HTTPS**: up for status 100–399 or 401 (optional path, redirects not followed).
    HTTPS also needs a valid certificate; it warns 14 days before the certificate expires.
    "Accept self-signed certificates" is available per check.
  - **TLS**: handshake and certificate on any port (993, 465, 8443…)
  - **DNS**: sends a query (default `example.com`); any well-formed answer is up,
    including "no such name" and "refused" (the server is running)
  - **UDP**: down when the server says the port is closed; optionally also when it does not reply
  - **SSH, FTP, SMTP, POP3, IMAP**: checks the server's greeting (over TLS on 465/990/993/995)

A failed check is tried once more before it counts as down. Checks never wait longer than the
timeout allows, and they are paused (not reported down) when the phone has no network or a VPN
blocks direct access.

## Using it

- **Servers** tab: overall status at the top, problems first. Pull down to check everything,
  tap a server for details and recent outages.
- **Background monitoring**: checks at the chosen interval (30 s to 24 h) and alerts on changes.
  It keeps the processor awake so checks run on time; turn battery optimization off for
  PortWatch for reliable alerts (Settings → Reliability shows what is missing).
- **History**: outages with their duration, or every up/down change, per server.
- **Settings**: interval, timeout, recovery alerts, export/import of the server list, updates.

## Build

Push to `main`. The workflow in `.github/workflows/build.yml` runs the unit tests, builds
`PortWatch.apk` and publishes it under Releases as `v<versionName>` (from `app/build.gradle.kts`).

- **Bump both `versionName` and `versionCode` for each release.** If a release for the
  versionName already exists, nothing is published (the existing APK is never replaced).
  The build fails if versionCode is not higher than in the previous release.
- Pushing a tag `v1.2.3` also publishes, but only if it matches versionName.
- Running the workflow by hand (Actions → Build APK → Run workflow) also renders screenshots of
  the main screens (Paparazzi) without publishing.

Local build: Android Studio → Open this folder → Run, or `./gradlew assembleDebug`.
The build needs JDK 21 (Gradle 9, Android Gradle Plugin 9). The app targets Android 16 (API 36)
and runs on Android 8.0 and newer.
Unit tests: `./gradlew testDebugUnitTest`.

## Signing key (required)

Every release must be signed with the same key, or Android refuses to install an update
over the old app. The key is kept in GitHub Secrets, not in the repo:

Settings → Secrets and variables → Actions → New repository secret

- `SIGNING_KEYSTORE_BASE64`: the keystore file, Base64-encoded
- `SIGNING_PASSWORD`: the keystore password (also used as the key password)
- `SIGNING_ALIAS` (optional): the key alias, if it is not `portwatch`

Keep a backup of the keystore. If it is lost, users must uninstall and reinstall once.
Version 1.0.0 was signed with a temporary key: users of 1.0.0 must uninstall it once.

## In-app updates

The app checks GitHub Releases at most every 12 hours. Before installing, it checks the
download's SHA-256, that it is PortWatch, that it is newer, and that it is signed with the
same key.
