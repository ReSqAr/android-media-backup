#!/usr/bin/env python3
# /// script
# requires-python = ">=3.10"
# dependencies = ["boto3"]
# ///
"""Hetzner Object Storage conformance probe for the media backup app.

Answers the assumptions in design §3.3 / §10.1 against a real bucket.

SAFETY — the bucket holds important data:
  * Every write, copy, delete and multipart call goes through `Scratch`, which
    refuses any key outside one fresh prefix `backup_test_<UTC timestamp>_<random>/`.
  * Outside that prefix the probe only *reads* bucket-level settings
    (GetBucketVersioning, GetBucketLifecycleConfiguration). It never changes
    bucket configuration and never lists or touches other keys.
  * Cleanup deletes only keys this run created (tracked in memory, re-checked
    against the prefix) and aborts only multipart uploads this run created.

Usage (either):
  uv run hetzner_probe.py                      # uv fetches Python + boto3 itself
  python3 -m venv v && v/bin/pip install boto3 && v/bin/python hetzner_probe.py
  # macOS: if pip says "the ssl module in Python is not available", that Python
  # was built without OpenSSL; use uv, or /usr/bin/python3 for the venv.
  export S3_ENDPOINT=https://nbg1.your-objectstorage.com S3_BUCKET=<bucket> \
         S3_REGION=nbg1 AWS_ACCESS_KEY_ID=... AWS_SECRET_ACCESS_KEY=...
  python3 hetzner_probe.py            # prints a markdown report, also writes probe_report_<ts>.md
"""

import base64
import datetime as dt
import email.utils
import hashlib
import os
import secrets
import sys
import time
import traceback

import boto3
from botocore.config import Config
from botocore.exceptions import ClientError

MiB = 1024 * 1024


def b64md5(data: bytes) -> str:
    return base64.b64encode(hashlib.md5(data).digest()).decode()


def err_code(e: Exception) -> str:
    if isinstance(e, ClientError):
        return e.response.get("Error", {}).get("Code", "?")
    return type(e).__name__


