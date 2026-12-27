# 3araby Saver Data — Release APK Signing

The Android Actions workflow always compiles and runs regression tests. It creates a temporary CI-only key when no release key is configured. A CI-only APK is for testing and **cannot update an installation signed with the original production key**.

## Configure production signing

To create an installable upgrade for existing users, configure the **same original keystore and alias** that signed the currently distributed APK.

Add these repository Actions secrets under **Settings → Secrets and variables → Actions**:

- `RELEASE_KEYSTORE_BASE64`: Base64-encoded bytes of the original keystore file.
- `RELEASE_KEY_ALIAS`: The alias inside that keystore.
- `RELEASE_KEYSTORE_PASSWORD`: The keystore password.
- `RELEASE_KEY_PASSWORD`: The key password (optional; defaults to the keystore password).

Do not put keystore files, passwords, or Base64 values in source control, issues, chat messages, or workflow logs.

### Encode the keystore locally

Linux/macOS:

```bash
base64 -w 0 original-release.keystore
```

PowerShell:

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("C:\path\original-release.keystore"))
```

Copy the resulting Base64 string directly into the `RELEASE_KEYSTORE_BASE64` secret. Add the alias and passwords as separate secrets.

After the secrets are present, push a commit to a `repair/**` branch or manually run the **3araby Android build and regression tests** workflow. The artifact name will end in `release-apk` when the release key was loaded, otherwise it will end in `ci-test-apk`.

## Signing continuity warning

If the original keystore is unavailable, a newly generated key cannot be used as a seamless update for APKs signed by the old key. Users would need to uninstall the old app before installing a differently signed build, which can remove local app data. Keep at least one secure offline backup of the original keystore.

The repository previously contained signing material in its Git history. Rotate any exposed passwords while retaining the same private key and alias; changing a password alone does not change the APK signing identity.
