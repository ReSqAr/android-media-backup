package mediabackup.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class AttentionTest {
    private val ok =
        EnvironmentFacts(
            mediaPermission = true,
            locationPermission = true,
            notificationPermission = true,
            batteryUnrestricted = true,
            foregroundDenied = false,
            dailyFgsLimitHit = false,
            blockingGate = null,
            paused = false,
            setupAtMs = 0,
        )
    private val now = 10 * DAY_MS
    private val pending = Summary(mapOf(FileState.Pending to Tally(3, 300)))

    @Test
    fun `a healthy target needs no attention`() {
        assertEquals(emptyList<Attention>(), attention(TargetMeta(1, lastDrainSuccessMs = now), pending, ok, now))
    }

    @Test
    fun `most severe first`() {
        val meta = TargetMeta(1, authFailed = true, clockSkewSec = 500, lastDrainSuccessMs = now)
        val env = ok.copy(locationPermission = false, blockingGate = "waiting for Wi-Fi")
        assertEquals(
            listOf(
                Attention.Credentials,
                Attention.PermissionMissing(listOf("photo location")),
                Attention.ClockSkew(500),
                Attention.GateBlocking("waiting for Wi-Fi"),
            ),
            attention(meta, pending, env, now),
        )
    }

    @Test
    fun `a location access failure seen by a run counts as a missing permission`() {
        val meta = TargetMeta(1, locationAccessDenied = true, lastDrainSuccessMs = now)
        assertEquals(
            listOf(Attention.PermissionMissing(listOf("photo location"))),
            attention(meta, pending, ok, now),
        )
    }

    @Test
    fun `open work without progress for a day is stale, waiting for Wi-Fi does not notify`() {
        val meta = TargetMeta(1, lastDrainSuccessMs = now - DAY_MS - 1)
        val result = attention(meta, pending, ok.copy(blockingGate = "waiting for Wi-Fi"), now)
        assertEquals(listOf(Attention.GateBlocking("waiting for Wi-Fi"), Attention.Stale(now - DAY_MS - 1)), result)
        assertFalse(result.first().notifies)
        assertEquals(emptyList<Attention>(), attention(meta, Summary(emptyMap()), ok, now))
    }
}
