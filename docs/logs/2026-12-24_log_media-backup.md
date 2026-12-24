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

## Q1 — What is a "source", and how do we read it? (asked, open)

Options: (A) MediaStore, (B) Storage Access Framework tree URI,
(C) all-files access (`MANAGE_EXTERNAL_STORAGE`) + plain `java.nio`.
Recommendation: C. Answer pending.
