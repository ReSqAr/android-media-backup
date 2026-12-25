# Probe report 2026-12-25 (Hetzner, nbg1)

Run by the user with `hetzner_probe.py`, scratch prefix
`backup_test_20261225T073300Z_c9d6bb/` (cleaned up, 0 keys left).

| Check | Result | Detail |
| --- | --- | --- |
| bucket versioning (read-only) | INFO | never enabled |
| bucket lifecycle rules (read-only) | INFO | NoSuchLifecycleConfiguration |
| PUT with correct Content-MD5 | OK |  |
| clock skew (server Date - local) | INFO | -0.8 s |
| single-part ETag == MD5 hex | OK | 4bd56f8d832e03d01239ab512da698e1 |
| PUT with WRONG Content-MD5 is rejected | OK | BadDigest; object exists afterwards: False |
| HEAD | OK | size=65536 lastModified=2026-12-25T07:33:00+00:00 meta={'mtime': '1700000000'} |
| x-amz-meta-* returned | OK | {'mtime': '1700000000'} |
| PUT with SDK default CRC checksum (info) | OK | accepted |
| ListObjectsV2 paginated, odd keys round-trip | OK | 4 pages; missing=[] |
| UploadPart with WRONG Content-MD5 is rejected | OK | BadDigest |
| ListParts | OK | 2 parts |
| ListMultipartUploads sees our upload | OK | 1 upload(s) |
| multipart ETag == md5(part md5s)-N | OK | 866c0b50c9e6733d4aaa9cd98466df17-2 |
| multipart LastModified ≈ initiation or completion | INFO | completion (lm 07:33:10, create 07:33:02.2, complete 07:33:10.3) |
| listing LastModified == HEAD LastModified | DIFF | listing 07:33:10.363 (ms), HEAD 07:33:10 (s) |
| AbortMultipartUpload | OK | then ListParts -> NoSuchKey (not NoSuchUpload) |
| CopyObject within bucket, If-Match correct | OK |  |
| CopyObject If-Match WRONG is rejected | OK | PreconditionFailed |
| cleanup: scratch prefix empty | OK | 0 key(s) left |

## Consequences for the design

- All §3.3 assumptions hold: `Content-MD5` enforced on PUT and UploadPart,
  ListMultipartUploads/Abort work, CopyObject honours If-Match, clock skew < 1 s.
- Multipart `LastModified` is the *completion* time (AWS uses initiation).
  The sync rule is safe either way; noted for completeness.
- `LastModified` precision differs: listing has milliseconds, HEAD (HTTP date)
  only seconds. The app truncates remote times to whole seconds everywhere and
  never uses `LastModified` as an identity; object identity is the ETag.
- A vanished multipart upload is reported as `NoSuchKey`, not `NoSuchUpload`.
  `:s3` maps both to `StoreError.NoSuchUpload` on multipart operations.
- Lifecycle rules were not tested (read-only probe); not needed, orphan cleanup
  uses ListMultipartUploads.
- `x-amz-meta-*` works (rclone's `mtime` key would be readable via HEAD); not
  used in v1 because listings do not return metadata.
- The SDK's default CRC checksums are accepted, so Q5's compatibility argument
  against the AWS SDK is weaker than assumed; the decision stands on
  `Content-MD5` (confirmed enforced) and control over streaming/retries.
