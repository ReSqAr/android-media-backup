# Originals

Back up your phone's camera folder to your own S3 bucket, as the original files.

Originals copies every photo and video from the camera folder into a folder of an
S3-compatible bucket, one way, like `rclone copy`. It keeps the original file byte for
byte, location data included, and never deletes anything in the bucket.

<p>
  <img src="docs/screenshots/1-backing-up.png" width="200" alt="Backing up: 1,413 photos and videos not in the bucket yet, the current file with its progress ring">
  <img src="docs/screenshots/2-all-backed-up.png" width="200" alt="Everything is backed up">
  <img src="docs/screenshots/3-setup-folder.png" width="200" alt="Setup: choosing the folder in the bucket">
  <img src="docs/screenshots/4-setup-check.png" width="200" alt="Setup: comparing the phone with the bucket before anything is uploaded">
</p>

## What it does

- **Originals only.** Files are read with `setRequireOriginal`, so Android doesn't strip
  the location from photos; the bytes in the bucket are the bytes on the phone.
- **Only counts what the bucket confirmed.** An upload is done when the bucket's ETag
  matches the file's MD5 and a follow-up `HEAD` agrees. A dropped connection never
  marks a file as backed up: the file is checked against the bucket and sent again if needed.
- **Never deletes.** Deleting a photo on the phone leaves the bucket alone. If a photo
  changes on the phone, the old version is first copied to `<folder>.overwritten/`.
- **Picks up existing backups.** Point it at a folder another tool filled and it compares
  first: files already there with the same size and date are adopted, not uploaded again.
- **Easy on the phone.** Wi-Fi only by default (with "Back up now" on mobile data when you
  want it), pauses while the phone is warm, can wait for the charger, and resumes large
  videos part by part after an interruption.
- **Shows what's going on.** How much is left and how long it will take, the file being
  sent, failed files with a reason and retry, and a log you can export.

## Requirements

- Android 14 or newer.
- An S3-compatible bucket and an access key for it. Tested with Hetzner Object Storage;
  any provider that supports `Content-MD5`, multipart uploads and `CopyObject` with
  `If-Match` should work.
- Permissions: photos and videos (full access), photo location, notifications (for the
  progress notification), and unrestricted battery use so long backups aren't stopped.

## Install

Download the APK from the [latest release](../../releases/latest) and open it on the phone
(allow installing from your browser or file manager when asked). Updates install over the
previous version.

The app asks for the endpoint, bucket and access key, lets you pick the folder in the
bucket, shows a comparison of phone and bucket, and only then starts uploading. The access
key is stored with the Android Keystore and never written to the log.

## How it works

The bucket is the truth; the app's database is a cache of what it has seen. Each file moves
through `Pending → Uploading → Synced`; anything uncertain (an upload cut off mid-way, a file
changed during upload) becomes `Dirty` and is checked against the bucket before it is sent
again. Uploads run in a foreground service started by WorkManager, triggered by new photos,
a periodic check and "Back up now".

The design, the decisions behind it and the test results against Hetzner are in
[`docs/logs`](docs/logs) and [`docs/probe`](docs/probe).

| Module | What's in it |
|---|---|
| `core` | the sync rules and state machine, plain Kotlin, no Android |
| `s3` | a small S3 client (SigV4, Content-MD5, multipart) on OkHttp |
| `app` | the Android app: MediaStore, Room, WorkManager, Compose UI |
| `probe` | a command-line tool: check a bucket (only inside a fresh `backup_test_…/` folder, emptied afterwards), or mirror a local folder the way the app does |

## Building

```bash
./gradlew check assembleDebug
```

Needs JDK 21 and the Android SDK (platform 37.1, build-tools 36.1.0). The S3 tests start a
[RustFS](https://github.com/rustfs/rustfs) container through Testcontainers, so Docker has to
be running. CI and releases are described in [`docs/ci.md`](docs/ci.md).

## License

[MIT](LICENSE)
