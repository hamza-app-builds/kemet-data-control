# 3araby Data Saver — In-place Update Signing

## Canonical package identity

This project updates the existing Android application in place. The canonical package/application ID is `com.hamza.kemet.throttle` and the manifest namespace is `com.hamza.kemet.throttle`. Do not rename it to `com.hamza.araby.saverdata` or create a parallel standalone package: that would install a separate app instead of updating the existing one.

The build script enforces `REQUIRED_APP_ID="com.hamza.kemet.throttle"`, and CI verifies the packaged APK identity. Keep this invariant for every update.

## Original release signing key

An in-place update must be signed with the same original signing certificate as the installed release. A different key—even for the same package ID—cannot update the existing installation.

The GitHub Actions workflow reads the original release credentials from these repository Actions secrets:

- `LEGACY_RELEASE_KEYSTORE_BASE64`
- `LEGACY_RELEASE_KEY_ALIAS`
- `LEGACY_RELEASE_KEYSTORE_PASSWORD`
- `LEGACY_RELEASE_KEY_PASSWORD` (optional if identical)
- `LEGACY_EXPECTED_CERT_SHA256`

The workflow verifies the resulting signer fingerprint against the expected certificate before treating an APK as a release-signed artifact.

Never send the keystore, Base64 contents, passwords, or private-key material in chat or commit them to Git. Keep encrypted offline backups. If a password was exposed, rotate the password while preserving the same keypair and certificate.

## CI-only artifacts vs installable updates

When the original signing secrets are absent, GitHub Actions may use a temporary CI-only key so that compilation, JVM tests, live emulator checks, APK packaging, and signature verification can continue. Such an artifact is test evidence only; it is not an in-place update and must not be distributed as a production APK.

A release APK is eligible for in-place installation only when all of the following are true:

1. The packaged application ID is `com.hamza.kemet.throttle`.
2. Its signer certificate matches the original installed release certificate.
3. The required CI and runtime acceptance gates are green.
4. The APK SHA-256 and signer fingerprint are recorded in the release evidence.

Do not generate a new permanent key to work around missing original credentials. If the original key is unavailable, report the signing gate as blocked; do not claim an installable upgrade.
