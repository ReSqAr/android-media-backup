# Internal mental model — media backup app

My working model, externalised so you can correct course cheaply. Not
comprehensive, not append-only; rewritten as understanding changes.
Confidence: ●●● sure · ●●○ likely · ●○○ guess.

## 1. The framing I am using

The app is a **one-way reconciler**, like a Kubernetes controller or
`rclone copy --update --use-server-modtime`:

```
  desired   = scan(local source)          ─┐
  actual    = list(bucket, prefix)        ─┼─> plan = diff(desired, actual) ─> execute(plan)
  progress  = in-flight multipart state   ─┘          (upload-only, never delete)
```

Consequences I expect to carry through the design:
- After Q3: the DB holds a **per-file state table** = materialised view of the
  last reconcile (Dirty / Pending / Uploading / Synced / Failed). Remote stays
  the truth; `Synced` only means "matched when last checked". Incremental work
  (new photo → Dirty → check → upload) avoids a full listing; a periodic full
  reconcile re-derives everything and catches drift.
- Listing the whole prefix is cheap (1000 keys/request; 20k files ≈ 20
  requests), so full reconcile can run daily and on DB rebuild.
- The core (scan → list → diff → execute) is pure JVM. Android is a shell:
  MediaStore adapter, permissions, scheduling/gates, foreground execution, UI, secrets.

## 2. Draft 0 decisions I consider settled unless you object

Copy-only / never delete · size+mtime rule against server last-modified ·
streaming multipart with resumable uploadId · DB is a rebuildable cache ·
Kotlin + Compose + WorkManager + Room · pure-JVM core with fakes + MinIO/Toxiproxy
tests · sideloaded APK · no encryption, no hashing in v1.

## 3. Question queue (ordered by leverage) with my predicted answers

| # | Topic | My recommendation | Predicted answer |
| --- | --- | --- | --- |
| ~~Q1~~ | Source model → **A, MediaStore** (settled) | recommended C | **miss** — predicted C. Signal: prefer platform-native/conventional paths over clever shortcuts; I'll weight that in later predictions (e.g. Q5 SDK vs own client now ●○○). |
| ~~Q2~~ | Workload → Camera only, 20k / 80 GB, already synced under a prefix, same-day; **location must be lossless; Play Store eventually** | — | mostly hit; missed the Play Store goal and the strength of the location requirement. Signal: data integrity > speed/simplicity; treat Play policy as a filter on every choice. |
| ~~Q3~~ | Execution model → **persistent per-file queue** (UX: instant counts; dirty marking) | stateless pass | **miss**. Signal: UX responsiveness and explicit per-file state outweigh minimal state. Reframed as materialised view + state machine (Q3b), predicted agree ●●○ |
| ~~Q5~~ | → **own client** (hit) | S3 client (behind own `ObjectStore` interface, so low leverage): AWS SDK for Kotlin vs own minimal client on OkHttp | Own client (~6 operations, SigV4) | agree ●●○ |
| Q5 | Hetzner probe as an allowed pre-sign-off spike | Yes, tiny CLI/test against a throwaway bucket | yes ●●○ |
| ~~Q4~~ | → **long-running FGS** + explicit "no silent degradation" invariant (attention states, watchdog). **miss**; signal: user wants control & visibility over opportunistic OS scheduling. | Background execution (incl. stretch: foreground "accelerate" mode, likely a user-initiated data-transfer job / visible FGS): WorkManager long-running (dataSync FGS) vs user-initiated data-transfer jobs | plain WorkManager (no FGS, ~10 min runs, resumable) for background + user-initiated data-transfer job for accelerate/backfill | agree ●●○ |
| ~~Q6~~ | → **archive prefix + `.<etag>` suffix** (hit, refined by user) | Overwrite protection: none / bucket versioning / app-level server-side copy to an archive prefix | app-level archive (bucket is shared with other data) | archive or versioning ●○○ |
| ~~Q8~~ | Key layout → `prefix + path relative to folder` (settled with Q2, rclone semantics) | | |
| Q9 | Config shape: one remote (endpoint, bucket, creds) × N targets | yes | yes ●●● |
| Q10 | Filters: media types (images, videos; audio?) + folder list; pending/trashed handled by MediaStore | images+videos | yes ●●○ |
| Q11 | UI scope v1 (cards + details + pause) | as draft | yes ●●● |
| Q12 | Observability: in-app event log + exportable log file | yes | yes ●●○ |

