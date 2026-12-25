/*
 * Developer CLI around the core and our S3 client.
 *
 * ```text
 *   probe                    rerun the Hetzner probe (§10.1) with *our* client, in a fresh
 *                            backup_test_<ts>_<rand>/ prefix that is emptied afterwards
 *   mirror <dir> <prefix>    the workbench (§9.3): mirror a local directory exactly like the
 *                            app mirrors DCIM/Camera, then print the status table; run it twice
 *                            to see adoption (second run uploads nothing)
 * ```
 *
 * Configuration from the environment, as for `docs/probe/hetzner_probe.py`:
 * S3_ENDPOINT, S3_BUCKET, S3_REGION, AWS_ACCESS_KEY_ID, AWS_SECRET_ACCESS_KEY.
 * Neither command ever deletes outside its own scratch prefix; `mirror` never
 * deletes at all.
 */
package mediabackup.probe

import mediabackup.core.Clock
import mediabackup.core.Drainer
import mediabackup.core.FileState
import mediabackup.core.InMemoryStateStore
import mediabackup.core.Mode
import mediabackup.core.Target
import mediabackup.s3.Credentials
import mediabackup.s3.S3Client
import mediabackup.s3.S3Config
import java.nio.file.Path
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val config = configFromEnv()
    val client = S3Client(config)
    when (args.firstOrNull()) {
        "probe" -> {
            exitProcess(Probe(client).run())
        }

        "mirror" -> {
            require(args.size == 3) { "usage: mirror <dir> <prefix>" }
            require(args[2].isNotEmpty()) { "prefix must not be empty" }
            mirror(client, Path.of(args[1]), args[2])
        }

        else -> {
            System.err.println("usage: probe | mirror <dir> <prefix>")
            exitProcess(2)
        }
    }
}

private fun configFromEnv(): S3Config {
    fun env(name: String) = System.getenv(name) ?: error("environment variable $name is not set")
    return S3Config(
        endpoint = env("S3_ENDPOINT"),
        region = System.getenv("S3_REGION") ?: "us-east-1",
        bucket = env("S3_BUCKET"),
        credentials = Credentials(env("AWS_ACCESS_KEY_ID"), env("AWS_SECRET_ACCESS_KEY")),
    )
}

private fun mirror(client: S3Client, dir: Path, prefix: String) {
    val state = InMemoryStateStore()
    val target = Target(1, "", prefix)
    val drainer =
        Drainer(DirectoryMediaSource(dir), client, state, Clock(System::currentTimeMillis), { level, kind, message ->
            println("%-5s %-9s %s".format(level, kind, message))
        })
    val result = drainer.drain(target, Mode.BackUpNow, { null }, { null })
    println("\nresult: $result")
    val byState = state.files(target.id).groupBy { it.state }
    for (s in FileState.entries) {
        val files = byState[s].orEmpty()
        println("%-9s %6d files %12d bytes".format(s, files.size, files.sumOf { it.size }))
    }
    byState[FileState.Failed].orEmpty().forEach { println("failed: ${it.relPath}: ${it.lastError}") }
}
