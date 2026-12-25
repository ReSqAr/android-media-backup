# Design — media backup app (v1)

Status: **draft for sign-off**. Decisions are traced in
`2026-12-24_log_media-backup.md` (Q1…Q7); draft 0 is
`2026-12-24_draft0_media-backup.md`. Anything here not covered by a logged
decision is a gap I filled; flag it if it surprises you.

---

## 1. Intuition

The app is a **one-way reconciler** with a memory. It keeps a per-file status
table that records what it last learned about each camera file, and it works
that table off until every local file has a matching object in the bucket.

```
   MediaStore (DCIM/Camera)              Hetzner bucket (prefix)
            │ scan                                │ HEAD / list
            v                                     v
   ┌──────────────────────── status table ─────────────────────────┐
   │  Dirty ─check─> Pending ─upload─> Synced          Failed       │
   └────────────────────────────────────────────────────────────────┘
            │                                     ^
            └──────── drain: upload newest first ─┘   (never deletes)
```

Three ideas carry the whole design:

1. **The bucket is the truth, the table is a cache.** `Synced` means "matched
   when last checked". A wiped DB is rebuilt by one full reconcile with zero
   re-uploads (adoption = recovery).
2. **Uncertainty is a state.** Whenever we cannot know what happened (crash,
   timeout on Complete, file changed), the file becomes `Dirty`, and `Dirty`
   is always checked against the bucket before anything is uploaded.
3. **Nothing fails silently.** Every reason the app is not making progress is
   an *attention* state on the card, and a notification if it persists.

## 2. Goals, non-goals, success criteria

### 2.1 Goals (v1)

- Mirror `DCIM/Camera/` (images + videos, ~20k files, ~80 GB) to
  `key = prefix + relative path`, filenames unchanged (`rclone copy` semantics).
- **Lossless**: bytes identical to the originals, *including location metadata*.
- Adopt the existing (mostly complete) rclone upload under the chosen prefix
  without re-uploading.
- Backup within the same day, unattended. "Back up now" for faster progress.
- Never delete or overwrite remote data without archiving it first.
- Constant memory; resumable over flaky networks and process death.

### 2.2 Non-goals (v1)

Two-way sync, downloads, deletion mirroring, encryption, content hashing /
deep verify, rename detection, bandwidth limits, multi-target UI, include/
exclude filters, Play Store release. The data model does not block any of
them (several targets, Play policy constraints are respected now).

### 2.3 Success criteria

| # | Criterion | How we check it |
| --- | --- | --- |
| S1 | Setup against the existing bucket: already-uploaded files become `Synced`, 0 bytes re-uploaded | setup preview + event log |
| S2 | Uploaded photo/video bytes are identical to the originals, GPS included | instrumented test (§9.4) |
| S3 | 80 GB backfill completes unattended (Wi-Fi + charging), across interruptions | manual run on the phone |
| S4 | A new photo reaches the bucket the same day without opening the app | manual observation |
| S5 | Every stopping condition is visible on the card within one run; stale > 24 h → notification | core tests (§9.1) + manual |
| S6 | Heap stays flat during upload (one 8 MiB part buffer per upload) | profiler during S3 |

## 3. Context

### 3.1 Current state

Empty repository. Draft 0 exists. Hetzner's S3 behaviour has been probed
(§3.3); everything the design relies on holds.

### 3.2 Constraints

- Pixel 11 Pro (current Android), sideloaded APK; **Play Store eventually**,
  so no design that depends on `MANAGE_EXTERNAL_STORAGE` or on prompting for
  battery-optimisation exemption directly.
- Source access via **MediaStore** (Q1). Bytes only via
  `MediaStore.setRequireOriginal(uri)` + `ACCESS_MEDIA_LOCATION`.
- Long-running **foreground service** (`dataSync`) for uploads (Q4); Android
  caps `dataSync` at ~6 h / 24 h.
- Bucket is shared with lots of other data → no bucket-wide settings.

### 3.3 Backend facts (confirmed by the probe, 2026-12-25)

Report: `docs/probe/2026-12-25_hetzner_report.md`.

