package mediabackup.core

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import kotlin.random.Random

/**
 * Random interleavings of local changes, store faults and process deaths
 * (design §9.1). After the faults stop and the queue drains, the invariants
 * must hold whatever happened before:
 *
 *  1. every local file is Synced and its bytes are in the bucket at its key;
 *  2. every object that was replaced has an archive copy;
 *  3. once the orphan age (7 days) has passed, the next daily cleanup leaves no
 *     multipart upload behind (an upload whose Create committed but whose response
 *     was lost has no session, so it is treated like another tool's upload and
 *     waits out the full age).
 */
class SimulationTest {
    companion object {
        /** `SIM_SEEDS=500 ./gradlew :core:test` for a longer sweep. */
        @JvmStatic
        fun seeds() = (1..(System.getenv("SIM_SEEDS")?.toInt() ?: 40)).toList()
    }

    private val target = Target(1, "DCIM/Camera/", "cam/")
    private val operations = listOf("put", "uploadPart", "complete", "createMultipart", "head", "copy", "list")

    @ParameterizedTest
    @MethodSource("seeds")
    fun `invariants hold after arbitrary faults and crashes`(seed: Int) {
        val rnd = Random(seed)
        val clock = FakeClock()
        val media = FakeMediaSource()
        val store = FakeObjectStore(clock)
        val state = InMemoryStateStore()
        val events = RecordingEvents()
        val drainer = Drainer(media, store, state, clock, events, random = { rnd.nextDouble() })
        val trace = mutableListOf<String>()

        repeat(40) { step ->
            when (rnd.nextInt(10)) {
                0, 1, 2 -> {
                    media.add("f$step.jpg", randomBytes(rnd), clock.now / 1000).also { trace += "add f$step" }
                }

                3 -> {
                    media.entries.keys.randomOrNull(rnd)?.let {
                        media.edit(it, randomBytes(rnd), clock.now / 1000)
                        trace += "edit $it"
                    }
                }

                4 -> {
                    media.entries.keys
                        .randomOrNull(rnd)
                        ?.let { media.remove(it).also { _ -> trace += "remove $it" } }
                }

                5, 6 -> {
                    injectFault(rnd, store).also { trace += "fault $it" }
                }

                else -> {
                    trace += "drain"
                    try {
                        drainer.drain(target, Mode.Background, { null }, { null })
                    } catch (_: Crash) {
                        trace += "crash"
                    }
                }
            }
            clock.advanceSec(rnd.nextLong(1, 600))
        }

        store.clearFaults()
        repeat(20) {
            clock.advanceSec(7 * 3600)
            if (drainer.drain(target, Mode.Background, { null }, { null }) == DrainResult.Drained) {
                clock.advanceSec(8 * 24 * 3600)
                assertEquals(DrainResult.Drained, drainer.drain(target, Mode.Background, { null }, { null }))
                return assertInvariants(media, store, state, trace)
            }
        }
        fail<Unit>("queue did not drain; trace=$trace")
    }

    private fun assertInvariants(
        media: FakeMediaSource,
        store: FakeObjectStore,
        state: InMemoryStateStore,
        trace: List<String>,
    ) {
        for (entry in media.entries.values) {
            val relPath = entry.file.relPath
            assertEquals(FileState.Synced, state.file(target.id, relPath)?.state, "$relPath; $trace")
            assertArrayEquals(entry.bytes, store.objects["cam/$relPath"]?.bytes, "$relPath; $trace")
        }
        for ((key, etag) in store.overwritten) {
            val archive = "cam.overwritten/" + key.removePrefix("cam/") + "." + etag
            assertTrue(archive in store.objects, "missing archive $archive; $trace")
        }
        assertEquals(
            0,
            store.pendingUploadCount,
            "uploads=${store.pendingUploads} sessions=${state.uploadSessions.values} " +
                "files=${state.records.values.map { it.relPath to it.state }} $trace ${store.calls}",
        )
    }

    private fun randomBytes(rnd: Random): ByteArray {
        val size = if (rnd.nextInt(8) == 0) MIN_PART_SIZE + rnd.nextInt(1, 1000) else rnd.nextInt(1, 2000)
        return rnd.nextBytes(size)
    }

    private fun injectFault(rnd: Random, store: FakeObjectStore): String {
        val operation = operations.random(rnd)
        val timing = FaultTiming.entries.random(rnd)
        val kind = rnd.nextInt(4)
        store.failNext(operation, timing) {
            when (kind) {
                0 -> StoreException.Transport("reset")
                1 -> StoreException.Server("503")
                2 -> StoreException.BadDigest("digest")
                else -> throw Crash()
            }
        }
        return "$operation/$timing/$kind"
    }
}
