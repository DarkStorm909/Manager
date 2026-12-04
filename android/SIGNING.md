# Android signing

## Current state — action required

`android/app/kestrel-release-key.p12` **is committed to this repository**, and
the password for it is hardcoded as a fallback in
`android/app/build.gradle.kts`:

```kotlin
storePassword = System.getenv("KESTREL_KEYSTORE_PASSWORD") ?: "<hardcoded>"
```

Anyone who can read this repo can sign an APK that Android will accept as a
legitimate Kestrel update, because Android treats "same signing key" as proof of
identity. Rotating the key is mandatory before the repository is made public.

See `docs/launch-kit.md` §0 — this blocks launch.

## The rule

**Never commit a keystore or a password.** Both belong in GitHub Secrets. The
build must fail loudly when they are absent, never silently fall back to a
committed default.

## Generating a new keystore

Run this locally, **outside the repo**, and keep the resulting file safe. Losing
it means you can never ship an in-place update again.

```bash
keytool -genkeypair \
  -v \
  -keystore kestrel-release.p12 \
  -storetype PKCS12 \
  -alias kestrel \
  -keyalg RSA \
  -keysize 4096 \
  -validity 10000
```

Print the fingerprint and record it — this is how users verify a genuine build:

```bash
keytool -list -v -keystore kestrel-release.p12 -alias kestrel | grep SHA256
```

Expected output looks like `SHA256: AA:BB:CC:...`.

> Use a strong generated password. Do not reuse the one currently in git history.

## Storing it in GitHub Secrets

Settings → Secrets and variables → Actions → *New repository secret*:

| Secret | Contents |
| --- | --- |
| `KESTREL_KEYSTORE_B64` | `base64 -w0 kestrel-release.p12` |
| `KESTREL_KEYSTORE_PASSWORD` | the store password |
| `KESTREL_KEY_ALIAS` | `kestrel` |
| `KESTREL_KEY_PASSWORD` | the key password |

Encoding as base64 avoids binary-secret problems and keeps the file out of the
repository entirely.

## Wiring it into CI

In `.github/workflows/android.yml`, before the Gradle step:

```yaml
      - name: Decode signing keystore
        env:
          KEYSTORE_B64: ${{ secrets.KESTREL_KEYSTORE_B64 }}
        run: |
          if [ -z "$KEYSTORE_B64" ]; then
            echo "::error title=Missing keystore::KESTREL_KEYSTORE_B64 is not set"
            exit 1
          fi
          echo "$KEYSTORE_B64" | base64 -d > "$RUNNER_TEMP/kestrel-release.p12"

      - name: Build Release APK
        working-directory: android
        env:
          KESTREL_KEYSTORE_PATH: ${{ runner.temp }}/kestrel-release.p12
          KESTREL_KEYSTORE_PASSWORD: ${{ secrets.KESTREL_KEYSTORE_PASSWORD }}
          KESTREL_KEY_ALIAS: ${{ secrets.KESTREL_KEY_ALIAS }}
          KESTREL_KEY_PASSWORD: ${{ secrets.KESTREL_KEY_PASSWORD }}
        run: gradle testDebugUnitTest assembleRelease --no-daemon
```

## The Gradle change

Replace the hardcoded fallbacks with **required** environment variables, and put
debug builds back on the default debug key:

```kotlin
fun requiredEnv(name: String): String =
    System.getenv(name) ?: throw GradleException(
        "$name is not set. See android/SIGNING.md — do not hardcode credentials."
    )

signingConfigs {
    create("kestrelRelease") {
        storeFile = file(System.getenv("KESTREL_KEYSTORE_PATH")
            ?: throw GradleException("KESTREL_KEYSTORE_PATH is not set"))
        storePassword = requiredEnv("KESTREL_KEYSTORE_PASSWORD")
        keyAlias = requiredEnv("KESTREL_KEY_ALIAS")
        keyPassword = requiredEnv("KESTREL_KEY_PASSWORD")
        enableV1Signing = true
        enableV2Signing = true
        enableV3Signing = true
    }
}

buildTypes {
    debug {
        // default debug keystore — a debug build must never be able to
        // overwrite a release install
    }
    release {
        isMinifyEnabled = false
        signingConfig = signingConfigs.getByName("kestrelRelease")
    }
}
```

## Removing the leaked key from git

The file is in history, so `git rm` alone is not enough — it stays reachable.

1. Add to `.gitignore`:

   ```
   *.p12
   *.jks
   *.keystore
   android/app/kestrel-release-key.p12
   ```

2. Untrack the current copy:

   ```bash
   git rm --cached android/app/kestrel-release-key.p12
   git commit -m "Remove committed signing keystore"
   ```

3. **Treat the old key as burned.** It exists in the history of a repo that has
   been public. Rewriting history (`git filter-repo`, BFG) removes it from
   *future* clones but not from forks or anyone who already fetched it. Rotation
   is what actually protects users; history rewriting is optional cleanup.

4. Because the key is changing, **existing installs cannot update in place**.
   With current download counts at zero, this is the cheapest it will ever be.
