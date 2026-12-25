/*
 * The core's [MediaSource] on MediaStore (design §8.2).
 *
 * ```text
 *   scan   MediaStore.Files, media_type ∈ {image, video}, relative_path LIKE '<folder>%'
 *          (the default query already hides pending and trashed items)
 *   changedSince  same, AND generation_modified > g   (only rows added/edited since)
 *   cursor        (MediaStore.getVersion, MediaStore.getGeneration) of the primary volume
 *   count         same selection as scan, _ID only
 *   stat   same columns for one _ID
 *   open   setRequireOriginal(Images|Video uri) → openFileDescriptor("r") → positional reads
 * ```
 *
 * The location guarantee lives in [open]: it is the only read path in the app,
 * it refuses to run without `ACCESS_MEDIA_LOCATION`, and `setRequireOriginal`
 * itself throws when the original bytes cannot be had. Either way the result is
 * [LocationAccessDenied], never redacted bytes.
 */
package mediabackup.app.media

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.provider.MediaStore
import android.provider.MediaStore.Files.FileColumns
import mediabackup.core.Keys
import mediabackup.core.LocalFile
import mediabackup.core.LocationAccessDenied
import mediabackup.core.MediaSource
import mediabackup.core.RandomAccessSource
import mediabackup.core.ScanCursor
import mediabackup.core.Target
import java.io.FileInputStream
import java.nio.ByteBuffer

class MediaStoreSource(private val context: Context) : MediaSource {
    private val resolver: ContentResolver = context.contentResolver
    private val files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
    private val projection =
        arrayOf(
            FileColumns._ID,
            FileColumns.RELATIVE_PATH,
            FileColumns.DISPLAY_NAME,
            FileColumns.SIZE,
            FileColumns.DATE_MODIFIED,
            FileColumns.MEDIA_TYPE,
        )
    private val mediaTypes =
        "(${FileColumns.MEDIA_TYPE} = ${FileColumns.MEDIA_TYPE_IMAGE} OR " +
            "${FileColumns.MEDIA_TYPE} = ${FileColumns.MEDIA_TYPE_VIDEO})"

    override fun scan(target: Target): Sequence<LocalFile> =
        query("$mediaTypes AND ${FileColumns.RELATIVE_PATH} LIKE ?", arrayOf(target.folder + "%"))
            .mapNotNull { it.toLocalFile(target) }
            .asSequence()

    override fun cursor() =
        ScanCursor(
            MediaStore.getVersion(context, MediaStore.VOLUME_EXTERNAL_PRIMARY),
            MediaStore.getGeneration(context, MediaStore.VOLUME_EXTERNAL_PRIMARY),
        )

    override fun changedSince(target: Target, since: ScanCursor): List<LocalFile>? {
        if (since.version != MediaStore.getVersion(context, MediaStore.VOLUME_EXTERNAL_PRIMARY)) return null
        return query(
            "$mediaTypes AND ${FileColumns.RELATIVE_PATH} LIKE ? AND ${FileColumns.GENERATION_MODIFIED} > ?",
            arrayOf(target.folder + "%", since.generation.toString()),
        ).mapNotNull { it.toLocalFile(target) }
    }

    override fun count(target: Target): Int =
        resolver
            .query(
                files,
                arrayOf(FileColumns._ID),
                "$mediaTypes AND ${FileColumns.RELATIVE_PATH} LIKE ?",
                arrayOf(target.folder + "%"),
                null,
            )?.use { it.count } ?: 0

    override fun stat(target: Target, mediaId: Long): LocalFile? =
        query("$mediaTypes AND ${FileColumns._ID} = ?", arrayOf(mediaId.toString()))
            .firstOrNull()
            ?.toLocalFile(target)

    override fun open(target: Target, mediaId: Long): RandomAccessSource {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw LocationAccessDenied("ACCESS_MEDIA_LOCATION is not granted")
        }
        val row =
            query("${FileColumns._ID} = ?", arrayOf(mediaId.toString())).firstOrNull()
                ?: throw java.io.FileNotFoundException("media $mediaId no longer exists")
        val collection =
            if (row.mediaType == FileColumns.MEDIA_TYPE_VIDEO) {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            } else {
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            }
        val original = MediaStore.setRequireOriginal(ContentUris.withAppendedId(collection, mediaId))
        val descriptor =
            try {
                resolver.openFileDescriptor(original, "r")
                    ?: throw java.io.FileNotFoundException("media $mediaId could not be opened")
            } catch (e: SecurityException) {
                throw LocationAccessDenied("original bytes refused: ${e.message}")
            } catch (e: UnsupportedOperationException) {
                throw LocationAccessDenied("original bytes refused: ${e.message}")
            }
        val stream = FileInputStream(descriptor.fileDescriptor)
        val channel = stream.channel
        return object : RandomAccessSource {
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int =
                channel.read(ByteBuffer.wrap(buffer, offset, length), position)

            override fun close() {
                stream.close()
                descriptor.close()
            }
        }
    }

    private class Row(
        val id: Long,
        val relativePath: String,
        val displayName: String,
        val size: Long?,
        val dateModified: Long?,
        val mediaType: Int,
    )

    private fun Row.toLocalFile(target: Target): LocalFile? {
        if (size == null || dateModified == null || !relativePath.startsWith(target.folder)) return null
        return LocalFile(id, Keys.relPath(target.folder, relativePath, displayName), size, dateModified)
    }

    private fun query(selection: String, args: Array<String>): List<Row> =
        resolver
            .query(files, projection, selection, args, null)
            ?.use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.row()) }
            }.orEmpty()

    private fun Cursor.row() =
        Row(
            id = getLong(0),
            relativePath = getString(1) ?: "",
            displayName = getString(2) ?: "",
            size = if (isNull(3)) null else getLong(3),
            dateModified = if (isNull(4)) null else getLong(4),
            mediaType = getInt(5),
        )
}