| Fact | Used by |
| --- | --- |
| Wrong `Content-MD5` → `BadDigest`, object not created (PUT and UploadPart) | integrity, §6.3 |
| ListMultipartUploads + AbortMultipartUpload work | orphan cleanup, §6.5 |
| CopyObject honours `x-amz-copy-source-if-match` (else `PreconditionFailed`) | archive, §6.4 |
| Clock skew phone ↔ server < 1 s | sync-rule tolerance = skew + 2 s, §5.4 |
| Multipart `LastModified` = completion time | sync rule (safe either way) |
| `LastModified`: listing in ms, HEAD in s | **truncate to seconds; ETag is identity** |
| Vanished upload → `NoSuchKey` (not `NoSuchUpload`) | `:s3` maps both to `NoSuchUpload` |
| Single-part ETag = MD5; multipart = `md5(part md5s)-N` | future deep verify |

## 4. Architecture

### 4.1 Modules

```
  :app  (Android)  ──depends on──>  :core  (pure Kotlin/JVM)  <──implements── :s3 (JVM, OkHttp)
    MediaStore adapter                 model, sync rule,                         SigV4, ObjectStore
    Room StateStore                    state machine, drain,                     XML pull parsing
    workers, FGS, notifications        uploader, policies,
    Keystore credentials               attention derivation
    Compose UI
                                    :probe (JVM CLI) ──uses──> :s3
```

`:core` owns *all* decisions and contains no Android imports; it talks to the
world only through ports (§5.1). `:app` and `:s3` are adapters without
business logic. This is the boundary that makes the core testable on a laptop
against fakes and MinIO.

### 4.2 Why this split

The essential complexity of the app is the state machine under failure
(crash, ambiguity, concurrent edits). Keeping it in one pure module lets us
test it with deterministic fakes and fault injection, including "crash at
every step" sequences, which is impractical on a device. Android-specific
complexity (permissions, foreground starts, MediaStore quirks) is real but
local and stays in `:app`.

## 5. Interfaces and data model

### 5.1 Ports (owned by `:core`)

```kotlin
interface MediaSource {                       // :app → MediaStore
    fun scan(folder: Folder, since: Generation?): Sequence<LocalFile>   // streamed
    fun stat(id: MediaId): LocalFile?                                   // re-check before Complete
    fun open(id: MediaId): RandomAccessSource     // requireOriginal; throws LocationAccessDenied
    fun version(): String                         // MediaStore volume version
}
interface ObjectStore {                       // :s3
    fun head(key: Key): RemoteObject?
    fun list(prefix: String): Sequence<RemoteObject>                    // paginated, streamed
    fun put(key: Key, body: Part): RemoteEtag                           // Content-MD5 always
    fun createMultipart(key: Key): UploadId
    fun uploadPart(key: Key, id: UploadId, n: Int, body: Part): RemoteEtag
    fun complete(key: Key, id: UploadId, parts: List<PartEtag>): RemoteEtag
    fun abort(key: Key, id: UploadId)
    fun listMultipartUploads(prefix: String): Sequence<PendingUpload>
    fun copy(from: Key, to: Key, ifMatch: RemoteEtag)
    fun serverTime(): Instant                                           // Date header
}
interface StateStore { /* records, sessions, target meta, events — §5.3 */ }
interface Clock { fun now(): Instant }
```

Errors cross the ports as a sealed `StoreError` (`Transient`, `Auth`,
`BadDigest`, `NoSuchUpload`, `PreconditionFailed`, `Ambiguous`) so that
classification (§7.1) is a single `when` in the core.

### 5.2 Key mapping

```
relPath = RELATIVE_PATH.removePrefix(target.folder) + DISPLAY_NAME     (NFC)
key     = target.prefix + relPath
archive = target.prefix.trimEnd('/') + ".overwritten/" + relPath + "." + etag

  prefix "phones/pixel11/camera/", file DCIM/Camera/PXL_1.jpg
    key     phones/pixel11/camera/PXL_1.jpg
    archive phones/pixel11/camera.overwritten/PXL_1.jpg.5d41402a…
```

The prefix is a literal string (setup suggests a trailing `/`). Keys longer
than 1024 UTF-8 bytes, or two local files mapping to the same NFC key, put the
file into `Failed` with that reason.

### 5.3 Persistent data (Room, in `:app`)