Stop condition: after ~Q8 I expect remaining items to be local, and I will
write the design doc unless my predictions start missing.

## 3b. Stop condition status

Remaining open items (config shape, filters, UI details, observability) are
local. The Hetzner probe does not need a decision: the design no longer
*depends* on unverified facts (CopyObject is documented; ListMultipartUploads
has a DB-based fallback; Content-MD5 ●●○ is the one to confirm) → probe becomes
implementation step 1. Q7 settled (hit). Design doc written; awaiting sign-off comments.

## 4. Hetzner facts — expected probe results

Hetzner Object Storage is Ceph RGW-based ●●○, which predicts most answers:

| Question | Expected | Conf. | Design dependency |
| --- | --- | --- | --- |
| HeadObject works | yes | ●●● | none (we don't need it) |
| `x-amz-meta-*` stored & returned on HEAD | yes | ●●○ | none in v1 |
| ETag single-part = MD5 hex | yes | ●●○ | future deep-verify only |
| ETag multipart = `md5(concat part md5s)-N` | yes | ●●○ | future deep-verify only |
| ListMultipartUploads / AbortMultipartUpload | yes | ●●○ | orphan cleanup; fallback = only abort uploadIds we know from our DB |
| Lifecycle AbortIncompleteMultipartUpload | yes | ●○○ | belt-and-braces for orphans |
| Versioning | yes | ●●○ | Q7 |
| Listing last-modified = completion time for multipart | ●○○ (AWS uses *initiation* time) | matters only if file changes mid-upload — already handled by pre-Complete re-check |
| Rejects AWS SDK default CRC trailing checksums (`aws-chunked`) | possibly | ●○○ | argument for Q5 (own client: plain signed payload) |

## 5. "Surprising details of reality" I am tracking

- MediaStore redacts EXIF location in bytes returned to apps lacking
  `ACCESS_MEDIA_LOCATION` + `setRequireOriginal` → silently lossy backup with
  unchanged size. Must be enforced (and ideally asserted in an instrumented test). ●●●
- Android 14+ "Select photos" partial access: app must detect and demand full access. ●●●
- Pending/trashed items: excluded by default MediaStore queries. ●●●
- Google Photos "Save" after an edit overwrites the original in place → same
  key, new mtime → re-upload overwrites → versioning matters (Q7). ●●○
- AWS SDKs (since early 2025) send CRC checksums by default, which broke several
  S3-compatible stores; needs explicit opt-out if we use the SDK. ●●○
- Android 15+ `dataSync` FGS ≈ 6 h / 24 h; at ~10 MB/s that is still ~200 GB/day,
  so the cap only matters for the initial backfill. ●●○
- Android 16 tightened JobScheduler runtime quotas, incl. jobs started while an
  FGS runs — need to confirm how WorkManager long-running workers are affected
  on the Pixel's Android version. ●○○
- MediaStore `DATE_MODIFIED` is seconds; `File.lastModified` is ms (f2fs). Use
  only `DATE_MODIFIED`. ●●●
- With MediaStore the core no longer touches a filesystem: the JVM tests need a
  `MediaSource` fake; the real adapter is tested on Robolectric/device. ●●●

- Location redaction zeroes bytes in place → size unchanged → only a byte
  comparison catches it. Hence the fail-closed read path + instrumented test. ●●○
- Play "Photo and video permissions" policy: broad `READ_MEDIA_*` allowed only
  for apps whose core purpose needs it; backup apps should qualify, but expect a
  declaration form. ●●○

## 6. Things I deliberately parked

Developer-verification / distribution, encryption, deep verify, rename
detection, delete mirroring, bandwidth limits — all draft-0 future work.
