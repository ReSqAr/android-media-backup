/*
 * Application object and the small object graph every entry point (activity,
 * workers) shares. No DI framework: the graph is a handful of singletons.
 */
package mediabackup.app

import android.app.Application
import android.content.Context
import mediabackup.app.data.BackupDatabase
import mediabackup.app.data.Config
import mediabackup.app.data.ConfigStore
import mediabackup.app.data.RoomEvents
import mediabackup.app.data.RoomStateStore
import mediabackup.app.data.SecretBox
import mediabackup.app.data.StatusStore
import mediabackup.app.media.MediaStoreSource
import mediabackup.app.work.DeviceConditions
import mediabackup.app.work.Notifications
import mediabackup.app.work.ProgressTracker
import mediabackup.app.work.RunLock
import mediabackup.app.work.Scheduler
import mediabackup.core.Clock
import mediabackup.core.Drainer
import mediabackup.core.EventSink
import mediabackup.s3.S3Client

class App : Application() {
    lateinit var graph: Graph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = Graph(this)
        Notifications.createChannels(this)
    }
}

class Graph(context: Context) {
    val db = BackupDatabase.open(context)
    val config = ConfigStore(context)
    val status = StatusStore(context)
    val secrets = SecretBox()
    val state = RoomStateStore(db)
    val events = RoomEvents(db.dao())
    val media = MediaStoreSource(context)
    val conditions = DeviceConditions(context, config)
    val scheduler = Scheduler(context, config)
    val clock = Clock(System::currentTimeMillis)
    val progress = ProgressTracker()
    val runs = RunLock()

    fun objectStore(config: Config) = S3Client(config.s3Config(secrets), onBodyBytes = progress::inFlight)

    fun drainer(config: Config, sink: EventSink = events) =
        Drainer(media, objectStore(config), state, clock, sink, progress = progress)
}

val Context.graph: Graph get() = (applicationContext as App).graph
