/*
 * The watchdog (design §7.3): evaluates the attention states and posts one
 * notification per *new* problem. A problem that resolves is forgotten, so it
 * notifies again if it comes back. Runs after every drain, every 6 h and at app
 * start.
 */
package mediabackup.app.work

import android.content.Context
import mediabackup.app.data.Config
import mediabackup.app.data.TARGET_ID
import mediabackup.app.graph
import mediabackup.app.ui.describe
import mediabackup.core.Attention
import mediabackup.core.FileState
import mediabackup.core.Summary
import mediabackup.core.Tally
import mediabackup.core.attention

object Watchdog {
    fun attentionFor(context: Context, config: Config): List<Attention> {
        val graph = context.graph
        val summary =
            Summary(
                graph.db.dao().tallies(TARGET_ID).associate {
                    FileState.valueOf(it.state) to
                        Tally(it.files, it.bytes)
                },
            )
        val facts = graph.conditions.facts(config, graph.status)
        return attention(graph.state.meta(TARGET_ID), summary, facts, System.currentTimeMillis())
    }

    fun check(context: Context) {
        val graph = context.graph
        val config = graph.config.current() ?: return
        val notifying = attentionFor(context, config).filter { it.notifies }
        val kinds = notifying.map { it.javaClass.simpleName }.toSet()
        val fresh = notifying.firstOrNull { it.javaClass.simpleName !in graph.status.notified }
        when {
            notifying.isEmpty() -> Notifications.cancelAttention(context)
            fresh != null -> Notifications.notifyAttention(context, fresh.describe())
        }
        graph.status.notified = kinds
    }
}
