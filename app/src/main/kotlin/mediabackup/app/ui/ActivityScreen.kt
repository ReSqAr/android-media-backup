/*
 * The activity log and its summary.
 *
 * ```text
 *   Details    Last check   nothing left to upload   Today 06:57
 *              Last upload  12 files · 51.9 MB       Yesterday 16:46
 *              All activity ›
 *   Activity   Today                                 day headings, so every line can show its time
 *                06:57:57  all files synced
 *                06:57:56  started (Background, …)
 *              Yesterday …
 * ```
 *
 * The page shows the log as it was written: every line, nothing folded or reworded.
 * Summarising is the Details screen's job. Lines are loaded a page at a time as the
 * list is scrolled; the log itself keeps 30 days.
 */
package mediabackup.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import mediabackup.app.data.EventEntity
import mediabackup.core.Level
import mediabackup.core.Tally

@Composable
fun ActivitySummary(vm: AppViewModel, onAll: () -> Unit) {
    val meta by vm.meta.collectAsState()
    val lastUpload by vm.lastUpload.collectAsState()
    Section(
        listOf(
            {
                val checked = meta.lastDrainSuccessMs
                SummaryRow("Last check", if (checked > 0) "Nothing left to upload" else null, dayAndTime(checked))
            },
            {
                val files = lastUpload.files
                SummaryRow(
                    "Last upload",
                    if (files >
                        0
                    ) {
                        "${count(files)} file${if (files == 1) "" else "s"} · ${bytes(lastUpload.bytes)}"
                    } else {
                        null
                    },
                    dayAndTime(meta.lastUploadMs),
                )
            },
            { ValueRow("All activity", "", onClick = onAll) },
        ),
    )
}

@Composable
private fun SummaryRow(title: String, subtitle: String?, value: String) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 12.dp),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 16.sp)
            subtitle?.let { Text(it, color = Muted, fontSize = 13.sp) }
        }
        Text(value, fontSize = 16.sp)
    }
}

@Composable
fun ActivityScreen(vm: AppViewModel, onBack: () -> Unit) {
    val events by vm.events.collectAsState()
    val context = LocalContext.current
    val days = remember(events) { events.groupBy { day(it.ts) } }

    Column(Modifier.fillMaxSize().background(Page)) {
        TopBar("Activity", onBack) {
            TextButton(onClick = { vm.exportLog { context.startActivity(it) } }) { Text("Export log") }
        }
        if (events.isEmpty()) Text("Nothing yet.", Modifier.padding(20.dp), color = Muted)
        SelectionContainer {
            LazyColumn(Modifier.fillMaxSize()) {
                days.forEach { (day, lines) ->
                    stickyHeader(key = day.toString()) {
                        Text(
                            dayName(day),
                            Modifier.fillMaxWidth().background(Page).padding(horizontal = 20.dp, vertical = 10.dp),
                            color = Muted,
                            fontSize = 14.sp,
                        )
                    }
                    items(lines, key = { it.id }) { LogLine(it) }
                }
                item(key = "more") { LaunchedEffect(events.size) { vm.showMoreEvents(events.size) } }
            }
        }
    }
}

@Composable
private fun LogLine(event: EventEntity) {
    Row(Modifier.fillMaxWidth().background(Color.White).padding(horizontal = 20.dp, vertical = 7.dp)) {
        Text(
            timeOfDay(event.ts),
            Modifier.width(72.dp),
            color = Muted,
            style = TextStyle(fontSize = 13.sp, fontFeatureSettings = "tnum"),
        )
        Text(
            event.message,
            color =
                when (event.level) {
                    Level.Error.name -> Bad
                    Level.Warn.name -> AccentInk
                    else -> Color.Unspecified
                },
            fontSize = 13.sp,
            lineHeight = 18.sp,
        )
    }
}

private val UPLOAD_SIZE = Regex("""\((\d+) B\)$""")

/** Totals of "key (123 B)" upload lines, see the drainer's log. */
fun uploadTally(messages: List<String>) =
    Tally(
        messages.size,
        messages.sumOf {
            UPLOAD_SIZE
                .find(it)
                ?.groupValues
                ?.get(1)
                ?.toLong() ?: 0
        },
    )