| Table | Columns (essential) | Notes |
| --- | --- | --- |
| `remote` | endpoint, region, bucket, accessKeyId, secretCiphertext | secret: AES-GCM, key in Android Keystore |
| `target` | id, folder, prefix, gates, paused, scanGeneration, mediaStoreVersion, lastFullReconcile, lastDrainSuccess | one row in v1 |
| `file` | targetId, relPath, mediaId, size, mtimeSec, state, remoteSize?, remoteLastModified?, remoteEtag?, attempts, nextAttemptAt, lastError | PK (targetId, relPath) |
| `upload_session` | targetId, relPath, uploadId, size, mtimeSec, partSize, createdAt | at most one per file |
| `upload_part` | sessionRef, partNumber, etag, size | |
| `event` | ts, level, targetId?, kind, message | capped: 30 days / 20k rows |

Because everything except `remote` and `target` config is a cache, schema
migrations may be destructive for those tables (the next full reconcile
rebuilds them; lost sessions become orphans, which §6.5 cleans up).

### 5.4 The sync rule

```
matches(local, remote) =
      remote != null
   && remote.size == local.size
   && local.mtimeSec <= remote.lastModified + tolerance
tolerance = |measured clock skew| + 2 s          // skew measured every run (§6.2)
```

This is rclone's `--update --use-server-modtime`. The tolerance is also a blind
spot (a same-size edit within it after an upload looks uploaded), so it is
kept as small as the measured skew allows instead of a fixed 2 minutes.
Limitations accepted: a same-size edit with an mtime older than the upload is
missed; a `touch` causes one harmless re-upload (with archive).

## 6. Behaviour

### 6.1 Per-file state machine (Q3b)

```
 scan: new, or size/mtime differ from row       startup: Uploading → Dirty
        │
        v
     Dirty ──resolve: matches──────────────────────────────> Synced
        │ resolve: !matches                                    │
        v                                                      │ full reconcile:
    Pending ──picked (newest mtime first)──> Uploading         │ object gone or
        ^                                       │              │ !matches
        ├────── Transient / BadDigest (backoff) ┤ <────────────┘ (→ Pending)
        │                                       ├─ Ambiguous / LocalChanged ──> Dirty
        │                                       ├─ Uploaded ──> Synced
        │                                       └─ Unreadable / KeyInvalid ──> Failed
     Failed ── file changes, or "retry" in UI ──> Dirty
```

Local deletion (or trash) deletes the row; the remote is untouched. The
transition function is pure: `next(record, event) -> record`, unit-tested
exhaustively over the `(state, event)` table.

### 6.2 The drain (one worker run)

Plan-and-execute; all branching lives in `drain`, steps are straight-line.

```
drain(target, mode):                       mode ∈ {Background, BackUpNow}
  checkClock()                             // server Date vs Clock (§7.3)
  scan(incremental)                        // full if MediaStore version changed
  if fullReconcileDue(daily) or dirty > 200:  reconcileByListing()
  else:                                       resolveDirtyByHead()
  abortOrphansIfDue(daily)
  loop:
     stop = gatesBlock(mode) ?: breaker.stopReason() ?: cancelled() ?: null
     if stop: return Stopped(stop)
     file = store.nextPending(now) ?: (rescanIfMediaChanged() ?: return Drained)
     outcome = uploader.upload(file)
     store.apply(next(file, outcome)); breaker.record(outcome)
```

`rescanIfMediaChanged` lets photos taken during a long drain join the same run.

### 6.3 Uploading one file

```
upload(file):
  local = media.stat(id) ; if changed vs row → LocalChanged
  if file.remote != null: archive(file)                       // §6.4
  if size <= partSize:  put(key, whole file)                  // Content-MD5
  else: session = resumeOrCreate(file)                        // NoSuchUpload → create
        for part not in session: uploadPart(…, Content-MD5) ; persist part
        if media.stat(id) changed → abort ; LocalChanged      // edited mid-upload
        complete(…)
  remote = head(key) ; if remote.size != size → Ambiguous
  Uploaded(remote)
```

`partSize = max(8 MiB, ceil(size / 10 000))`. A part is read by offset into
one reusable buffer, hashed (MD5), then sent; retries re-read by offset.
The post-upload HEAD both records the exact `lastModified` for the sync rule
and confirms the object exists with the right size.

### 6.4 Archive on overwrite (Q6)

