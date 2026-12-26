package mediabackup.app

import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import mediabackup.app.work.Scheduler
import mediabackup.core.Mode
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Which drain is queued after each way of asking for one (the table in Scheduler.kt). */
@RunWith(RobolectricTestRunner::class)
class SchedulerTest {
    private val app = ApplicationProvider.getApplicationContext<App>()
    private val scheduler get() = app.graph.scheduler

    @Before
    fun setUp() {
        val config = Configuration.Builder().setExecutor(SynchronousExecutor()).build()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, config)
    }

    private fun drains() = WorkManager.getInstance(app).getWorkInfosForUniqueWork(Scheduler.DRAIN).get()

    private fun waiting() = drains().filter { it.state == WorkInfo.State.ENQUEUED }

    @Test
    fun `a new photo is not held back by a drain queued for hours later`() {
        scheduler.followUp(6 * 60 * 60 * 1000L)
        assertEquals(listOf(6 * 60 * 60 * 1000L), waiting().map { it.initialDelayMillis })

        scheduler.drain(Mode.Background)

        assertEquals(listOf(0L), waiting().map { it.initialDelayMillis })
    }

    @Test
    fun `asking twice queues one drain`() {
        scheduler.drain(Mode.Background)
        scheduler.drain(Mode.Background)

        assertEquals(1, waiting().size)
    }
}
