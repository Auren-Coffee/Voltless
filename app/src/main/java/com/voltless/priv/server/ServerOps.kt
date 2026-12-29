package com.voltless.priv.server

import android.content.AttributionSource
import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.voltless.priv.shizuku.Sys

/**
 * Fail-safe chains for the privileged server. Android moves and renames these APIs between releases and vendors block
 * some of them, so each job has several routes. A radio change counts as done only when the radio's real state agrees.
 *
 * Every command is a fixed argv built here. The only variable parts are our own application id and its uid, so no
 * caller-supplied string ever reaches a shell.
 */
internal class ServerOps(
    private val applicationId: String,
    private val runningAsUid: Int,
    private val shellContext: () -> Context,
    private val run: (Array<out String>) -> String,
) {
    private val callerPackage get() = if (runningAsUid == 0) "android" else Sys.SHELL_PACKAGE

    // ---- radios -------------------------------------------------------------------------------

    fun setBluetooth(enabled: Boolean): String {
        val verb = if (enabled) "enable" else "disable"
        val steps = mutableListOf<Pair<String, () -> Unit>>()
        for (pkg in listOf(Sys.SHELL_PACKAGE, callerPackage).distinct()) {
            if (Build.VERSION.SDK_INT >= 31) steps += "IBluetoothManager($pkg, attribution)" to {
                val source = AttributionSource.Builder(runningAsUid).setPackageName(pkg).build()
                if (enabled) btBinderCall(verb, source) else btBinderCall(verb, source, true)
            }
            steps += "IBluetoothManager($pkg)" to {
                if (enabled) btBinderCall(verb, pkg) else btBinderCall(verb, pkg, true)
            }
        }
        steps += "IBluetoothManager(legacy)" to { if (enabled) btBinderCall(verb) else btBinderCall(verb, true) }
        steps += "BluetoothAdapter" to {
            val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
                ?: throw IllegalStateException("no adapter")
            @Suppress("DEPRECATION", "MissingPermission")
            val accepted = if (enabled) adapter.enable() else adapter.disable()
            check(accepted) { "rejected" }
        }
        steps += "cmd bluetooth_manager" to { exec("/system/bin/cmd", "bluetooth_manager", verb) }
        steps += "svc bluetooth" to { exec("/system/bin/svc", "bluetooth", verb) }
        return chain(steps, 3_000L) { bluetoothOn() == enabled }
    }

    fun setWifi(enabled: Boolean): String {
        val steps = mutableListOf<Pair<String, () -> Unit>>()
        for (pkg in listOf(Sys.SHELL_PACKAGE, callerPackage).distinct()) {
            steps += "IWifiManager($pkg)" to {
                with(Sys) { check(wifiBinder().rcall("setWifiEnabled", pkg, enabled) != false) { "rejected" } }
            }
        }
        steps += "WifiManager" to {
            val manager = shellContext().getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
            @Suppress("DEPRECATION")
            check(manager.setWifiEnabled(enabled)) { "rejected" }
        }
        steps += "cmd wifi" to { exec("/system/bin/cmd", "wifi", "set-wifi-enabled", if (enabled) "enabled" else "disabled") }
        steps += "svc wifi" to { exec("/system/bin/svc", "wifi", if (enabled) "enable" else "disable") }
        return chain(steps, 4_000L) { wifiOn() == enabled }
    }

    private fun btBinderCall(method: String, vararg args: Any?) {
        val manager = serviceInterface("bluetooth_manager", "android.bluetooth.IBluetoothManager\$Stub")
        with(Sys) { check(manager.rcall(method, *args) != false) { "rejected" } }
    }

    private fun wifiBinder(): Any = serviceInterface("wifi", "android.net.wifi.IWifiManager\$Stub")

    private fun bluetoothOn(): Boolean? = runCatching {
        android.bluetooth.BluetoothAdapter.getDefaultAdapter()!!.isEnabled
    }.getOrNull() ?: globalFlag("bluetooth_on")

    private fun wifiOn(): Boolean? = runCatching {
        with(Sys) {
            when (wifiBinder().rcall("getWifiEnabledState") as Int) {
                3 -> true
                1 -> false
                else -> null
            }
        }
    }.getOrNull() ?: globalFlag("wifi_on")

    private fun globalFlag(name: String): Boolean? =
        runCatching { run(arrayOf("/system/bin/settings", "get", "global", name)).trim() != "0" }.getOrNull()

    // ---- staying alive in the background ------------------------------------------------------

    /**
     * Gives Voltless (and nothing else) the grants that background sharing and clipboard sync depend on, so the
     * user does not have to hunt through Settings. Each item lists alternative commands and all are tried, because
     * package-mode and uid-mode app-ops are stored separately and vendors honour different ones.
     */
    fun ensureBackgroundPrivileges(): String {
        val pkg = applicationId
        val items = mutableListOf<Pair<String, List<Array<String>>>>()

        fun grant(permission: String) {
            val full = "android.permission.$permission"
            items += permission to listOf(
                arrayOf("/system/bin/pm", "grant", pkg, full),
                arrayOf("/system/bin/cmd", "package", "grant", pkg, full),
            )
        }
        if (Build.VERSION.SDK_INT >= 31) grant("BLUETOOTH_CONNECT")
        if (Build.VERSION.SDK_INT >= 33) {
            grant("POST_NOTIFICATIONS")
            grant("NEARBY_WIFI_DEVICES")
        } else grant("ACCESS_FINE_LOCATION")

        val ops = mutableListOf(
            "SYSTEM_ALERT_WINDOW", "RUN_IN_BACKGROUND", "RUN_ANY_IN_BACKGROUND", "START_FOREGROUND",
            "WAKE_LOCK", "READ_CLIPBOARD",
        )
        if (Build.VERSION.SDK_INT >= 33) ops += "ACCESS_RESTRICTED_SETTINGS"
        for (op in ops) {
            items += op to listOf(
                arrayOf("/system/bin/appops", "set", pkg, op, "allow"),
                arrayOf("/system/bin/cmd", "appops", "set", pkg, op, "allow"),
                arrayOf("/system/bin/cmd", "appops", "set", "--uid", pkg, op, "allow"),
            )
        }

        items += "battery whitelist" to listOf(
            arrayOf("/system/bin/cmd", "deviceidle", "whitelist", "+$pkg"),
            arrayOf("/system/bin/dumpsys", "deviceidle", "whitelist", "+$pkg"),
        )
        items += "standby bucket" to listOf(
            arrayOf("/system/bin/am", "set-standby-bucket", pkg, "active"),
            arrayOf("/system/bin/cmd", "activity", "set-standby-bucket", pkg, "active"),
        )
        items += "not idle" to listOf(
            arrayOf("/system/bin/am", "set-inactive", pkg, "false"),
            arrayOf("/system/bin/cmd", "activity", "set-inactive", pkg, "false"),
        )
        if (Build.VERSION.SDK_INT >= 31) items += "no hibernation" to listOf(
            arrayOf("/system/bin/cmd", "app_hibernation", "set-state", pkg, "false"),
            arrayOf("/system/bin/cmd", "app_hibernation", "set-state", "--global", pkg, "false"),
        )
        if (Build.VERSION.SDK_INT >= 34) items += "unfreeze" to listOf(
            arrayOf("/system/bin/am", "unfreeze", pkg),
        )
        runCatching { Sys.packageUid(pkg, 0) }.getOrNull()?.takeIf { it > 0 }?.let { uid ->
            items += "background data" to listOf(
                arrayOf("/system/bin/cmd", "netpolicy", "add", "restrict-background-whitelist", uid.toString()),
            )
        }

        val failed = mutableListOf<String>()
        for ((label, commands) in items) {
            var applied = false
            for (command in commands) if (runCatching { run(command) }.isSuccess) applied = true
            if (!applied) failed += label
        }
        val summary = "${items.size - failed.size}/${items.size} background privileges applied"
        return when {
            failed.isEmpty() -> "OK: $summary"
            failed.size < items.size -> "OK: $summary; not available here: ${failed.joinToString()}"
            else -> "FAILED: $summary"
        }
    }

    // ---- helpers ------------------------------------------------------------------------------

    private fun exec(vararg command: String) {
        val output = run(command)
        check(!output.contains("unknown command", ignoreCase = true)) { "unknown command" }
    }

    private fun serviceInterface(name: String, stubClass: String): Any {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java).invoke(null, name) as? android.os.IBinder
            ?: throw IllegalStateException("$name service unavailable")
        return Class.forName(stubClass)
            .getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)!!
    }

    private fun chain(steps: List<Pair<String, () -> Unit>>, settleMs: Long, done: () -> Boolean): String {
        if (done()) return "OK: already in the requested state"
        val log = mutableListOf<String>()
        for ((name, step) in steps) {
            try {
                step()
            } catch (e: Throwable) {
                log += "$name: ${(e.cause ?: e).message ?: e.javaClass.simpleName}"
                continue
            }
            val deadline = SystemClock.elapsedRealtime() + settleMs
            while (SystemClock.elapsedRealtime() < deadline) {
                if (done()) return "OK: via $name"
                SystemClock.sleep(200L)
            }
            log += "$name: no effect"
        }
        return if (done()) "OK: state reached" else "FAILED: " + log.joinToString("; ").take(900)
    }
}
