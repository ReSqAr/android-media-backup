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

## Q2 — Workload and what is already in the bucket (asked, open)