Only when the bucket already holds a non-matching object at `key`:
`copy(key → archiveKey(etag), ifMatch = etag)`, then upload. The archive key
is deterministic per old content, so a retried copy is idempotent; a crash
between copy and upload leaves only a harmless archive object.
`PreconditionFailed` (object changed since we looked) → `Dirty`. The app never
deletes archive objects.

### 6.5 Orphaned multipart uploads

Daily: `listMultipartUploads(prefix)`; abort every upload not owned by a
*live* session: one younger than 7 days whose file still exists unchanged and
is not Synced. Independently, uploading a file by single PUT, or with a new
session, aborts that file's previous session right away.

## 7. Failure handling and visibility

### 7.1 Classification

| Outcome | Examples | Effect |
| --- | --- | --- |
| Transient | IO error during a part/copy/HEAD, 5xx, 429/503 SlowDown | file → Pending, backoff `min(30 s·2ⁿ, 6 h)` ± 20 % jitter |
| BadDigest | corrupted in transit | like Transient; 3 *consecutive* BadDigests → Failed |
| Ambiguous | timeout/reset after Complete or PUT body sent | file → Dirty |
| Auth | 401/403, InvalidAccessKeyId, SignatureDoesNotMatch | stop target, attention "credentials" |
| LocationAccessDenied | `requireOriginal` throws | stop target, attention "permission"; **never** read without it |
| Unreadable | read error while MediaStore row still exists | file → Failed |

### 7.2 Circuit breaker

Per target: 5 consecutive Transient outcomes (across files) → open for 15 min;
the worker ends and enqueues itself with that delay; the first upload after
cooldown is the half-open probe. Auth and location-access failures stop the
target and are retried by the next run (one cheap request); the attention
state stays until a run succeeds.

### 7.3 Attention states

Derived, never stored: `attention(facts) -> List<Attention>` is a pure core
function, sorted by severity; the card shows the first, details shows all.

```
Credentials · PermissionMissing(media|location|notifications) · ClockSkew
· BatteryRestricted · ForegroundDenied (running degraded) · DailyFgsLimit
· BreakerOpen(until) · GateBlocking(wifi|charging|battery) · Paused
· FailedFiles(n) · Stale(pending > 0 and no successful drain for > 24 h)
```

The **watchdog** evaluates `attention` in the periodic worker, at app start and
after boot, and posts a notification for anything above `GateBlocking` that
has persisted for more than one periodic interval, plus `Stale`.
Known limit: if Android does not run *any* of our work (e.g. force-stopped),
nothing can notify; the card shows it on the next app open.

## 8. Android shell

### 8.1 Scheduling and foreground execution (Q4)

Seeing a new photo and uploading it are two separate jobs. Scanning is cheap
and runs right away, with no conditions. Draining waits for the gates. So a
photo taken away from Wi-Fi shows up on the card at once as "waiting for
Wi-Fi", and the OS starts the upload when Wi-Fi connects. Nothing polls.

```
 14:00  photo taken, mobile data
        content-URI trigger ─> ScanWorker (no constraints, ~1 s)
                               row Dirty, card: "3 to upload · waiting for Wi-Fi"
                            └─> enqueueUnique("drain-<target>", KEEP, constraints = gates)
                                OS holds the job
 19:30  home, Wi-Fi connects
        OS starts DrainWorker ─> setForeground(dataSync) ─> core.drain(...) ─> Synced
```

- The content-URI trigger work re-registers itself each time it fires.
- A periodic worker (6 h) also runs a scan, enqueues a drain and runs the
  daily full reconcile and the watchdog (§7.3).
- Gates map to WorkManager constraints: Wi-Fi (unmetered network), battery not
  low, and optionally charging (off by default, so the upload starts when you
  get home, not when you plug in). There is no per-media-type network policy (Q8).
- **"Back up now"** is the escape hatch: it enqueues the drain without gates
  (REPLACE). On a metered network it first shows a standard confirmation sheet:
  *"You're on mobile data. Upload 12 items (48 MB) now?"* with
  **Upload now** / **Wait for Wi-Fi**. The override lasts for that one drain run.
- `ForegroundServiceStartNotAllowedException` → continue as a plain worker and
  record `ForegroundDenied`. WorkManager stop reason "timeout" → `DailyFgsLimit`.
- Setup deep-links to the app's battery setting ("Unrestricted"); its absence
  is `BatteryRestricted`.

