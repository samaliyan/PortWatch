# PortWatch

Simple Android app to watch your servers.

- Ping and TCP port checks (like `telnet host port`)
- Protocol checks: HTTP, HTTPS, TLS, DNS, UDP, SSH, FTP, SMTP, POP3, IMAP
  - HTTP/HTTPS: up for status 100–399 (optional path, redirects not followed)
  - HTTPS/TLS: certificate must be valid for the host; goes down 7 days before it expires
  - DNS: sends a query (default `example.com`); any answer, even "no such name", is up
  - UDP: down only when the server says the port is closed (silence counts as up)
  - SSH/FTP/SMTP/POP3/IMAP: checks the server's greeting
- Background monitoring at any interval (10s and up)
- Notification when a check goes down, and when it comes back
- History of every up/down change, with outage duration
- One tap "Check all", or tap a server card to check just that server

## Build

Push to GitHub. The workflow in `.github/workflows/build.yml` builds `PortWatch.apk`
and publishes it under Releases as `v<versionName>` (from `app/build.gradle.kts`).
Bump `versionName` and `versionCode` for each new version.

Local build: Android Studio → Open this folder → Run.

## Signing key (required)

Every release must be signed with the same key, or Android refuses to install an update
over the old app. The key is kept in GitHub Secrets, not in the repo:

Settings → Secrets and variables → Actions → New repository secret

- `SIGNING_KEYSTORE_BASE64`: the keystore file, Base64-encoded
- `SIGNING_PASSWORD`: the keystore password

Keep a backup of the keystore. If it is lost, users must uninstall and reinstall once.
