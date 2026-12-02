# RoadLens Security, Dependency Integrity, SBOM & Release Verification

This document describes the dependency vulnerability scanning, Gradle dependency verification, Android manifest/network hardening, release APK security inspection, and CycloneDX SBOM pipeline configured for **RoadLens**.

---

## 1. Dependency Vulnerability Scanning Evaluation & Implementation

### Tool Evaluation: OWASP Dependency-Check vs. Trivy + CycloneDX SBOM
| Criterion | OWASP Dependency-Check Gradle Plugin | CycloneDX Gradle Plugin + Trivy (`sbom`) |
| --- | --- | --- |
| **Android / Gradle Resolution** | Scans Gradle configurations directly; can struggle or emit false positives on Android AAR/KMP coordinates without manual CPE suppression. | `org.cyclonedx.bom` resolves Gradle's exact `releaseRuntimeClasspath` graph (147 components, including direct & transitive AAR/JAR libraries and PURLs). |
| **CI Performance & Reliability** | Requires downloading/updating the NVD database (~hundreds of MB) or provisioning an NVD API key to avoid severe rate limits. | Trivy `v0.36.0` downloads compact pre-indexed vulnerability DBs in seconds with zero API key requirements. |
| **Actionability & Output** | HTML/JSON/SARIF reports; frequent maintenance of suppression XMLs. | Table report (`CRITICAL,HIGH,MEDIUM`) listing exact dependency name, installed version, CVE ID, severity, and fixed version, plus SARIF (`CRITICAL,HIGH`) for CI gating. |
| **CI Integration Overhead** | Duplicate vulnerability engine alongside existing `aquasecurity/trivy-action`. | Reuses existing pinned `aquasecurity/trivy-action` (`v0.36.0`), avoiding duplicate scanning tools and keeping maintenance unified. |

**Decision:** RoadLens uses **`org.cyclonedx.bom` (`3.6.1`)** to generate a CycloneDX `1.6` SBOM for `releaseRuntimeClasspath`, paired with **`aquasecurity/trivy-action` (`v0.36.0`, pinned by SHA)** scanning `scan-type: 'sbom'`.

- **Gating policy (KPI 4.5 / 4.6):**
  - `CRITICAL,HIGH,MEDIUM` vulnerabilities are recorded into `trivy-sbom-report.txt` (`exit-code: '0'`) for visibility into dependency names, versions, severity, and available fixes.
  - `CRITICAL,HIGH` vulnerabilities fail the `release-security-audit` CI job (`exit-code: '1'`) and emit `trivy-sbom-results.sarif`.
  - Both reports are uploaded via `actions/upload-artifact@v6` with `if: always()`.

---

## 2. Gradle Dependency Integrity (Verification Metadata)

RoadLens enforces cryptographic checksum and PGP signature verification for all Gradle plugins and dependencies using:
- [`gradle/verification-metadata.xml`](../gradle/verification-metadata.xml)
- [`gradle/verification-keyring.keys`](../gradle/verification-keyring.keys) (75 audited ASCII-armored PGP public keys)

### Configuration Choices
- `<verify-metadata>true</verify-metadata>` and `<verify-signatures>true</verify-signatures>` verify POM/module metadata and artifacts.
- `<key-servers enabled="false"/>` ensures deterministic, reproducible CI and developer builds without external HKP keyserver network flakiness.
- `<trusted-artifacts>` is restricted strictly to non-executable IDE attachments (`.*-sources[.]jar`, `.*-javadoc[.]jar`) and the local `gradle:gradle` IDE distribution.
- `<ignored-keys>` contains only two upstream keys (`530AA5F25C25011F` and `E88979FB9B30ACF2`) that were unreachable on the Ubuntu HKP keyserver; every artifact signed by those keys is pinned by explicit SHA-256 checksum in `<components>`.
- `org.bouncycastle:bc-jdk18on-bom:1.80.2` POM SHA-256 (`5f59cc51b21d92ddc08cc93b488983ea43dd211fe8d950335ef31bcdd7b15b47`) was independently verified against Maven Central (`https://repo1.maven.org/maven2/org/bouncycastle/bc-jdk18on-bom/1.80.2/bc-jdk18on-bom-1.80.2.pom`) because the Google repository mirror omitted its `.asc` signature file.

### Maintaining Dependency Verification When Upgrading Libraries
**Never** accept generated checksums blindly or disable verification to silence a build error. When adding or upgrading a dependency:

