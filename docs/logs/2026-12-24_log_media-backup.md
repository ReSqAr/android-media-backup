# Decision log — media backup app

Append-only. Each entry: question → answer → why (incl. rejected alternatives).
Input: `2026-12-24_draft0_media-backup.md` (Notion draft 0).

---

## 2026-12-24 — Session start

**Context.** Empty repository (only `.gitignore`). Draft 0 exists and is treated
as a first draft: its decisions are *provisional* until they are either
confirmed in this log or silently adopted by the design doc without surprise.

**Process.** IAIC: interview loop (one question per turn) → design doc
(`2026-12-24_design_media-backup.md`) → sign-off → implementation. No code
before sign-off; only `docs/` changes.

**Reframing of draft 0's open questions.** They are of two different kinds and
are handled differently:

| Kind | Examples | How it is settled |
| --- | --- | --- |
| Facts about Hetzner | HeadObject, `x-amz-meta-*`, ETag format, ListMultipartUploads, lifecycle rules, last-modified semantics, clock skew | A small conformance probe run once against a real bucket (and MinIO). Not a discussion. |
| Decisions | source access model, bucket versioning, … | Interview loop. |

The design must not *depend* on any unverified Hetzner fact; where a fact only
enables an optimisation (e.g. lifecycle-based orphan cleanup), the design names
a fallback.

---

## Q1 — What is a "source", and how do we read it?

Options: (A) MediaStore, (B) Storage Access Framework tree URI,
(C) all-files access (`MANAGE_EXTERNAL_STORAGE`) + plain `java.nio`.
Recommendation was C.

**Decision: A — MediaStore.**

Consequences adopted (unless objected to):
- A *source* is a MediaStore query: images + videos whose `RELATIVE_PATH` lies
  under a configured folder (e.g. `DCIM/Camera/`). Non-media files are out of scope.
- Relative path = `RELATIVE_PATH + DISPLAY_NAME` (already storage-root-relative).
- mtime = `DATE_MODIFIED` (seconds) — the only mtime source, never mixed with
  `File.lastModified`. Size = `SIZE`.
- Pending and trashed items are excluded by MediaStore's default query; no
  filename heuristics needed.
- Bytes are read via `ContentResolver` with `MediaStore.setRequireOriginal(uri)`
  and the `ACCESS_MEDIA_LOCATION` permission. Without it Android *redacts EXIF
  GPS in the returned bytes* — a silently lossy backup that the size rule
  cannot detect. Full (not "selected photos") media access is required.
- `GENERATION_MODIFIED` (Android 11+) enables incremental scans; MediaStore
  content-URI trigger signals changes.
- The pure-JVM core sees the source only through a narrow interface
  (`list entries`, `open entry at offset`); tests use an in-memory/temp-dir fake.

Rejected: C (all-files) — would let the core run directly on a filesystem and
cover non-media folders, but the user prefers the platform-native media path.
B (SAF) — slow per-file IPC, no change signal, no advantage over A for media.

---

## Q2 — Workload and what is already in the bucket

**Answers.**
- Source: the camera folder only (`DCIM/Camera/`), ≈20k items, ≈80 GB.
  Photos 2–10 MB, videos up to a few 100 MB.
- The bucket holds much more (older phones). This phone's files are already
  (mostly) synced under some prefix. The app asks for the prefix during setup.
  It must also work from scratch, i.e. a full 80 GB backfill.
- **Location data is non-negotiable.** Losing EXIF/video location counts as data
  corruption. Either A (MediaStore) guarantees it, or fall back to B (SAF).
- Same-day backup is enough. Stretch goal: a foreground "accelerate" mode.
- **New constraint: Play Store eventually.** (Draft 0 listed Play Store as a
  non-goal; it is now a *design constraint*: avoid anything Play policy would
  reject, though v1 is still sideloaded.)

**Consequences adopted.**
- Location guarantee with A is achieved by **failing closed**: bytes are only ever
  read through `MediaStore.setRequireOriginal(uri)`, which throws unless
  `ACCESS_MEDIA_LOCATION` is held. There is no fallback read path; a missing
  permission stops the target with an "attention" state, never uploads redacted
  bytes. Pinned by an instrumented test: geotagged JPEG + MP4 uploaded to MinIO
  are byte-identical to the originals pulled via adb. B stays the documented
  fallback should that test ever fail.
- A *target* = (MediaStore folder, bucket prefix);
  `key = prefix + path relative to the folder` (rclone `copy` semantics, as in
  draft 0). With a flat camera folder: `prefix + DISPLAY_NAME`.