class Scratch:
    """The only object allowed to mutate the bucket. Every key must lie under `prefix`."""

    def __init__(self, s3, bucket: str):
        stamp = dt.datetime.now(dt.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
        self.prefix = f"backup_test_{stamp}_{secrets.token_hex(3)}/"
        self.s3, self.bucket = s3, bucket
        self.created_keys: set[str] = set()
        self.created_uploads: list[tuple[str, str]] = []

    def key(self, name: str) -> str:
        return self.prefix + name

    def _check(self, key: str) -> None:
        if not key.startswith(self.prefix) or len(key) <= len(self.prefix):
            raise RuntimeError(f"refusing to touch key outside scratch prefix: {key!r}")

    def put(self, key, body, **kw):
        self._check(key)
        self.created_keys.add(key)
        return self.s3.put_object(Bucket=self.bucket, Key=key, Body=body, **kw)

    def head(self, key):
        self._check(key)
        return self.s3.head_object(Bucket=self.bucket, Key=key)

    def list(self, **kw):
        return self.s3.list_objects_v2(Bucket=self.bucket, Prefix=self.prefix, **kw)

    def create_mpu(self, key):
        self._check(key)
        self.created_keys.add(key)
        r = self.s3.create_multipart_upload(Bucket=self.bucket, Key=key)
        self.created_uploads.append((key, r["UploadId"]))
        return r["UploadId"]

    def upload_part(self, key, upload_id, n, body, md5=None):
        self._check(key)
        kw = {"ContentMD5": md5} if md5 else {}
        return self.s3.upload_part(Bucket=self.bucket, Key=key, UploadId=upload_id,
                                   PartNumber=n, Body=body, **kw)

    def complete(self, key, upload_id, parts):
        self._check(key)
        return self.s3.complete_multipart_upload(
            Bucket=self.bucket, Key=key, UploadId=upload_id,
            MultipartUpload={"Parts": parts})

    def abort(self, key, upload_id):
        self._check(key)
        return self.s3.abort_multipart_upload(Bucket=self.bucket, Key=key, UploadId=upload_id)

    def list_parts(self, key, upload_id):
        self._check(key)
        return self.s3.list_parts(Bucket=self.bucket, Key=key, UploadId=upload_id)

    def list_mpus(self):
        return self.s3.list_multipart_uploads(Bucket=self.bucket, Prefix=self.prefix)

    def copy(self, src, dst, **kw):
        self._check(src)
        self._check(dst)
        self.created_keys.add(dst)
        return self.s3.copy_object(Bucket=self.bucket, Key=dst,
                                   CopySource={"Bucket": self.bucket, "Key": src}, **kw)

    def cleanup(self):
        for key, upload_id in self.created_uploads:
            try:
                self.abort(key, upload_id)
            except ClientError:
                pass  # already completed or aborted
        for key in sorted(self.created_keys):
            self._check(key)
            try:
                self.s3.delete_object(Bucket=self.bucket, Key=key)
            except ClientError:
                pass
        left = self.list().get("KeyCount", 0)
        return left


class Report:
    def __init__(self):
        self.rows: list[tuple[str, str, str]] = []

    def add(self, check: str, result: str, detail: str = ""):
        self.rows.append((check, result, detail))
        print(f"  {result:<5} {check}  {detail}", file=sys.stderr)

    def markdown(self, header: str) -> str:
        out = [header, "", "| Check | Result | Detail |", "| --- | --- | --- |"]
        out += [f"| {c} | {r} | {d.replace('|', '/')} |" for c, r, d in self.rows]
        return "\n".join(out) + "\n"


def client(checksums: str):
    return boto3.client(
        "s3",
        endpoint_url=os.environ["S3_ENDPOINT"],
        region_name=os.environ.get("S3_REGION", "us-east-1"),
        config=Config(
            s3={"addressing_style": "path"},
            signature_version="s3v4",
            retries={"max_attempts": 1, "mode": "standard"},
            # 'when_required' mimics the app's own client (plain payload + Content-MD5).
            request_checksum_calculation=checksums,
            response_checksum_validation="when_required",
        ),
    )


def run(rep: Report, s3, sc: Scratch, s3_default) -> None:
    bucket = sc.bucket

    def check(name, fn):
        try:
            fn()
        except Exception as e:  # one failing check must not stop the probe
            rep.add(name, "ERROR", f"{err_code(e)}: {e}".splitlines()[0][:200])
            traceback.print_exc(file=sys.stderr)

    # --- bucket-level, read-only ------------------------------------------------
    def versioning():
        r = s3.get_bucket_versioning(Bucket=bucket)
        rep.add("bucket versioning (read-only)", "INFO", r.get("Status", "never enabled"))

    def lifecycle():
        try:
            r = s3.get_bucket_lifecycle_configuration(Bucket=bucket)
            rep.add("bucket lifecycle rules (read-only)", "INFO", f"{len(r.get('Rules', []))} rule(s)")
        except ClientError as e:
            rep.add("bucket lifecycle rules (read-only)", "INFO", err_code(e))

    # --- single PUT -----------------------------------------------------------
    small = secrets.token_bytes(64 * 1024)
    k_small = sc.key("small.bin")

    def put_md5_ok():
        t0 = time.time()
        r = sc.put(k_small, small, ContentMD5=b64md5(small), Metadata={"mtime": "1700000000"})
        server = email.utils.parsedate_to_datetime(r["ResponseMetadata"]["HTTPHeaders"]["date"])
        skew = server.timestamp() - (t0 + time.time()) / 2
        rep.add("PUT with correct Content-MD5", "OK")
        rep.add("clock skew (server Date - local)", "INFO", f"{skew:+.1f} s")
        etag = r["ETag"].strip('"')
        md5 = hashlib.md5(small).hexdigest()
        rep.add("single-part ETag == MD5 hex", "OK" if etag == md5 else "DIFF", etag)

    def put_md5_bad():
        k = sc.key("bad_md5.bin")
        try:
            sc.put(k, small, ContentMD5=b64md5(b"not the body"))
            rep.add("PUT with WRONG Content-MD5 is rejected", "FAIL", "accepted!")
        except ClientError as e:
            code = err_code(e)
            exists = True
            try:
                sc.head(k)
            except ClientError:
                exists = False
            rep.add("PUT with WRONG Content-MD5 is rejected",
                    "OK" if not exists else "FAIL", f"{code}; object exists afterwards: {exists}")

    def head():
        r = sc.head(k_small)
        rep.add("HEAD", "OK",
                f"size={r['ContentLength']} lastModified={r['LastModified'].isoformat()} "
                f"etag={r['ETag']} meta={r.get('Metadata')}")
        rep.add("x-amz-meta-* returned", "OK" if r.get("Metadata", {}).get("mtime") == "1700000000" else "DIFF",
                str(r.get("Metadata")))

    def default_checksums():
        k = sc.key("sdk_default_checksum.bin")
        sc.created_keys.add(k)  # created through a second client; still scratch
        sc._check(k)
        s3_default.put_object(Bucket=bucket, Key=k, Body=small)
        rep.add("PUT with SDK default CRC checksum (info)", "OK", "accepted")

    # --- listing ----------------------------------------------------------------
    names = ["a.jpg", "b c.jpg", "plus+sign.jpg", "pct%25.jpg", "ümlaut_é.jpg", "sub/dir/x.mp4"]

    def listing():
        for n in names:
            sc.put(sc.key(n), b"x", ContentMD5=b64md5(b"x"))
        seen, token, pages = [], None, 0
        while True:
            kw = {"MaxKeys": 2}
            if token:
                kw["ContinuationToken"] = token
            r = sc.list(**kw)
            pages += 1
            seen += [o["Key"] for o in r.get("Contents", [])]
            if not r.get("IsTruncated"):
                break
            token = r["NextContinuationToken"]
        want = {sc.key(n) for n in names}
        missing = want - set(seen)
        rep.add("ListObjectsV2 paginated, odd keys round-trip", "OK" if not missing else "FAIL",
                f"{pages} pages; missing={sorted(missing)}")

    # --- multipart ----------------------------------------------------------------
    p1, p2 = secrets.token_bytes(5 * MiB), secrets.token_bytes(1 * MiB)
    k_mp = sc.key("multipart.bin")

    def multipart():
        t_create = dt.datetime.now(dt.timezone.utc)
        uid = sc.create_mpu(k_mp)
        e1 = sc.upload_part(k_mp, uid, 1, p1, b64md5(p1))["ETag"]
        try:
            sc.upload_part(k_mp, uid, 2, p2, b64md5(b"wrong"))
            rep.add("UploadPart with WRONG Content-MD5 is rejected", "FAIL", "accepted!")
        except ClientError as e:
            rep.add("UploadPart with WRONG Content-MD5 is rejected", "OK", err_code(e))
        e2 = sc.upload_part(k_mp, uid, 2, p2, b64md5(p2))["ETag"]
        parts = sc.list_parts(k_mp, uid).get("Parts", [])
        rep.add("ListParts", "OK" if len(parts) == 2 else "DIFF", f"{len(parts)} parts")
        ups = [u["UploadId"] for u in sc.list_mpus().get("Uploads", [])]
        rep.add("ListMultipartUploads sees our upload", "OK" if uid in ups else "FAIL", f"{len(ups)} upload(s)")
        time.sleep(5)  # separates initiation time from completion time
        t_complete = dt.datetime.now(dt.timezone.utc)
        r = sc.complete(k_mp, uid, [{"PartNumber": 1, "ETag": e1}, {"PartNumber": 2, "ETag": e2}])
        etag = r["ETag"].strip('"')
        expect = hashlib.md5(hashlib.md5(p1).digest() + hashlib.md5(p2).digest()).hexdigest() + "-2"
        rep.add("multipart ETag == md5(part md5s)-N", "OK" if etag == expect else "DIFF", etag)
        lm = sc.head(k_mp)["LastModified"]
        closer = "completion" if abs((lm - t_complete).total_seconds()) < abs((lm - t_create).total_seconds()) else "initiation"
        rep.add("multipart LastModified ≈ initiation or completion", "INFO",
                f"{closer} (lm={lm.isoformat()}, create={t_create.isoformat()}, complete={t_complete.isoformat()})")
        listed = [o for o in sc.list().get("Contents", []) if o["Key"] == k_mp]
        if listed:
            rep.add("listing LastModified == HEAD LastModified", "OK" if listed[0]["LastModified"] == lm else "DIFF",
                    listed[0]["LastModified"].isoformat())

    def abort():
        k = sc.key("aborted.bin")
        uid = sc.create_mpu(k)
        sc.upload_part(k, uid, 1, p2, b64md5(p2))
        sc.abort(k, uid)
        try:
            sc.list_parts(k, uid)
            rep.add("AbortMultipartUpload", "DIFF", "upload still listable")
        except ClientError as e:
            rep.add("AbortMultipartUpload", "OK", f"then ListParts -> {err_code(e)}")

    # --- copy -------------------------------------------------------------------
    def copy():
        etag = sc.head(k_small)["ETag"]
        sc.copy(k_small, sc.key("archive/small.bin." + etag.strip('"')), CopySourceIfMatch=etag)
        rep.add("CopyObject within bucket, If-Match correct", "OK")
        try:
            sc.copy(k_small, sc.key("archive/should_not_exist.bin"), CopySourceIfMatch='"0000"')
            rep.add("CopyObject If-Match WRONG is rejected", "FAIL", "copied anyway")
        except ClientError as e:
            rep.add("CopyObject If-Match WRONG is rejected", "OK", err_code(e))

    for name, fn in [("versioning", versioning), ("lifecycle", lifecycle), ("put ok", put_md5_ok),
                     ("put bad md5", put_md5_bad), ("head", head), ("sdk default checksum", default_checksums),
                     ("listing", listing), ("multipart", multipart), ("abort", abort), ("copy", copy)]:
        check(name, fn)


def main() -> int:
    s3 = client("when_required")
    s3_default = client("when_supported")
    sc = Scratch(s3, os.environ["S3_BUCKET"])
    rep = Report()
    print(f"scratch prefix: {sc.prefix}", file=sys.stderr)
    try:
        run(rep, s3, sc, s3_default)
    finally:
        left = sc.cleanup()
        rep.add("cleanup: scratch prefix empty", "OK" if left == 0 else "DIFF", f"{left} key(s) left in {sc.prefix}")
    stamp = dt.datetime.now(dt.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    md = rep.markdown(f"# Probe report {stamp}\n\nendpoint `{os.environ['S3_ENDPOINT']}`, scratch prefix `{sc.prefix}`")
    print(md)
    with open(f"probe_report_{stamp}.md", "w") as f:
        f.write(md)
    return 0


if __name__ == "__main__":
    sys.exit(main())