### 8.2 MediaStore adapter

- Query `MediaStore.Files` for `MEDIA_TYPE_IMAGE|VIDEO` with
  `RELATIVE_PATH LIKE 'DCIM/Camera/%'`; default query already excludes pending
  and trashed items. Columns: `_ID, RELATIVE_PATH, DISPLAY_NAME, SIZE,
  DATE_MODIFIED, GENERATION_MODIFIED`.
- Incremental scan: `GENERATION_MODIFIED > target.scanGeneration`. Deletions
  are only visible to a full scan, done with each full reconcile; a changed
  `MediaStore.getVersion()` forces a full scan.
- `open` = `setRequireOriginal(uri)` → `openFileDescriptor("r")` →
  `FileChannel` positional reads. No other read path exists in the codebase.
- Required permissions: `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO` (full access,
  not "selected photos"), `ACCESS_MEDIA_LOCATION`, `POST_NOTIFICATIONS`.

### 8.3 Setup flow

1. Remote: endpoint, region, bucket, access key, secret → "test" (list 1 key).
2. Target: folder (`DCIM/Camera/`, fixed in v1), prefix.
3. Permissions + battery checklist.
4. Target is created **paused**; a reconcile runs immediately (scan + list, no
   uploads) and shows *"19 850 already in the bucket · 162 to upload (1.3 GB)"*.
   A wrong prefix is visible here; changing it resets all rows to `Dirty`
   and re-runs. "Start backup" unpauses.

### 8.4 UI

- **Card**: synced (count), to upload (count, size), uploading now (file, %),
  last successful drain, next scheduled run, top attention state.
- **Details**: counts and sizes by state; failed files with error + retry;
  configuration (edit prefix, gates, credentials); pause/resume; "Back up now";
  "Verify" (forces full reconcile); event log with export (share sheet, text).
- All numbers come from Room `Flow`s over the status table, so they render
  instantly; a "checking…" chip shows while scan/listing run.

## 9. Testing strategy

### 9.1 Core (JVM, fast)

Fakes for every port; `FakeObjectStore` is an in-memory bucket with scripted
faults (fail call N, drop response after commit, BadDigest, slow). Tests:
exhaustive transition table; sync rule; key mapping (NFC, length, collisions);
attention derivation; and a **randomised simulation**: random interleavings of
edits, deletions, new files, faults and crashes (restart = reload store, apply
startup rule). Invariants after quiescence: every local file `Synced` with a
matching object; no remote object ever deleted; every overwritten object has an
archive copy; no upload of a `Dirty` file without a prior check.

### 9.2 S3 client

SigV4 against AWS's published test vectors; all operations against RustFS
(Testcontainers; MinIO no longer publishes images, and RustFS matched Hetzner on
every probe row, including the ms/s `LastModified` difference), including keys
with Unicode, spaces, `+`, `%`; Toxiproxy for resets, latency and timeouts
during parts and Complete.

### 9.3 Workbench (JVM)

`:core` + `:s3` + a temp-directory `MediaSource` + RustFS, driven by a small CLI
that prints the status table and event log. Used during development to close
the loop without a phone, and as the end-to-end test harness.

### 9.4 Android

Instrumented (emulator via Gradle Managed Devices, then the phone over ADB):
**location guarantee** — insert a geotagged JPEG and MP4 into MediaStore,
upload to RustFS, assert bytes equal to the originals; same test without
`ACCESS_MEDIA_LOCATION` asserts the target stops with `PermissionMissing` and
nothing is uploaded. Room DAO tests; WorkManager `TestDriver` for triggers and
constraints.

## 10. Operations

### 10.1 Hetzner probe

`docs/probe/hetzner_probe.py` (Python/boto3, run by the user) and later the
`:probe` CLI (our own client) run each assumption from §3.3. All writes are
confined to a fresh `backup_test_<timestamp>_<random>/` prefix and removed
afterwards; bucket settings are only read. Checks: plus HEAD fields, ETag formats (single/multipart),
multipart `lastModified` (initiation vs completion), `Date` skew; writes a
markdown report to `docs/probe/`. Runs green against MinIO in tests; run once
against Hetzner from a machine that can reach it (this session's network
cannot).

### 10.2 Observability, rollout