- Existing rclone uploads are adopted by the sync rule (upload time ≥ capture
  mtime) with zero re-uploads, provided the prefix is right. Setup should show a
  preview ("N of M local files already present under this prefix") so a wrong
  prefix is caught before the first pass.
- Backfill sizing: 80 GB at 10–20 MB/s ≈ 1–2 h, within the ~6 h/day `dataSync`
  budget; videos of a few 100 MB → multipart with 8 MiB parts (far from 10k parts).
- Play constraint rules out `MANAGE_EXTERNAL_STORAGE`-only designs and the
  `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` direct prompt (deep-link to settings
  instead); `dataSync` FGS needs a Play declaration — acceptable.

---

## Q3 — Execution model: one idempotent reconcile pass vs three loops

Recommendation was a stateless reconcile pass (no persisted queue).

**Answer: a "smart-ish" persistent upload queue.** Motivation:
- UX: S3Drive's media uploader shows "0 of 0" for 30–60 s, then jumps. The app
  must show meaningful state immediately.
- Per-file *dirty* state in the DB: a file can be marked "needs to be checked
  before trying to upload it again".

**Reframing (proposed, awaiting confirmation as Q3b).** Both needs are met by
persisting a per-file state table, i.e. a *materialised view* of the last
reconcile, updated incrementally, while keeping draft 0's invariant that the
remote is the truth and the DB is rebuildable:
- `Synced` means "matched the remote when we last looked", never "is uploaded".
- `Dirty` = unknown; must be checked against the remote before any upload.
- UI counts are `GROUP BY state` over this table → instant, then refined as
  the scan and listing stream in.
- A periodic full reconcile (and DB rebuild) re-derives everything from
  MediaStore + listing.

---

## Q3b — Per-file state machine for the queue

**Decision: confirmed as proposed.**

```
 new/changed in MediaStore, or anything uncertain
        │
        v
     Dirty ──check remote──> Synced       (exists, same size, uploaded after mtime)
        │
        │ missing / size differs / older
        v
    Pending ──picked, newest first──> Uploading ──Complete OK──> Synced
        ^                                  │
        ├──── retryable error, backoff ────┤
        │                                  ├─ ambiguous (Complete timeout, crash) ──> Dirty
        │                                  └─ file changed during upload ──> Dirty
     Failed  (permanent, e.g. unreadable; retried on change or manually)
```

- Startup: every `Uploading` row → `Dirty` (outcome unknown; never blind re-upload).
- Dirty resolution: HeadObject per key for small dirty sets; full prefix listing
  for bulk (first run, DB rebuild).
- Full reconcile daily and on "verify": a `Synced` row whose object vanished →
  `Pending`. Local deletion removes the row; the remote is never touched.
- UI counts = aggregate over the state table → instant; "checking…" indicator
  while scan/listing stream in.

---

## Q4 — Background execution model

Recommendation was short resumable WorkManager runs (no FGS) + a user-initiated
data transfer job for the accelerate mode.

**Decision: long-running foreground service.** Reason given: background work
must not be silently downgraded (standby buckets, deferral) without the user
knowing.

**Underlying requirement, made explicit: no silent degradation.** Whatever the
mechanism, Android can still refuse or stop work (background-start restrictions,
the ~6 h/day `dataSync` cap, force-stop, battery restrictions). So the design
gains an invariant: *every way the app can be prevented from working is visible
as an attention state on the card and, if it persists, as a notification.*

Consequences adopted (unless objected to):
- Triggers (new-photo content-URI trigger, periodic, "sync now") enqueue one
  WorkManager long-running worker that calls `setForeground` (type `dataSync`)
  and drains the queue until empty or until the system timeout (`onTimeout`,
  6 h/24 h on Android 15+). The FGS exists only while there is work; it is
  not an always-on service (that would violate the `dataSync` contract).
- The accelerate stretch goal collapses into "sync now, ignoring gates": same
  worker, gates bypassed.
- Starting an FGS from the background requires the app to be exempt from
  battery optimisation ("Unrestricted"). Setup deep-links to the system
  setting (Play-compatible); if missing → attention state.
- If the FGS start is refused (`ForegroundServiceStartNotAllowedException`) or
  the daily cap is hit, the worker continues as a plain worker (≈10 min, then
  resumes later) **and** raises an attention state. Degraded, never silent.
- Staleness watchdog: pending work and no successful drain for > 24 h →
  notification. Checked by a periodic worker, on app open and after boot.

Rejected: short runs + user-initiated data transfer job — robust and
Play-preferred, but progress depends on opaque standby-bucket scheduling.

---

## Q5 — S3 client

**Decision: own small client** (OkHttp + SigV4, ~6 operations) behind the
core's `ObjectStore` interface.