1. Ensure the upgrade is intentional (e.g., security fix in `gradle/libs.versions.toml`).
2. Temporarily generate updated verification entries with keyservers enabled only during maintenance:
   ```bash
   ./gradlew --write-verification-metadata pgp,sha256 --export-keys :app:cyclonedxDirectBom :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease
   ```
3. Inspect the `git diff` of `gradle/verification-metadata.xml` and `gradle/verification-keyring.keys`:
   - Confirm newly added PGP key fingerprints and UIDs match the official publisher (e.g., Google/Android, JetBrains, Microsoft, MapLibre, Square, Apache).
   - For any SHA-256-only entries (no PGP `.asc`), verify the hash directly against Maven Central or `dl.google.com`.
   - Restore `<key-servers enabled="false"/>` and delete any temporary binary `gradle/verification-keyring.gpg` file (keep only the ASCII-armored `.keys` file).
4. Re-run a clean verification build **without** `--write-verification-metadata`:
   ```bash
   ./gradlew :app:cyclonedxDirectBom :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease --no-daemon
   ```

---

## 3. Android Manifest & Network Security Hardening

### Manifest (`app/src/main/AndroidManifest.xml`)
- **Preserved required permissions:** `CAMERA`, `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, `INTERNET`, `ACCESS_NETWORK_STATE` (required for RoadLens CameraX/ONNX scanning, GPS tagging, and MapLibre/geocoding).
- **Backup & data extraction:** `android:allowBackup="false"` paired with `backup_rules.xml` and `data_extraction_rules.xml` explicitly excluding `database` (`.`) and `file` (`evidence/`).
- **Exported components:** Only `.MainActivity` (`MAIN` / `LAUNCHER` intent-filter) is `android:exported="true"`. `androidx.core.content.FileProvider` is `android:exported="false"` with `grantUriPermissions="true"`.

### Network Security Configuration
- **Release / Default (`app/src/main/res/xml/network_security_config.xml`):**
  - `android:usesCleartextTraffic="false"` in `AndroidManifest.xml`.
  - `<base-config cleartextTrafficPermitted="false">` trusting `<certificates src="system" />` only.
  - No custom `TrustManager`, `HostnameVerifier`, or trust-all SSL logic exists in the codebase.
  - No static certificate pinning is configured (avoiding bricked clients without a managed pin-rotation infrastructure).
- **Debug-only (`app/src/debug/res/xml/network_security_config.xml`):**
  - Permits cleartext HTTP strictly for `127.0.0.1` and `localhost` (`includeSubdomains="false"`) to support local MockWebServer / `HttpServer` instrumented tests (`LocationSearchHelperInstrumentedTest`). This file is excluded from release builds.

---

## 4. CycloneDX SBOM Generation

Configured in `gradle/libs.versions.toml` and `app/build.gradle.kts` via `org.cyclonedx.bom` (`3.6.1`):
- Task: `:app:cyclonedxDirectBom`
- Scope: `releaseRuntimeClasspath`
- Outputs (CycloneDX `1.6`):
  - `app/build/reports/cyclonedx/roadlens-sbom.cdx.json`
  - `app/build/reports/cyclonedx/roadlens-sbom.cdx.xml`
- Uploaded in CI as artifact `roadlens-sbom-cyclonedx` (`if: always()`).

---

## 5. Release APK Security Inspection

`scripts/InspectReleaseApk.java` runs in the `release-security-audit` CI job against `app/build/outputs/apk/release/app-release-unsigned.apk` using Android SDK `aapt2`:
- Verifies `android:debuggable` is absent/false (`CRITICAL` on failure).
- Verifies `android:allowBackup="false"` (`HIGH` on failure).
- Verifies `android:usesCleartextTraffic` is false/absent (`CRITICAL` on failure).
- Checks all merged manifest permissions against the approved RoadLens allowlist (`HIGH` on unexpected permission).
- Audits exported components (`CRITICAL` if any component other than launcher `MainActivity` or permission-restricted `ProfileInstallReceiver` is exported).
- Resolves the compiled `android:networkSecurityConfig` resource ID (including obfuscated release paths such as `res/8G.xml`), confirming `cleartextTrafficPermitted=false`, system CAs only, and no `127.0.0.1`/`localhost` leakage (`CRITICAL`/`HIGH`).
- Scans APK entries and non-binary text/DEX/properties files for keystores/private key extensions and secret regex patterns (`CRITICAL`, with matched values redacted).
- Emits `release-apk-security-report.md` and `release-apk-security-report.json` (uploaded as `roadlens-release-apk-security-reports` with `if: always()`). **The release APK itself is never uploaded or published.**
