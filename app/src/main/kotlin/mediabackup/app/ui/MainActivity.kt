/*
 * Navigation between setup, home, details and the failed-files page. One
 * state variable; no configuration means setup, and setup is also where an
 * existing backup is changed.
 */
package mediabackup.app.ui

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import kotlinx.coroutines.delay

private enum class Screen { Setup, Home, Details, Failed, Activity }

private const val DEVICE_REFRESH_MS = 30_000L

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        // Light page in every system theme, so the bar icons stay dark.
        enableEdgeToEdge(
            SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        setContent {
            BackupTheme {
                Box(Modifier.fillMaxSize().background(Page).safeDrawingPadding()) { AppScreen(vm) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        vm.onResume()
    }
}

@Composable
private fun AppScreen(vm: AppViewModel) {
    val config by vm.config.collectAsState()
    var screen by rememberSaveable { mutableStateOf(if (config == null) Screen.Setup else Screen.Home) }
    val busy by vm.busy.collectAsState()
    val message by vm.message.collectAsState()
    val toSetup = {
        vm.startSetup()
        screen = Screen.Setup
    }
    LaunchedEffect(config == null) { if (config == null) toSetup() }
    LaunchedEffect(Unit) {
        while (true) {
            vm.refreshDevice()
            delay(DEVICE_REFRESH_MS)
        }
    }
    BackHandler(enabled = screen == Screen.Details || screen == Screen.Failed || screen == Screen.Activity) {
        screen = if (screen == Screen.Details) Screen.Home else Screen.Details
    }

    when (screen) {
        Screen.Setup -> {
            SetupScreen(vm, canLeave = config != null, onDone = { screen = Screen.Home })
        }

        Screen.Home -> {
            HomeScreen(vm, { screen = Screen.Details }, { screen = Screen.Failed }, toSetup)
        }

        Screen.Details -> {
            DetailsScreen(
                vm,
                onBack = { screen = Screen.Home },
                onFailed = { screen = Screen.Failed },
                onActivity = { screen = Screen.Activity },
                onSetup = toSetup,
            )
        }

        Screen.Failed -> {
            FailedScreen(vm, onBack = { screen = Screen.Details })
        }

        Screen.Activity -> {
            ActivityScreen(vm, onBack = { screen = Screen.Details })
        }
    }
    if (busy != null) LinearProgressIndicator(Modifier.fillMaxWidth())
    message?.let {
        AlertDialog(
            onDismissRequest = { vm.message.value = null },
            confirmButton = { TextButton(onClick = { vm.message.value = null }) { Text("OK") } },
            text = { Text(it) },
        )
    }
}
