# Post-implementation review: media backup, first draft

Covers design steps 0–11 (`2026-12-24_design_media-backup.md` §14). Everything
below is checked by `./gradlew check`: core unit and simulation tests, s3 tests
against RustFS, app Robolectric tests, lint and ktlint. Nothing has run on a
phone yet.

## 1. What exists

```
:core   model · keys · sync rule · transitions · Uploader · Drainer · Attention   (pure Kotlin, fakes in testFixtures)
:s3     SigV4 · S3Client (OkHttp, Content-MD5 on every body) · XML                 (RustFS integration tests)
:probe  probe (scratch-prefix-guarded checks) · mirror <dir> <prefix> (workbench)
:app    MediaStoreSource · Room store · ConfigStore + Keystore · Scheduler · 3 workers · Watchdog · Compose UI
```

| Layer | Tests |
|---|---|
| core | Rules 5, Transitions 8, Drainer 13, Attention 4, Simulation 40 seeds (500 seeds in a one-off run) |
| s3 | SigV4 6 (botocore vectors), integration 7 (RustFS) |
| app | Room-backed drain 3 (adoption, edit + archive, multipart resume, reset); S3 parsing on Android's XmlPullParser 1 |
| device | `LocationBytesTest` compiles; **not run** (needs a device) |

## 2. Design vs implementation

Matches the design except for these points:

- **Watchdog notifies on appearance, once per problem**, not "after persisting
  one periodic interval" (§7.3). Problems that resolve themselves never notify:
  waiting for a gate, paused, and the 15 min breaker cooldown. If any of them
  persists, open work turns `Stale` after 24 h, and `Stale` does notify.
  Reason: a missing permission or bad credentials should not wait 6 h to surface.
- **Selected-photos access** is declared explicitly
  (`READ_MEDIA_VISUAL_USER_SELECTED`). A partial grant then leaves
  `READ_MEDIA_IMAGES` denied and shows "full access to photos and videos" as
  missing. Lint pointed this out; without it, a partial grant would back up a
  subset silently.
- **Changing the prefix (or bucket/endpoint) forgets the target's rows** and
  re-runs the preview, instead of marking rows `Dirty` (§8.3). The effect is the same:
  the preview listing re-adopts what is in the bucket.
- **Card** lacks "next scheduled run" and the upload percentage of the current
  file (§8.4). It shows the file name and "Working…".
- **Incremental scan (step 12) is not done.** Every scan is a full MediaStore
  query plus one Room lookup per row. That is fine for 20 k files on paper, but not
  measured yet.
- **Android tests (§9.4)**: the location test covers a JPEG only, not an MP4. The
  "without ACCESS_MEDIA_LOCATION" variant is not automated, because revoking the
  permission kills the test process. The fail-closed path is a single guarded
  call in `MediaStoreSource.open`. WorkManager `TestDriver` tests for triggers and
  constraints are not written. Toxiproxy fault tests for the s3 client are not written.
- **Unexpected exceptions in a worker** (outside the core's classification,
  e.g. a Keystore failure) are logged as an event and retried in 15 min, so
  they never end as a silent WorkManager failure. This is not in the design.
- **Gate re-check delay**: when a background drain stops on a gate,
  the follow-up drain is delayed by 60 s. This guards against WorkManager's constraint view and
  `DeviceConditions` disagreeing, which would otherwise make a hot loop.
- Build: compileSdk 37.1 (current Compose requires it), targetSdk 36 until
  tried on a device running 37, minSdk 34. AGP 9.5.3. kxml2 is excluded from the APK
  (Android provides XmlPullParser); a Robolectric test pins that the parser
  still works.

## 3. Code review notes

- `DrainWorker.followUp` is the one place where a drain result becomes the
  next schedule. `Scheduler` is the one place that knows work names and
  policies. All drains share one unique work name, so two drains never run
  at once.
- The scan trigger re-arms with `APPEND_OR_REPLACE` from inside `ScanWorker`.
  `REPLACE` would cancel the running scan. The app re-arms with `KEEP` on every
  resume in case it was lost.
- `RoomStateStore` is pure mapping. `nextPending` ordering (mtime DESC, path
  DESC) is duplicated between Room SQL and `InMemoryStateStore`. The shared
  Room test covers it.
- The Room schema uses destructive migration on purpose: the database is a cache
  of facts that a full reconcile rebuilds. The configuration lives outside it.
- Risk: `ConfigStore` holds the bucket, access key ID and ciphertext in
  SharedPreferences. The secret itself exists only as AES-GCM ciphertext under
  a non-exportable Keystore key. Backup and device transfer exclude everything.

## 4. Learnings

- The platform pushes versions harder than the JVM side: Compose 2026.12
  requires compileSdk 37.1, which only `compileSdk { version = release(37) { minorApiLevel = 1 } }`
  expresses.
- A blanket `configurations.configureEach { exclude(kxml2) }` breaks Android
  lint's own classpath. Exclude it on the dependency instead.
- Robolectric runs no startup initializers. Lazy `WorkManager` and `KeyStore`
  in the object graph keep JVM tests possible without test-only hooks.
- `UiAutomation.executeShellCommand` does not use a shell (no quotes, no
  redirection). `dd of=<path>` with stdin writes a file as another owner.

## 5. Next steps

1. Install on the phone. Run `./gradlew :app:connectedDebugAndroidTest`
   (location test). Then set up against the real bucket and prefix, and check that
   the preview count matches what is in the bucket before pressing "Start backup".
2. Watch the first full run: FGS behaviour, daily `dataSync` limit, scan time
   for 20 k rows. The event log export is the tool for this.
3. Step 12: incremental scan by `GENERATION_MODIFIED`, if step 2 shows scans are slow.
4. Missing tests: MP4 location test, WorkManager `TestDriver` scheduling
   tests, Toxiproxy faults for the s3 client.
5. Card polish: next scheduled run, per-file upload percentage.
