/*
 * Key mapping (design §5.2): where a local file lives in the bucket.
 *
 * ```text
 *   relPath = RELATIVE_PATH − target.folder + DISPLAY_NAME            (NFC)
 *   key     = prefix + relPath
 *   archive = prefix.trimEnd('/') + ".overwritten/" + relPath + "." + etag
 *
 *   prefix "phones/pixel11/camera/", DCIM/Camera/PXL_1.jpg, etag 5d41…
 *     key     phones/pixel11/camera/PXL_1.jpg
 *     archive phones/pixel11/camera.overwritten/PXL_1.jpg.5d41…
 * ```
 *
 * The mapping is a pure function of the target and the file, so no mapping
 * table exists and a rebuilt DB lands on the same keys.
 */
package mediabackup.core

import java.text.Normalizer

const val MAX_KEY_BYTES = 1024

object Keys {
    fun relPath(folder: String, relativePath: String, displayName: String): String {
        val below = relativePath.removePrefix(folder)
        return Normalizer.normalize(below + displayName, Normalizer.Form.NFC)
    }

    fun objectKey(target: Target, relPath: String): String = target.prefix + relPath

    fun archivePrefix(target: Target): String = target.prefix.trimEnd('/') + ".overwritten/"

    fun archiveKey(target: Target, relPath: String, etag: String): String =
        archivePrefix(target) + relPath + "." + etag.trim('"')

    /** Null when the key is usable, otherwise the reason it is not. */
    fun invalidReason(key: String): String? {
        val bytes = key.toByteArray(Charsets.UTF_8).size
        return if (bytes > MAX_KEY_BYTES) "key is $bytes bytes, limit is $MAX_KEY_BYTES" else null
    }
}
