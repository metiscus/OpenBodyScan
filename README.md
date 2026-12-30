# OpenBodyScan

Offline-first, cloud-free Android companion app for the **WL_SCLBO** (Wyze BodyScan Core) 8-electrode dual-frequency BIA smart scale.

- **Repository:** <https://github.com/metiscus/OpenBodyScan>
- **License:** GNU Affero General Public License v3.0 or later (`AGPL-3.0-or-later`)

> **Disclaimer:** OpenBodyScan is an independent, clean-room interoperability project. It is **not** affiliated with, endorsed by, or sponsored by Wyze Labs, Inc. or any scale manufacturer.

## Privacy & F-Droid Posture
- **Zero cloud / zero account / zero telemetry**
- **No `INTERNET` permission** and **no `ACCESS_NETWORK_STATE` permission**
- **No proprietary SDKs, Play Services, or binary blobs**
- **Non-destructive history sync by default** (does not acknowledge/clear stored `0xA825` history unless explicitly requested; when draining, SQLite commit completes **before** sending the ACK)
- **Clean-room analytics engine (`open-v1.0`)** with explicit provenance tags (`scale`, `derived_exact`, `estimated_open`)
- **Reproducible F-Droid builds:** Google encrypted `dependenciesInfo` is disabled in `app/build.gradle.kts`, and no `gradle-wrapper.jar` binary is committed.
- **F-Droid metadata:**
  - Fastlane store metadata & 512×512 icon: [`fastlane/metadata/android/en-US/`](fastlane/metadata/android/en-US/)
  - Draft `fdroiddata` recipe: [`fdroid/org.openbodyscan.app.yml`](fdroid/org.openbodyscan.app.yml)

## Architecture
- **`:core`** (Pure Kotlin/JVM, zero Android deps):
  - `org.openbodyscan.core.wfap` — WFAP v2 framing, fragmentation/reassembly, ephemeral NIST P-256 ECDH, XOR-salt HKDF-SHA256, 16-byte-IV AES-128-GCM with strict replay protection
  - `org.openbodyscan.core.protocol` — Little-endian `0xA8xx` TLV codecs (`0x0016` TX / `0x0122`+`0x0016` RX), advertisement parser, session state machine
  - `org.openbodyscan.core.analytics` — Pluggable `ReportEngine`, clean-room `OpenCleanRoomEngine` (`open-v1.0`), CSV/JSONL formatters
- **`:app`** (Android `org.openbodyscan.app`, Material 3, minSdk 26, targetSdk 34):
  - Serialized FIFO GATT transport with MTU 247 negotiation, CCCD indications, status-133 retry backoff, and persistent WFAP v2 session reuse
  - Local SQLite storage (WAL mode, foreign keys, deduplication unique index)
  - Optional on-device **Health Connect** export (Android 14+ built-in `HealthConnectManager`, OFF by default, zero extra dependencies, zero network access)
  - Full-page PDF report renderer with **Save PDF** (document picker) and **Share** (native share sheet)
  - Live weigh-in with Guest Mode, history sync & unassigned claim flow, trends, goals, multi-user CRUD (up to 8 users), and redacted BLE diagnostics

## Open Hardware Limitation
Initial provisioning/binding on a factory-reset `WL_SCLBO` scale without the vendor app has not been verified. Already-provisioned scales work fully offline over WFAP v2 with zero cloud credentials.

## Downloads
Signed, installable Android APKs (with SHA-256 checksums) are published on [GitHub Releases](https://github.com/metiscus/OpenBodyScan/releases). Every push and pull request to `master` also runs unit tests and builds verification APKs in GitHub Actions.

## Build & Test
```bash
# Run pure JVM protocol, crypto, loopback, and analytics tests
gradle --no-daemon :core:test

# Run Android unit tests and build debug APK
gradle --no-daemon :app:testDebugUnitTest :app:assembleDebug

# Build unsigned release APK (F-Droid style)
gradle --no-daemon :app:assembleRelease
```
To build a signed release APK locally, set the optional environment variables `OBS_KEYSTORE_PATH`, `OBS_KEYSTORE_PASSWORD`, `OBS_KEY_ALIAS`, and `OBS_KEY_PASSWORD` before running `:app:assembleRelease`. When they are unset, release builds remain unsigned to preserve reproducible F-Droid builds.

*(In offline environments with a read-only dependency cache, pass `--offline`, `GRADLE_USER_HOME`, and `GRADLE_RO_DEP_CACHE` as needed.)*

## License
Licensed under the **GNU Affero General Public License v3.0 or later** (`AGPL-3.0-or-later`). See [LICENSE](LICENSE).