Why: end-to-end integrity via `Content-MD5` on every PUT / UploadPart — the
oldest, most widely supported server-side check, independent of the newer
`x-amz-checksum-*` support that the probe would otherwise have to confirm.
Full control over streaming (one part buffer, which also lets us hash the part
before sending), timeouts and retries (single backoff policy, ours).

Consequences: SigV4 + URI escaping is our code → tested against AWS's published
SigV4 test vectors and MinIO, with Unicode/space/`+` keys in the fixtures.
XML via a streaming pull parser (ListObjectsV2 pages are streamed, never
buffered whole).

Rejected: AWS SDK for Kotlin — mature signing, but default `aws-chunked`
trailing checksums are a known compatibility hazard on S3-compatible stores,
heavier dependency tree, second retry layer to tame. Remains a drop-in
alternative behind `ObjectStore`.

---

## Q6 — Overwrite protection for edited files

Options: accept overwrite / bucket versioning / app-level archive.

**Decision: app-level archive, combining the user's suffix idea.** Before
replacing an existing remote object, server-side copy it to

```
<prefix>.overwritten/<relative path>.<etag>
e.g.  phones/pixel11/camera/PXL_20261224_101500.jpg
  ->  phones/pixel11/camera.overwritten/PXL_20261224_101500.jpg.5d41402abc4b2a76b9719d911017c592
```

- Separate prefix: the mirror stays exactly "the photos" (adoption preview
  counts, restores via `rclone copy` of the prefix stay clean).
