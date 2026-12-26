/*
 * The sync rule (design §5.4), rclone's `--update --use-server-modtime`:
 *
 * ```text
 *   matches(local, remote) =  remote exists
 *                          && remote.size == local.size
 *                          && local.mtime <= remote.lastModified + tolerance
 *   tolerance = |measured clock skew| + 2 s            (both clocks have 1 s resolution)
 * ```
 *
 * `remote.lastModified` is the upload (completion) time, so an unchanged file is
 * always older than its upload. The tolerance is kept as small as the measured
 * skew allows, because it is also a blind spot: a same-size edit within the
 * tolerance after an upload is taken for the uploaded version. A `touch` costs
 * one re-upload (with archive).
 */
package mediabackup.core

import kotlin.math.abs

const val CLOCK_RESOLUTION_SLACK_SEC = 2L

fun toleranceSec(clockSkewSec: Long): Long = abs(clockSkewSec) + CLOCK_RESOLUTION_SLACK_SEC

fun matches(local: LocalFile, remote: RemoteObject?, toleranceSec: Long): Boolean =
    remote != null &&
        remote.size == local.size &&
        local.mtimeSec <= remote.lastModifiedSec + toleranceSec

fun matches(record: FileRecord, remote: RemoteObject?, toleranceSec: Long): Boolean =
    matches(LocalFile(record.mediaId, record.relPath, record.size, record.mtimeSec), remote, toleranceSec)
