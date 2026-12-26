/*
 * What the device knows and the core does not: gates (network, battery,
 * charger) and the facts behind the attention states (permissions, battery
 * exemption, foreground-service trouble).
 *
 * Warm phone: at thermal status ≥ MODERATE (Android's own "starting to
 * throttle" level) background uploads pause between files and re-check every
 * minute; "Back up now" ignores it like every other gate.
 *
 * Background drains also carry the gates as WorkManager constraints; checking
 * them here as well lets a running drain stop between files the moment the
 * phone leaves Wi-Fi, with a reason the card can show.
 */
package mediabackup.app.work

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import mediabackup.app.data.Config
import mediabackup.app.data.ConfigStore
import mediabackup.app.data.StatusStore
import mediabackup.core.Conditions
import mediabackup.core.EnvironmentFacts
import mediabackup.core.Mode

class DeviceConditions(private val context: Context, private val config: ConfigStore) : Conditions {
    override fun blockingGate(mode: Mode): String? = if (mode == Mode.BackUpNow) null else gateReason()

    fun gateReason(): String? {
        val network = networkCapabilities()
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val batteryLow = battery?.getBooleanExtra(BatteryManager.EXTRA_BATTERY_LOW, false) == true
        val plugged = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        return when {
            network == null -> "waiting for a network"
            !network.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) -> "waiting for Wi-Fi"
            batteryLow -> "battery low"
            config.current()?.requireCharging == true && !plugged -> "waiting for the charger"
            config.current()?.pauseWhenWarm != false && isWarm() -> "paused while the phone is warm"
            else -> null
        }
    }

    fun thermalStatus(): Int = context.getSystemService(PowerManager::class.java).currentThermalStatus

    fun isWarm(): Boolean = thermalStatus() >= PowerManager.THERMAL_STATUS_MODERATE

    fun isMetered(): Boolean =
        networkCapabilities()?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true

    fun facts(config: Config, status: StatusStore) =
        EnvironmentFacts(
            mediaPermission =
                granted(Manifest.permission.READ_MEDIA_IMAGES) && granted(Manifest.permission.READ_MEDIA_VIDEO),
            locationPermission = granted(Manifest.permission.ACCESS_MEDIA_LOCATION),
            notificationPermission = granted(Manifest.permission.POST_NOTIFICATIONS),
            batteryUnrestricted = batteryUnrestricted(),
            foregroundDenied = status.foregroundDenied,
            dailyFgsLimitHit = status.dailyFgsLimitHit,
            blockingGate = gateReason(),
            paused = config.paused,
            setupAtMs = config.setupAtMs,
        )

    fun granted(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun batteryUnrestricted(): Boolean =
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

    private fun networkCapabilities(): NetworkCapabilities? {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        return cm.getNetworkCapabilities(cm.activeNetwork)
    }
}