- ETag suffix (user's idea): not a media extension, so galleries/tools don't
  treat it as a JPEG; identifies the replaced content; deterministic, so a
  retried copy targets the same key (idempotent).
- Ordering: copy, then upload. A crash in between leaves a harmless archive
  copy; the file is still `Pending`/`Dirty` and the retry recopies to the same key.
- Archive entries are never deleted by the app.

Rejected: bucket versioning (bucket-wide scope for a per-app rule, affects
other tools' data, unverified on Hetzner); sibling `<key>.<etag>` in the
mirror prefix (pollutes the mirror).

---

## Q7 — Scope of v1

**Decision: as proposed.** v1 = one remote, one target (`DCIM/Camera/`,
images + videos; data model supports N), setup with prefix preview and
permission checklist, status table + state machine, multipart with resume,
`Content-MD5`, archive on overwrite, foreground worker with gates and
"Sync now", attention states + 24 h watchdog, card + details screen, exportable
event log. Later: multi-target UI, filters, deep verify, rename detection,
bandwidth limits, per-target schedules, Play Store release work.

---

## 2026-12-25 — Interview closed, design doc written

`2026-12-24_design_media-backup.md` written for sign-off. Gaps filled there
(not individually asked): sync-rule tolerance 120 s; part size
`max(8 MiB, size/10 000)`; post-upload HEAD; backoff `min(30 s·2ⁿ, 6 h)`;
breaker 5 failures / 15 min; dirty resolution by HEAD vs listing at 200;
orphan abort after 7 days; target created paused during setup; destructive
migrations for cache tables; Hetzner probe as implementation step 2.

---

## 2026-12-25 — Sign-off round 1 comments

1. **Probe must not endanger the bucket.** The user runs Python against it.
   → `docs/probe/hetzner_probe.py`: every write goes through a guard that
   refuses keys outside a fresh `backup_test_<UTC ts>_<random>/` prefix;
   bucket config is only read; cleanup deletes only keys this run created.
   Checked against a local moto S3 server: a pre-existing key outside the
   prefix was untouched and the prefix was empty afterwards (moto does not
   enforce Content-MD5 / If-Match, so those rows say FAIL there, as expected).
2. **Photos are mostly taken away from Wi-Fi.** §8.1 tied scanning to the gated
   drain, so new photos would stay invisible until Wi-Fi. → Scanning is now a
   separate, unconstrained job; only the drain waits for the gates; the OS
   starts it when Wi-Fi connects. Charging gate off by default.
   Open follow-up: mobile-data policy (Q8).

---

## Q8 — What may upload over mobile data?

Options: Wi-Fi only / photos on mobile, videos on Wi-Fi / everything with a cap.
Recommendation was photos-on-mobile.

**Decision: Wi-Fi only by default, plus a manual escape hatch** with standard
UX. No per-media-type network policy (not worth the complexity).

Consequences: the "Sync now" action is renamed **"Back up now"**. On a metered
network it shows a confirmation sheet with the item count and size
(**Upload now** / **Wait for Wi-Fi**); the gate override lasts for one drain run.

Probe: the user's macOS Python lacks the `ssl` module, so pip cannot install
boto3. The script now has PEP 723 inline metadata (`uv run hetzner_probe.py`)
and documents the `/usr/bin/python3` venv alternative.

---

## 2026-12-25 — Hetzner probe results

Report: `docs/probe/2026-12-25_hetzner_report.md`. All design assumptions hold
(`Content-MD5` enforced on PUT and UploadPart; ListMultipartUploads/Abort;
CopyObject If-Match; clock skew 0.8 s). Two surprises folded into the design:
listing `LastModified` has ms precision while HEAD has seconds (→ truncate to
seconds, use ETag as identity), and a vanished multipart upload is reported as
`NoSuchKey` (→ treated like `NoSuchUpload`). The AWS SDK's default CRC
checksums are accepted, which weakens one Q5 argument; Q5 stands on
`Content-MD5` and control.

---

## 2026-12-25 — Design signed off; implementation course corrections

Small corrections taken autonomously (minimise surprise; design doc amended):

- **Test S3 server: RustFS instead of MinIO.** MinIO no longer publishes Docker
  images. The probe was run against RustFS, versitygw and SeaweedFS; RustFS
  matched Hetzner on every row (incl. ms vs s `LastModified`).
- **Build:** Gradle resolves from Google's Maven Central mirror first
  (`maven-central.storage-download.googleapis.com`), because Maven Central
  rate-limits shared hosts (HTTP 429).
- **Sync-rule tolerance = measured skew + 2 s** instead of a fixed 120 s. Found
  while writing the simulation: the tolerance doubles as a blind spot for
  same-size edits right after an upload, and the skew is measured anyway.
- **BadDigest limit counts only consecutive BadDigests** (separate counter).
  Found by the randomised simulation: two transient failures followed by one
  bad digest failed the file.
- **Stale multipart sessions are aborted promptly**: a single-PUT upload or a
  new session discards the file's old session; orphan cleanup treats a session
  as live only while its file still exists unchanged and is not Synced. Found by
  the simulation: a large file edited into a small one left its upload open
  for 7 days.
- **Auth / location-access stops are retried by the next run** instead of
  waiting for a credential change; the attention state remains until a run
  succeeds. Simpler, and covers key rotation without UI coupling.

## 2026-12-25: first phone run (test prefix)

- Run: 1,324 files, 5.9 GiB in 54 min (≈1.9 MiB/s); location preserved byte-for-byte
  (one file checked). 17 connection resets, all handled as Ambiguous/Transient; one
  `JobCancellationException` logged as an error by mistake (fixed: rethrown).
- User: "Only assume stuff is uploaded once you have the right response from the
  bucket" (an earlier tool marked failed uploads as done).
  Decision: Synced requires every ETag the bucket answers to equal what we computed
  (PUT and parts: md5 of the body; Complete: md5(part md5s)-N) AND a HEAD showing the
  same size and ETag. A HEAD ETag mismatch is BadDigest (re-upload, Failed after 3),
  not Ambiguous, because the size/mtime check could adopt the wrong bytes. Before
  this, verify compared size only.
- User: need to remove a backup and run setup again (to move from the test prefix to
  the real one). Decision: "Remove this backup" stops all work, aborts our own open
  multipart uploads, forgets status, log and configuration. It never deletes objects.
- User asked for a nicer UI via mockups first, and for less heat during the big upload.

## 2026-12-25: mockups rev 2 and onboarding logic

- **Home shows what is missing, not a percentage.** At 20k files a percentage sits at 99 % for
  hours. `homeStatus` derives one of Complete / Uploading(missing, eta) / Waiting / Paused /
  Queued / NeedsYou from the tallies; zero missing is the green tick. (user comment on the mockup)
- **ETA from a measured rate.** EWMA (α 0.2) of bytes / wall time per upload, HEAD included, kept
  in `TargetMeta`; unknown until the first upload rather than guessed.
- **Failed files get their own page** with a reason per file (`FailureKind`: Unreadable,
  Rejected, NameTooLong, stored on the record, cleared whenever it leaves Failed) and
  `retryAll(kind?)`. A thousand failed files must not push settings off screen. (user comment)
- **Room migration 1→2** instead of destructive: an app update must not cost a full re-check.
- **Setup is four checked steps:** connect (one list + server clock: Unreachable / Credentials /
  BucketNotFound / ClockSkew), folder (browse the bucket's own folders via `delimiter=/`; input
  normalised: no leading `/`, single `/`, trailing `/`, NFC, no `.`/`..`), permissions, and a
  comparison (already there / to upload / different → archived) before anything is uploaded.
  Region is derived from Hetzner and AWS endpoints, so it is not asked.
- **Not doing:** our own thumbnails (only the system's cached ones), a "photos only" mobile-data
  option. **Parallel uploads:** deferred; the phone run was link-bound (big files and photos both
  ~1.9 MiB/s). Revisit with two concurrent uploads, measured, if a faster uplink shows headroom.

## 2026-12-25: incremental scan, progress, keep-alive

- **Scan reads only what changed** (design step 12). The scan reads MediaStore metadata (name, size, date), never
  file contents. It now asks for rows with `GENERATION_MODIFIED > last generation` and upserts them. Deletions and
  renames are caught by comparing row counts (table vs folder). A mismatch, a new MediaStore version or 6 h since
  the last full scan → full scan. The cursor is taken before reading, so changes made during a scan are seen next time.
- **Per-file progress** ("1.3 of 3.4 MB") for every file: core reports bytes the bucket confirmed (0 before a single
  PUT, whole parts for multipart, resumed parts included); the S3 client writes bodies in 64 KiB pieces and reports
  every 256 KiB. Display only, never used for decisions.
- **Notification**: "6,830 left · about 4 h 40 min" over the current file and its progress, every 2 s while draining;
  the updater is joined before the worker ends so no stale notification is re-posted.
- **Idle connections kept 20 s** (OkHttp default 5 min). Cheap; may or may not reduce resets: the resets in the
  first run came in clusters during continuous traffic, which points at the network rather than idle sockets.

## 2026-12-26: release flow, first run on the real prefix

- **Name and look: Originals** (Negatives was tried and dropped for its connotation). Navy ink, amber accent,
  warm paper page; launcher icon a photo with an amber tick.
- **Releases** are built first, then published: Actions → Release builds and tests the signed APK and makes a
  draft `v<versionName>` with it; publishing the draft creates the tag. The release key lives only in repository
  secrets. Lesson: GitHub drops job outputs that contain a secret's value (the APK name contained the key alias).
- **Cut-off uploads are re-checked every 5 min during a run**, not only at its start and end; a failed check
  leaves the file Dirty. Progress on screen updates once a second.
- **First run on `phone/Pixel 11/`** (13,821 objects): every local file was adopted by size and date, nothing
  re-uploaded. The orphan sweep aborted two multipart uploads another tool had left a month earlier.
- **Other tools' unfinished uploads are left alone until 7 days old** (the same age as ours), so a tool still
  uploading into the same prefix is never cut off. Our own are aborted as before, once no longer resumable.
- **Code shrinking (R8)**: deferred. It would bring the APK from 28 MB to roughly 5–8 MB, without renaming so
  logs stay readable; needs one release-build run on the phone first.

## 2026-12-26: code review after going public (0.4.2)

A read of the whole codebase. The guarantees held (nothing deletes from the bucket, nothing is Synced
without the bucket's confirmation, the secret is never logged); the findings were in scheduling.

- **One scan or drain at a time** (`RunLock`). A drain reads a row, uploads, and writes the row back. A
  new-photo scan in between recorded a changed file's new size and moved the scan cursor on; the drain's
  write-back then restored the old size, and the file was picked, found changed and re-checked without a
  pause until the next full scan (up to 6 h). Reproduced in a test. The scan now skips while a drain runs
  (the drain rescans before it ends), a drain waits for the one it replaced, and setup/remove wait before
  resetting the tables.
- **"File changed during upload" refreshes the row at once** from MediaStore (or drops it with the file),
  so the loop cannot form even if some other writer appears later.
- **An unreachable bucket counts towards the breaker** also when the run fails before its first upload.
  Before, a provider outage meant a new run every minute, indefinitely. A fully drained run resets the count.
  "Back up now" that cannot reach the bucket is now followed up like a background run.
- **A drain queued for later no longer holds back new photos.** A new photo, the periodic check and
  "retry" replace a waiting drain (KEEP only while one is running); before, a file backing off for hours
  delayed everything behind it.
- Left as they are: a wrong phone clock is reported as wrong credentials by the first request of a run
  (HEAD errors carry no code); the whole file table is read several times per run.

## 2026-12-27: activity log gets its own page (0.4.3)

- **Details summarises, the Activity page doesn't.** Details shows the last complete check, the last upload
  (files and size of the latest run that uploaded) and a link. The page shows every log line as written, under
  day headings, so each line can show its time (before: older lines showed only the date). Folding repeated
  checks on the page was mocked up and rejected: a log page should show the raw data.
- **A run that ends early logs why** ("ended early: waiting for Wi-Fi"). A real log had a start without an end
  and no way to tell what happened.
