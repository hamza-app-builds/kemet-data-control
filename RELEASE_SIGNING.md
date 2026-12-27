# 3araby Saver Data — Standalone Release Signing

This project builds a standalone Android app with application ID `com.hamza.araby.saverdata`. Its Java/R namespace remains `com.hamza.kemet.throttle`; the build renames the packaged manifest ID so the new app can be installed alongside the older app.

## Permanent signing key

A permanent release must use one newly generated keystore that is retained securely and reused for every future update of this standalone app. Do not generate a new key for each release.

Create the keystore locally (keep the file and passwords private):

```bash
keytool -genkeypair -v -keystore 3araby-release.keystore -alias 3araby-release -keyalg RSA -keysize 3072 -validity 10000
base64 -w 0 3araby-release.keystore
```

On PowerShell, encode it with:

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes(".\\3araby-release.keystore"))
```

Add repository Actions secrets under **Settings → Secrets and variables → Actions**:

- `RELEASE_KEYSTORE_BASE64`: Base64 bytes of the permanent keystore.
- `RELEASE_KEY_ALIAS`: `3araby-release` (or the alias you chose).
- `RELEASE_KEYSTORE_PASSWORD`: keystore password.
- `RELEASE_KEY_PASSWORD`: private-key password (optional if identical).

Never send the keystore, Base64 string, or passwords in chat or commit them to Git. Keep at least two encrypted offline backups. Losing the key prevents future in-place updates of this standalone app.

## CI vs Release

When repository secrets are absent, GitHub Actions deliberately creates a temporary CI-only signing key for test artifacts. Those artifacts are not permanent releases and must not be distributed as updateable production builds. When all required secrets are present, the workflow labels the artifact `release-apk`.

The standalone package ID is `com.hamza.araby.saverdata`; it does not replace or update an installation using the legacy ID `com.hamza.kemet.throttle`.
