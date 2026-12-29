package com.voltless.companion.hotspot

import android.content.Context
import android.net.wifi.WifiManager
import android.os.DeadObjectException
import android.util.Log
import com.voltless.priv.IPrivService
import com.voltless.priv.PrivHost
import com.voltless.priv.starter.PrivMethod
import com.voltless.priv.starter.PrivStarter
import com.voltless.priv.starter.SetupResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class ShizukuStatus { NOT_RUNNING, NEEDS_PERMISSION, READY }

/**
 * Same public shape as the old Shizuku-backed bridge (status / init / refresh /
 * requestPermission / isReady / call), on purpose -- HotspotManager, Radios and SettingsScreen
 * don't need to change at all. Internally this now talks to our own built-in privileged server
 * (see com.voltless.priv) instead of the external Shizuku app: "requestPermission" re-runs the
 * one-time setup (root, or wireless-adb reconnect/pairing) rather than a Shizuku permission
 * dialog, since there's no separate app to grant us anything -- we start the server ourselves.
 *
 * NEEDS_PERMISSION here means "set up before, but not attached right now" (e.g. after a reboot,
 * before wireless debugging has been switched back on) -- tapping the same "Grant" button the UI
 * already has re-runs setup instead of asking a second app for a permission.
 */
object ShizukuBridge {
    val status = MutableStateFlow(ShizukuStatus.NOT_RUNNING)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var appContext: Context

    fun init(context: Context) {
        appContext = context.applicationContext
        scope.launch {
            PrivHost.state.collect { state ->
                refresh()
                if (state == PrivHost.State.CONNECTED) {
                    // Every time a server attaches: re-apply what background sharing needs (OEM cleaners undo it).
                    scope.launch {
                        val result = call(appContext) { it.ensureBackgroundPrivileges() }
                        Log.i("Voltless", "background privileges: $result")
                    }
                }
            }
        }
        refresh()
    }

    fun refresh() {
        status.value = when {
            PrivHost.isAlive() -> ShizukuStatus.READY
            PrivStarter.lastMethod(appContext) != PrivMethod.NONE -> ShizukuStatus.NEEDS_PERMISSION
            else -> ShizukuStatus.NOT_RUNNING
        }
    }

    /** Re-runs setup: root re-elevates silently; wireless adb reconnects with the stored key. */
    fun requestPermission() {
        scope.launch {
            val wifi = appContext.getSystemService(WifiManager::class.java)
            val onWifi = wifi?.isWifiEnabled == true
            when (PrivStarter.setup(appContext, wirelessDebuggingReady = onWifi)) {
                is SetupResult.Success -> {}
                is SetupResult.Failure -> {}
                SetupResult.NeedsWirelessDebugging -> {
                    // Caller should use PrivSetupActivity directly for the deep link into
                    // Developer options the first time; this quick path just re-tries reconnects.
                }
            }
            refresh()
        }
    }

    fun isReady(): Boolean { refresh(); return status.value == ShizukuStatus.READY }

    /** Runs [block] against the privileged server. Returns "FAILED: ..." strings instead of throwing. */
    suspend fun call(ctx: Context, block: (IPrivService) -> String): String = withContext(Dispatchers.IO) {
        val service = PrivHost.service
            ?: return@withContext "FAILED: the privileged server is not running. Open Voltless and run Setup privilege."
        try {
            block(service)
        } catch (e: DeadObjectException) {
            PrivHost.clear()
            // Root can be restarted without the user; wireless debugging needs them.
            if (PrivStarter.lastMethod(appContext) == PrivMethod.ROOT) requestPermission()
            "FAILED: the privileged server stopped. Run Setup privilege again if it does not come back."
        } catch (e: Exception) {
            "FAILED: privileged call failed: ${e.message ?: e.javaClass.simpleName}"
        }
    }
}
