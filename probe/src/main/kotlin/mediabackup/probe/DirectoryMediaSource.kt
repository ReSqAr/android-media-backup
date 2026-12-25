/*
 * A [MediaSource] over a plain directory, for the workbench (design §9.3): the
 * whole core runs against a real bucket without a phone.
 *
 * Media ids are assigned per path on first sight and stay stable for the life
 * of the process. `target.folder` is ignored; the directory is the folder.
 */
package mediabackup.probe

import mediabackup.core.LocalFile
import mediabackup.core.MediaSource
import mediabackup.core.RandomAccessSource
import mediabackup.core.ScanCursor
import mediabackup.core.Target
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.text.Normalizer
import kotlin.io.path.fileSize
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.isRegularFile
import kotlin.io.path.relativeTo

class DirectoryMediaSource(private val root: Path) : MediaSource {
    private val ids = HashMap<Path, Long>()
    private val paths = HashMap<Long, Path>()

    private fun idOf(path: Path): Long = ids.getOrPut(path) { (ids.size + 1L).also { paths[it] = path } }

    private fun describe(path: Path) =
        LocalFile(
            mediaId = idOf(path),
            relPath = Normalizer.normalize(path.relativeTo(root).joinToString("/"), Normalizer.Form.NFC),
            size = path.fileSize(),
            mtimeSec = path.getLastModifiedTime().toMillis() / 1000,
        )

    override fun scan(target: Target): Sequence<LocalFile> =
        Files
            .walk(root)
            .use { stream -> stream.filter { it.isRegularFile() }.sorted().toList() }
            .asSequence()
            .map(::describe)

    /** A plain directory has no change counter: every scan is a full one. */
    override fun cursor() = ScanCursor("directory", 0)

    override fun changedSince(target: Target, since: ScanCursor): List<LocalFile>? = null

    override fun count(target: Target) = scan(target).count()

    override fun stat(target: Target, mediaId: Long): LocalFile? =
        paths[mediaId]?.takeIf { it.isRegularFile() }?.let(::describe)

    override fun open(target: Target, mediaId: Long): RandomAccessSource {
        val channel = FileChannel.open(paths.getValue(mediaId), StandardOpenOption.READ)
        return object : RandomAccessSource {
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int =
                channel.read(ByteBuffer.wrap(buffer, offset, length), position)

            override fun close() = channel.close()
        }
    }
}
