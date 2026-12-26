# CI: tests and the APK

Two workflows:

| Workflow | When | What you get |
|---|---|---|
| `build.yml` | every pull request and push to `main`, or "Run workflow" | tests + APK as a workflow artifact (bottom of the run page) |
| `release.yml` | "Run workflow" on `main` only | the same build, then a **draft** release `v<versionName>` with that APK |

## Making a release

1. Raise `versionName` (and `versionCode`) in `app/build.gradle.kts` and merge to `main`.
2. Actions → **Release** → **Run workflow** (branch `main`).
3. When it is green, open Releases: the draft `v<versionName>` holds the APK. Try it,
   edit the notes, then **Publish release**. Publishing creates the tag on the commit
   that was built.

The APK you publish is the one that was built and tested; nothing is rebuilt. The
workflow refuses if the APK would be unsigned or the version was released before
(or a draft for it exists: delete the draft to build it again).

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

Turn it into one line of base64 for the secret. On Linux:

```bash
base64 -w0 originals-release.jks
```

On macOS (its `base64` has no `-w`, and doesn't wrap lines anyway), straight to the clipboard:

```bash
base64 -i originals-release.jks | pbcopy
```

macOS ships no Java, so `keytool` needs a JDK (`/usr/libexec/java_home` says whether
one is installed). Without one, `openssl` (on every Mac) makes an equivalent
PKCS12 keystore; give the same password at both prompts and use it for
`SIGNING_STORE_PASSWORD` and `SIGNING_KEY_PASSWORD`, with alias `originals`:

```bash
openssl req -x509 -newkey rsa:4096 -nodes -keyout key.pem -out cert.pem -days 36500 -subj "/CN=Originals"
```

```bash
openssl pkcs12 -export -inkey key.pem -in cert.pem -name originals -out originals-release.jks && rm key.pem cert.pem
```

Keep a copy of the keystore and its password somewhere safe (a password
manager). Android only installs an update signed with the same key: if the key
is lost, the app has to be uninstalled and set up again (the bucket is the
truth, so that costs one re-check, not data).

Pull requests from forks get no secrets, so their APK is unsigned.
