# Draft 0 — input to the IAIC process (not the design doc)

Imported from the Notion page "Claude Design Document" (Projects / S3 upload
android app), state of 2026-11-21. Kept here verbatim in substance so that the
interview loop and implementing agents can refer to it without Notion access.
Superseded by `2026-12-24_design_media-backup.md` once that exists.

---

Personal Android app (Pixel 11 Pro) that mirrors selected local folders to a
Hetzner Object Storage bucket, keeping the same file layout and filenames
(rclone-style "copy"). Reliable in the background, resumable across flaky
connections. Distributed as a sideloaded APK.

## 1. Goals and non-goals

Goals
- Mirror source folders to a bucket as is: key = prefix + relative path, filenames unchanged.
- Run reliably in the background; degrade sensibly on intermittent connectivity.
- Constant, low memory use (always stream, never load whole files).
- Safe by default: never delete remote data.
- Rebuildable state: losing the local DB must not cause re-uploads or data loss.
- Adopt files already uploaded by other tools (e.g. rclone) without special handling.

Non-goals (for now)
- Two-way sync or downloading to the phone.
- Client-side encryption.
- Play Store distribution.
- Content hashing / deep verification.

## 2. Platform and distribution
- Pixel 11 Pro, sideloaded APK; ADB installs stay allowed. Google developer
  verification enforcement is rolling out (2026 in BR/ID/SG/TH, global 2027) —
  re-check before distributing without a cable.
- Stack: Kotlin, Jetpack Compose, WorkManager, Room, OkHttp (or AWS SDK for Kotlin).

## 3. Storage backend: Hetzner Object Storage
- S3-compatible; custom endpoint (e.g. `https://nbg1.your-objectstorage.com`), path-style.
- Documented exceptions: GetObjectAttributes unsupported; CopyObject only within a bucket.
  HeadObject, ListObjectsV2, `x-amz-meta-*`, ETag format, `x-amz-checksum-*`,
  ListMultipartUploads, AbortIncompleteMultipartUpload lifecycle: not stated → test.
- Rely only on what ListObjectsV2 returns: key, size, last-modified (upload time).

## 4. Core concepts
- Key mapping: `key = <prefix> + <path relative to source root>`; NFC, ≤1024 bytes,
  correct escaping when signing. Empty dirs not represented.
- Single sync rule:
  `needs_upload = no remote object ∨ remote.size ≠ local.size ∨ local.mtime > remote.lastModified + tolerance`
  (≈ rclone `--update --use-server-modtime`). Limitations: same-size edit with old
  mtime undetected; `touch` → one re-upload; overwrite loses old version unless
  bucket versioning; needs a roughly correct clock.
- DB is a cache: scan cache, in-flight multipart state, failure counts, backoff,
  last stats. "Synced" is derived from the last remote listing.

## 5. Three loops
1. Scan (MediaStore preferred; skip IS_PENDING; content-URI trigger + 15 min periodic).
2. Upload (everything the rule selects).
3. Remote listing (paginated, streamed; re-queues missing / size-mismatched; never deletes).

## 6. Upload design
- Multipart ≥ 5 MiB parts (e.g. 8 MiB), ≤ 10,000 parts; small files single PUT.
- Stream parts by offset via `FileChannel`; one part buffer.
- Resumable: persist uploadId + completed parts (number, ETag).
- Re-check size+mtime before Complete; on change abort and re-queue.
- Orphan cleanup via ListMultipartUploads + Abort.
- Gates (unmetered, battery, charging) as WorkManager constraints; "sync now anyway".
- Failures: network/5xx → per-file exponential backoff with jitter; 403 → circuit
  breaker + notify; local read error → mark failed, continue; breaker opens after
  N consecutive failures, half-opens after cooldown.
- Foreground-typed worker; Android 15 caps `dataSync` FGS at ~6 h/day → must resume.
- Battery-optimization exemption. Credentials encrypted via Android Keystore.

## 7. UI
- One card per target: synced, not yet synced (count, size), next sync, last
  success, attention state (paused, gate blocking, auth failed, N failed).
- Details: config + stats (failures, progress, history). Pause/resume per target.

## 8. Adoption and recovery
Rescan → list remote → apply rule → upload only unmatched → abort orphaned
multipart uploads. Foreign uploads (rclone) adopted if key layout matches;
otherwise adjust prefix or rename once via server-side CopyObject.

## 9. Testing strategy
1. Pure Kotlin/JVM core (loops, rule, backoff, breaker, multipart state machine, gates) with fakes.
2. S3 layer vs MinIO (Testcontainers) + Toxiproxy; final smoke test on a throwaway Hetzner bucket.
3. Android: Robolectric, WorkManager test lib, emulator / real phone via wireless ADB.

## 10. Open questions (as in draft 0)
- HeadObject? `x-amz-meta-*`? ETag format? ListMultipartUploads/Abort?
  AbortIncompleteMultipartUpload lifecycle? last-modified = upload time, clock skew?
  Bucket versioning? MediaStore vs all-files access?

## 11. Future work
Deep verify (hash), rename detection + CopyObject, optional delete-mirroring with
max-delete limit, rclone-crypt compatible encryption, bandwidth limits, per-target schedules.