Event log (Room, exportable) + logcat tag `MediaBackup`. Distribution: signed
release APK via `adb install -r`; keep the signing key stable across versions.
Credentials never logged; keys/paths in the event log are fine (personal device).

## 11. Complexity budget

Essential: the state machine under ambiguity (§6.1), MediaStore's scan
semantics (generations, versions, deletions), Android's execution limits.
Accepted accidental: our own S3 client (for `Content-MD5` and control),
the port/adapter split (mapping between Room rows and core records),
degraded-mode handling of the foreground service. Avoided: a separate upload
queue (the status table *is* the queue), bucket configuration, any
filesystem-path access.

## 12. Edge cases

| Case | Behaviour |
| --- | --- |
| File edited during upload | pre-Complete re-stat → abort → Dirty → re-upload (with archive) |
| Google Photos "Save" overwrites original | mtime changes → Dirty → archive old object → upload |
| Crash after Complete, before DB write | startup Uploading → Dirty → HEAD matches → Synced |
| uploadId gone (aborted elsewhere) | `NoSuchUpload` → fresh session |
| Prefix changed | all rows → Dirty, sessions aborted, full reconcile |
| MediaStore rebuilt (version change) | full scan; rows matched by relPath, mediaIds updated |
| Phone clock wrong | `ClockSkew` attention; uploads continue (rule tolerates 2 min; worst case extra re-upload with archive) |
| File > 80 GiB | part size grows to stay ≤ 10 000 parts |
| Remote-only objects under the prefix | ignored (older phones' data stays untouched) |
| Same NFC key from two files / key > 1024 B | Failed with reason |

## 13. Alternatives considered

| Topic | Chosen | Rejected and why |
| --- | --- | --- |
| Source (Q1) | MediaStore | all-files: Play-hostile; SAF: slow IPC, no change signal |
| Execution (Q3) | persistent status table | stateless pass: blank UI for 30–60 s, no per-file memory |
| Background (Q4) | long-running FGS | short runs + user-initiated jobs: opaque standby-bucket throttling |
| S3 client (Q5) | own, `Content-MD5` | AWS SDK: `aws-chunked` checksum hazard, heavy, second retry layer |
| Overwrites (Q6) | archive prefix + `.etag` | versioning: bucket-wide; sibling suffix: pollutes the mirror |

## 14. Implementation order

Thin vertical slice first (steps 0–4 back up a real photo from the phone),
then widen. Each step ends with `./gradlew check` green.

Status (2026-12-25): steps 0–11 implemented and green (`./gradlew check`);
step 4's on-device parts (install on the phone, `connectedDebugAndroidTest`
for the location test) are not yet run; step 12 is open. Deviations from this
document are listed in `2026-12-25_post_media-backup.md`.

```
 0 ─> 1 ─┬─> 2 probe
         └─> 3 core slice ─> 4 app slice ─┬─> 5 multipart ─> 6 archive ─> 7 failures ─> 8 triggers ─> 10 attention ─> 11 details
                                          ├─> 9 setup + credentials
                                          └─> 12 incremental scan
```

0. Gradle skeleton: `:core`, `:s3`, `:probe`, `:app`; Kotlin, Spotless/ktlint, `check` task.
1. `:s3`: SigV4, PUT/HEAD/list, test vectors, MinIO tests.
2. ~~Hetzner probe (Python)~~ done 2026-12-25, see §3.3. `:probe` (Kotlin) reruns the same checks with our own client (`probe`), and doubles as the workbench (`mirror <dir> <prefix>`).
3. `:core` slice: model, key mapping, sync rule, state machine, drain with single PUT only, fakes, workbench.
4. `:app` slice: MediaStore adapter (requireOriginal), Room store, DrainWorker with FGS, "Back up now", minimal card, **location instrumented test**; install on phone.
5. Multipart: sessions, resume, pre-Complete re-stat, orphan cleanup.
6. Archive on overwrite.
7. Failure classification, backoff, circuit breaker, randomised simulation tests.
8. Triggers + gates (content-URI, periodic, constraints, foreground-denied path).
9. Setup flow: credentials via Keystore, paused first reconcile with preview.
10. Attention derivation + watchdog notifications.
11. Details screen, event log + export.
12. Incremental scan by generation (until then every scan is full: ~1 s for 20k rows).
