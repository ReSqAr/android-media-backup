/*
 * The checks behind the four setup steps (design §8.3). Pure functions over the
 * ports; the screens only show their results.
 *
 * ```text
 *   1 connect    checkConnection(store, clock)  → Connected(skew, folders) | Problem(kind)
 *   2 folder     checkFolder(input)             → Folder(prefix)           | Invalid(reason)
 *                store.listFolders(parent)        browse what the bucket already has
 *   3 permissions  (Android only)
 *   4 compare    scan + reconcileByListing, then Comparison.of(records)
 *                  already   Synced                       kept as they are
 *                  toUpload  not Synced, nothing at key   uploaded
 *                  different not Synced, other object     archived, then uploaded
 * ```
 *
 * A folder is a key prefix: no leading `/`, exactly one `/` between parts and
 * at the end, NFC (as keys are), no `.`/`..` parts. Empty means the bucket root.
 */
package mediabackup.core

import java.text.Normalizer
import kotlin.math.abs

enum class ConnectionProblem { Unreachable, Credentials, BucketNotFound, ClockSkew, Unexpected }

sealed interface ConnectionResult {
    data class Connected(val clockSkewSec: Long, val folders: List<String>) : ConnectionResult

    data class Problem(val kind: ConnectionProblem, val detail: String) : ConnectionResult
}

/** One listing request and the server clock: cheap, read-only, writes nothing. */
fun checkConnection(store: ObjectStore, clock: Clock): ConnectionResult =
    try {
        val folders = store.listFolders("")
        val skewSec = (clock.nowMs() - store.serverTimeMs()) / 1000
        if (abs(skewSec) > MAX_CLOCK_SKEW_SEC) {
            ConnectionResult.Problem(ConnectionProblem.ClockSkew, "the phone's clock is off by $skewSec s")
        } else {
            ConnectionResult.Connected(skewSec, folders)
        }
    } catch (e: StoreException.NoSuchBucket) {
        ConnectionResult.Problem(ConnectionProblem.BucketNotFound, e.message.orEmpty())
    } catch (e: StoreException.Auth) {
        ConnectionResult.Problem(ConnectionProblem.Credentials, e.message.orEmpty())
    } catch (e: StoreException.Transport) {
        ConnectionResult.Problem(ConnectionProblem.Unreachable, e.message.orEmpty())
    } catch (e: StoreException) {
        ConnectionResult.Problem(ConnectionProblem.Unexpected, e.message.orEmpty())
    }

/**
 * The signing region for well-known endpoints, so setup can skip asking for it:
 * `nbg1.your-objectstorage.com` → nbg1, `s3.eu-central-1.amazonaws.com` → eu-central-1.
 */
fun regionFromEndpoint(endpoint: String): String? {
    val host =
        endpoint
            .substringAfter("://")
            .substringBefore('/')
            .substringBefore(':')
            .lowercase()
    val labels = host.split('.')
    return when {
        host.endsWith(".your-objectstorage.com") && labels.size == 3 -> labels[0]
        host.endsWith(".amazonaws.com") -> labels.firstOrNull { it.count { c -> c == '-' } >= 2 }
        else -> null
    }
}

sealed interface FolderCheck {
    data class Folder(val prefix: String) : FolderCheck {
        fun keyFor(fileName: String) = prefix + fileName
    }

    data class Invalid(val reason: String) : FolderCheck
}

fun checkFolder(input: String): FolderCheck {
    val parts = Normalizer.normalize(input.trim(), Normalizer.Form.NFC).split('/').filter { it.isNotEmpty() }
    val bad = parts.firstOrNull { it == "." || it == ".." || it.any(Char::isISOControl) }
    return when {
        bad != null -> FolderCheck.Invalid("'$bad' can't be part of a folder name")
        parts.any { it.isBlank() } -> FolderCheck.Invalid("folder names can't be only spaces")
        else -> FolderCheck.Folder(parts.joinToString("") { "$it/" })
    }
}

data class Comparison(val already: Tally, val toUpload: Tally, val different: Tally) {
    val total get() =
        Tally(
            already.files + toUpload.files + different.files,
            already.bytes + toUpload.bytes + different.bytes,
        )

    companion object {
        fun of(records: Iterable<FileRecord>): Comparison {
            val groups =
                records.groupBy {
                    when {
                        it.state == FileState.Synced -> 0
                        it.remote == null -> 1
                        else -> 2
                    }
                }

            fun tally(group: Int) = groups[group].orEmpty().let { files -> Tally(files.size, files.sumOf { it.size }) }
            return Comparison(tally(0), tally(1), tally(2))
        }
    }
}
