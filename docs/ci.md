# CI: tests and the APK

`.github/workflows/build.yml` runs `./gradlew check assembleRelease` and keeps the APK.

| Trigger | What you get |
|---|---|
| Pull request | Tests + APK as a workflow artifact (bottom of the run page) |
| Push to `main` | The same |
| Tag `v<versionName>` (e.g. `v0.4.0`) | The same, then a GitHub release with the APK attached |
| "Run workflow" button | The same as a push, for any branch |

A release refuses to publish if the tag doesn't match `versionName` in
`app/build.gradle.kts`, or if the APK would be unsigned.

## Release key

The key never goes into the repository. Gradle reads it from the environment
(`SIGNING_STORE_FILE`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`,
`SIGNING_KEY_PASSWORD`); without them the release APK is unsigned.

Repository secrets (Settings → Secrets and variables → Actions):

| Secret | Value |
|---|---|
| `SIGNING_KEYSTORE_BASE64` | the keystore file, base64 on one line |
| `SIGNING_STORE_PASSWORD` | keystore password |
| `SIGNING_KEY_ALIAS` | key alias, e.g. `originals` |
| `SIGNING_KEY_PASSWORD` | key password (for PKCS12 the same as the store password) |

Making a key (any machine with a JDK):

```bash
keytool -genkeypair -v -storetype PKCS12 -keystore originals-release.jks -alias originals -keyalg RSA -keysize 4096 -validity 36500 -dname "CN=Originals"
```

```bash
base64 -w0 originals-release.jks
```

Keep a copy of the keystore and its password somewhere safe (a password
manager). Android only installs an update signed with the same key: if the key
is lost, the app has to be uninstalled and set up again (the bucket is the
truth, so that costs one re-check, not data).

Pull requests from forks get no secrets, so their APK is unsigned.
