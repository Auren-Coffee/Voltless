package com.voltless.priv.server

import android.content.Context
import android.os.Binder
import android.os.Parcel
import java.io.ByteArrayOutputStream
import android.os.Handler
import android.os.HandlerThread
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import com.voltless.priv.IPrivService
import com.voltless.priv.PrivPolicy

/**
 * Runs inside our own privileged server process (PrivServerMain), as shell UID 2000 or root,
 * never inside the normal app process. The hotspot start/stop logic below is carried over
 * unchanged from the previous Shizuku-based ShellUserService (ITetheringConnector ->
 * TetheringManager -> IWifiManager.stopSoftAp -> cmd wifi stop-softap), and always verifies the
 * real SoftAP state before reporting success.
 *
 * Callers: either Voltless itself (first-party, via the handed-off binder) or, for a granted
 * third-party app, Voltless's RestrictedPrivService wrapper running in Voltless's own process —
 * so Binder.getCallingUid() here is always Voltless's uid, not the third-party app's. Voltless is
 * responsible for every access decision before it forwards a call here; this class only enforces
 * the narrow command/service allow-lists so a compromised or buggy app-process wrapper still
 * cannot run arbitrary commands or reach arbitrary system services.
 */
class PrivServiceImpl(
    private val runningAsUid: Int,
    applicationId: String,
) : IPrivService.Stub() {

    private val ops = ServerOps(applicationId, runningAsUid, ::shellContext) { runCommand(*it) }

    override fun setBluetooth(enabled: Boolean): String =
        runCatching { ops.setBluetooth(enabled) }.getOrElse { "FAILED: ${controlError(it)}" }

    override fun setWifi(enabled: Boolean): String =
        runCatching { ops.setWifi(enabled) }.getOrElse { "FAILED: ${controlError(it)}" }

    override fun ensureBackgroundPrivileges(): String =
        runCatching { ops.ensureBackgroundPrivileges() }.getOrElse { "FAILED: ${controlError(it)}" }

    private val lastErrors = ThreadLocal<String?>()

    /** Set by PrivServerMain once the Shizuku protocol layer is up. */
    @Volatile var shizuku: com.voltless.priv.shizuku.ShizukuServer? = null

    override fun shizukuPendingInfo(nonce: String): String = shizuku?.pendingInfo(nonce) ?: ""

    override fun shizukuResolve(nonce: String, allowed: Boolean, onetime: Boolean) { shizuku?.resolve(nonce, allowed, onetime) }

    override fun shizukuListClients(): String = shizuku?.listClients() ?: "[]"

    override fun shizukuSetAllowed(uid: Int, allowed: Boolean) { shizuku?.setAllowed(uid, allowed) }

    override fun shizukuForget(uid: Int) { shizuku?.forget(uid) }

    override fun shizukuResendBinders() { shizuku?.resendBinders() }

    override fun getClipboardText(): String = readClipboardText()

    override fun setClipboardText(text: String): String = writeClipboardText(text)

    override fun getVersion(): String = PrivPolicy.SERVER_VERSION

    override fun getUid(): Int = runningAsUid

    override fun getLastError(): String = lastErrors.get() ?: ""

    override fun setHotspot(enabled: Boolean): String = setHotspotInternal(enabled)

    override fun getHotspotState(): Int = readHotspotState()

    override fun exec(command: String): String {
        if (command !in PrivPolicy.EXEC_ALLOWLIST) return "FAILED: command not allowed"
        return try { "OK: " + runCommand(*(listOf("/system/bin/svc") + command.split(" ").drop(1)).toTypedArray()).trim() } catch (e: Throwable) { "FAILED: ${e.message}" }
    }

    /**
     * See IPrivService.transactRemote. Parcel.marshall()/unmarshall() round-trips plain value
     * data correctly across this in-process call, but cannot carry a live Binder embedded inside
     * [data] — that needs a named AIDL method instead, not this generic path.
     */
    override fun transactRemote(serviceName: String, code: Int, data: ByteArray, flags: Int): ByteArray? {
        lastErrors.set(null)
        if (serviceName !in PrivPolicy.SERVICE_ALLOWLIST) {
            lastErrors.set("service '$serviceName' is not on the allow-list")
            return null
        }
        val binder = try {
            Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, serviceName) as? android.os.IBinder
        } catch (e: Throwable) {
            lastErrors.set("ServiceManager.getService failed: ${e.message}")
            return null
        } ?: run { lastErrors.set("service '$serviceName' is not running"); return null }

        val inParcel = Parcel.obtain()
        val outParcel = Parcel.obtain()
        return try {
            inParcel.unmarshall(data, 0, data.size)
            inParcel.setDataPosition(0)
            val ok = binder.transact(code, inParcel, outParcel, flags)
            if (!ok) { lastErrors.set("transact() returned false"); return null }
            outParcel.setDataPosition(0)
            outParcel.marshall()
        } catch (e: Throwable) {
            lastErrors.set("${e.javaClass.simpleName}: ${e.message}")
            null
        } finally {
            inParcel.recycle()
            outParcel.recycle()
        }
    }

    /**
     * Reads the SoftAP configuration the system will use, so SSID/passphrase are never hard-coded. Routes, in order:
     * the Wi-Fi binder, the framework WifiManager, then (root only) the Wi-Fi module's own config store on disk.
     */
    override fun getHotspotConfig(): String {
        val failures = mutableListOf<String>()
        val readers = listOf<Pair<String, () -> Any>>(
            "IWifiManager" to { getSystemService("wifi", "android.net.wifi.IWifiManager\$Stub") },
            "WifiManager" to { shellContext().getSystemService(Context.WIFI_SERVICE)!! },
        )
        for ((source, target) in readers) {
            for (name in arrayOf("getSoftApConfiguration", "getWifiApConfiguration")) {
                try {
                    val owner = target()
                    val m = owner.javaClass.methods.firstOrNull { it.name == name && it.parameterTypes.isEmpty() } ?: continue
                    m.isAccessible = true
                    val config = m.invoke(owner) ?: continue
                    softApJson(config)?.let { return it }
                    failures += "$source.$name: no SSID"
                } catch (t: Throwable) {
                    failures += "$source.$name: ${controlError(t)}"
                }
            }
        }
        if (runningAsUid == 0) softApJsonFromDisk()?.let { return it }
        return "FAILED: no readable SoftAP configuration (${failures.joinToString("; ").take(600)})"
    }

    private fun softApJson(config: Any): String? {
        fun str(method: String, field: String): String? =
            runCatching { config.javaClass.getMethod(method).invoke(config) as? String }.getOrNull()
                ?: runCatching { config.javaClass.getField(field).get(config) as? String }.getOrNull()
        val ssid = (str("getSsid", "SSID")
            ?: runCatching { config.javaClass.getMethod("getWifiSsid").invoke(config)?.toString() }.getOrNull())
            ?.trim('"')
        if (ssid.isNullOrBlank()) return null
        val pass = str("getPassphrase", "preSharedKey")?.trim('"') ?: ""
        val sec = runCatching { config.javaClass.getMethod("getSecurityType").invoke(config) as Int }.getOrNull() ?: -1
        return org.json.JSONObject().put("ssid", ssid).put("password", pass).put("security", sec).toString()
    }

    private fun softApJsonFromDisk(): String? {
        for (path in arrayOf(
            "/data/misc/apexdata/com.android.wifi/WifiConfigStoreSoftAp.xml",
            "/data/misc/wifi/WifiConfigStoreSoftAp.xml",
        )) {
            val xml = runCatching { java.io.File(path).readText() }.getOrNull() ?: continue
            fun value(name: String): String? =
                Regex("<string name=\"$name\">(.*?)</string>").find(xml)?.groupValues?.get(1)
                    ?.replace("&quot;", "\"")?.replace("&apos;", "'")
                    ?.replace("&lt;", "<")?.replace("&gt;", ">")?.replace("&amp;", "&")
                    ?.trim('"')
            val ssid = value("WifiSsid") ?: value("SSID") ?: continue
            return org.json.JSONObject().put("ssid", ssid).put("password", value("Passphrase") ?: "")
                .put("security", -1).toString()
        }
        return null
    }

    /**
     * Hotspot control follows the proven multi-path implementation supplied with
     * NetworkUserService.java:
     *  1. ITetheringConnector Binder API
     *  2. TetheringManager framework API
     *  3. IWifiManager.stopSoftAp()
     *  4. cmd wifi stop-softap
     *
     * A request is never reported as successful until the Wi-Fi service reports
     * AP_STATE_DISABLED. This is particularly important for OFF requests.
     */
    private fun setHotspotInternal(enabled: Boolean): String {
        val thread = HandlerThread("Voltless-Hotspot").apply { start() }
        val finished = CountDownLatch(1)
        val result = arrayOf<String?>(null)

        try {
            Handler(thread.looper).post {
                result[0] = try {
                    controlHotspot(enabled)
                } catch (error: Throwable) {
                    val cause = error.cause ?: error
                    "FAILED: Hotspot ${cause.javaClass.simpleName}: ${cause.message ?: "unknown error"}"
                } finally {
                    finished.countDown()
                }
            }
            if (!finished.await(110, TimeUnit.SECONDS)) {
                return "FAILED: Hotspot control timed out; final state was not verified."
            }
            return result[0] ?: "FAILED: Hotspot control returned no result."
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return "FAILED: Hotspot control was interrupted."
        } finally {
            thread.quitSafely()
        }
    }

    /**
     * Tries each route until the Wi-Fi service itself reports the requested AP state. A route that throws is skipped
     * at once; one that is accepted gets a few seconds to take effect before the next is tried.
     */
    private fun controlHotspot(enabled: Boolean): String {
        val target = if (enabled) 1 else 0
        val word = if (enabled) "enabled" else "disabled"
        if (readHotspotState() == target) return "OK: Hotspot already $word."
        val attempts = mutableListOf<String>()
        var callbackError: Int? = null

        val routes = mutableListOf<Pair<String, () -> Unit>>()
        if (enabled) {
            routes += "tethering connector (no entitlement UI)" to { callbackError = requestHotspotConnector(true, true) }
            routes += "tethering connector" to { callbackError = requestHotspotConnector(true, false) }
            routes += "TetheringManager (no entitlement UI)" to { requestHotspotManager(true, true) }
            routes += "TetheringManager" to { requestHotspotManager(true, false) }
            routes += "IConnectivityManager" to { requestLegacyTethering(true) }
            routes += "IWifiManager soft AP" to { requestWifiSoftAp() }
            routes += "cmd wifi start-softap" to { requestShellSoftAp() }
        } else {
            routes += "tethering connector" to { callbackError = requestHotspotConnector(false, false) }
            routes += "TetheringManager" to { requestHotspotManager(false, false) }
            routes += "IConnectivityManager" to { requestLegacyTethering(false) }
            routes += "IWifiManager.stopSoftAp" to {
                val wifi = getSystemService("wifi", "android.net.wifi.IWifiManager\$Stub")
                check(wifi.javaClass.getMethod("stopSoftAp").invoke(wifi) != false) { "rejected" }
            }
            routes += "WifiManager.stopSoftAp" to {
                val wifi = shellContext().getSystemService(Context.WIFI_SERVICE)!!
                check(wifi.javaClass.getMethod("stopSoftAp").invoke(wifi) != false) { "rejected" }
            }
            routes += "cmd wifi stop-softap" to {
                val output = runCommand("/system/bin/cmd", "wifi", "stop-softap")
                check(!output.contains("unknown command", ignoreCase = true)) { "unknown command" }
            }
        }

        // Keep the whole chain short enough that the waiting laptop does not give up first.
        val deadline = android.os.SystemClock.elapsedRealtime() + 45_000L
        for ((name, request) in routes) {
            if (android.os.SystemClock.elapsedRealtime() > deadline) {
                attempts += "time budget used up before $name"
                break
            }
            try {
                request()
                attempts += "$name requested"
            } catch (error: Throwable) {
                attempts += "$name: ${controlError(error)}"
                continue
            }
            if (waitForHotspotState(target, if (enabled) 8_000L else 4_000L)) {
                return "OK: Hotspot $word via $name, state verified."
            }
        }

        if (waitForHotspotState(target, 6_000L)) return "OK: Hotspot $word, state verified."

        val stateText = when (readHotspotState()) {
            0 -> "OFF"
            1 -> "ON"
            else -> "unknown"
        }
        val codeText = callbackError?.let { " tethering result code=$it." } ?: ""
        return "FAILED: Hotspot did not reach ${if (enabled) "ON" else "OFF"}; current state=$stateText.$codeText Attempts: ${attempts.joinToString("; ")}"
    }

    /** Android 10 has no tethering module; tethering lives in ConnectivityService there. */
    private fun requestLegacyTethering(enabled: Boolean) {
        val connectivity = getSystemService("connectivity", "android.net.IConnectivityManager\$Stub")
        with(com.voltless.priv.shizuku.Sys) {
            if (enabled) {
                connectivity.rcall("startTethering", 0, android.os.ResultReceiver(null), false, "com.android.shell")
            } else {
                connectivity.rcall("stopTethering", 0, "com.android.shell")
            }
        }
    }

    private fun requestWifiSoftAp() {
        val wifi = getSystemService("wifi", "android.net.wifi.IWifiManager\$Stub")
        var last: Throwable = NoSuchMethodException("no soft AP start method")
        for (method in arrayOf("startTetheredHotspot", "startSoftAp")) {
            // A null configuration means "use the one saved on the phone".
            for (args in arrayOf(arrayOf<Any?>(null, "com.android.shell"), arrayOf<Any?>(null))) {
                try {
                    val accepted = with(com.voltless.priv.shizuku.Sys) { wifi.rcall(method, *args) }
                    check(accepted != false) { "rejected" }
                    return
                } catch (t: Throwable) {
                    last = t
                }
            }
        }
        throw last
    }

    /** Last resort: restart the saved network through the shell command, using its real name and passphrase. */
    private fun requestShellSoftAp() {
        val raw = getHotspotConfig()
        check(!raw.startsWith("FAILED")) { "saved hotspot configuration unreadable" }
        val config = org.json.JSONObject(raw)
        val ssid = config.getString("ssid")
        val pass = config.optString("password", "")
        val command = if (pass.isEmpty()) arrayOf("/system/bin/cmd", "wifi", "start-softap", ssid, "open")
        else arrayOf("/system/bin/cmd", "wifi", "start-softap", ssid, "wpa2", pass)
        val output = runCommand(*command)
        check(!output.contains("unknown command", ignoreCase = true)) { "unknown command" }
    }

    private fun requestHotspotConnector(enabled: Boolean, skipEntitlement: Boolean): Int? {
        val tethering = getSystemService("tethering", "android.net.ITetheringConnector\$Stub")
        val listenerClass = Class.forName("android.net.IIntResultListener")
        val result = java.util.concurrent.atomic.AtomicInteger(Int.MIN_VALUE)
        val listener = object : android.os.Binder() {
            override fun onTransact(code: Int, data: android.os.Parcel, reply: android.os.Parcel?, flags: Int): Boolean {
                if (code == 1598968902) {
                    reply?.writeString("android.net.IIntResultListener")
                    return true
                }
                if (code == 1) {
                    data.enforceInterface("android.net.IIntResultListener")
                    result.set(data.readInt())
                    return true
                }
                return super.onTransact(code, data, reply, flags)
            }
        }
        listener.attachInterface(null, "android.net.IIntResultListener")
        val asInterface = Class.forName("android.net.IIntResultListener\$Stub")
            .getMethod("asInterface", android.os.IBinder::class.java)
            .invoke(null, listener)

        val request = if (enabled) buildHotspotRequestParcel(skipEntitlement) else null
        val methodName = if (enabled) "startTethering" else "stopTethering"
        val requestType = if (enabled) Class.forName("android.net.TetheringRequestParcel")
            else Int::class.javaPrimitiveType!!
        val requestValue: Any = if (enabled) request!! else 0
        try {
            invokeExact(
                tethering, methodName,
                arrayOf<Class<*>>(requestType, String::class.java, String::class.java, listenerClass),
                requestValue, "com.android.shell", null, asInterface
            )
        } catch (_: NoSuchMethodException) {
            invokeExact(
                tethering, methodName,
                arrayOf<Class<*>>(requestType, String::class.java, listenerClass),
                requestValue, "com.android.shell", asInterface
            )
        }
        // The callback may arrive asynchronously. Its code is diagnostic only;
        // final success is determined by reading the actual AP state.
        return result.get().takeIf { it != Int.MIN_VALUE }
    }

    private fun buildTetheringRequest(type: Int, skipEntitlement: Boolean): Any {
        val builderClass = Class.forName("android.net.TetheringManager\$TetheringRequest\$Builder")
        val builder = builderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(type)
        if (skipEntitlement) {
            // Stops a carrier provisioning screen from blocking a background start.
            val bool = Boolean::class.javaPrimitiveType!!
            builderClass.getMethod("setExemptFromEntitlementCheck", bool).invoke(builder, true)
            builderClass.getMethod("setShouldShowEntitlementUi", bool).invoke(builder, false)
        }
        return builderClass.getMethod("build").invoke(builder)!!
    }

    private fun buildHotspotRequestParcel(skipEntitlement: Boolean): Any {
        val request = buildTetheringRequest(0, skipEntitlement)
        return request.javaClass.getMethod("getParcel").invoke(request)!!
    }

    private fun requestHotspotManager(enabled: Boolean, skipEntitlement: Boolean) {
        val context = shellContext()
        val manager = context.getSystemService("tethering")
            ?: throw IllegalStateException("TetheringManager unavailable")
        val managerClass = Class.forName("android.net.TetheringManager")
        val wifiType = managerClass.getField("TETHERING_WIFI").getInt(null)
        if (!enabled) {
            managerClass.getMethod("stopTethering", Int::class.javaPrimitiveType)
                .invoke(manager, wifiType)
            return
        }

        val callbackClass = Class.forName("android.net.TetheringManager\$StartTetheringCallback")
        val callbackResult = CountDownLatch(1)
        val callbackMessage = arrayOf<String?>(null)
        val callback = Proxy.newProxyInstance(
            callbackClass.classLoader,
            arrayOf(callbackClass),
            InvocationHandler { proxy, method, args ->
                when (method.name) {
                    "onTetheringStarted" -> {
                        callbackMessage[0] = "started"
                        callbackResult.countDown()
                    }
                    "onTetheringFailed" -> {
                        callbackMessage[0] = "failed: ${args?.firstOrNull()}"
                        callbackResult.countDown()
                    }
                    "toString" -> "VoltlessTetheringCallback"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                }
                null
            }
        )
        val request = buildTetheringRequest(wifiType, skipEntitlement)
        val executor = Executor { command -> command.run() }
        managerClass.getMethod(
            "startTethering", request.javaClass, Executor::class.java, callbackClass
        ).invoke(manager, request, executor, callback)
        callbackResult.await(15, TimeUnit.SECONDS)
        if (callbackMessage[0]?.startsWith("failed") == true) {
            throw IllegalStateException("TetheringManager ${callbackMessage[0]}")
        }
    }

    private fun waitForHotspotState(expected: Int, timeoutMillis: Long): Boolean {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMillis
        do {
            if (readHotspotState() == expected) return true
            android.os.SystemClock.sleep(200L)
        } while (android.os.SystemClock.elapsedRealtime() < deadline)
        return readHotspotState() == expected
    }

    /** Returns 0=disabled, 1=enabled, -1=unavailable/transitional. */
    private fun readHotspotState(): Int {
        return try {
            val wifi = getSystemService("wifi", "android.net.wifi.IWifiManager\$Stub")
            val state = wifi.javaClass.getMethod("getWifiApEnabledState").invoke(wifi) as Int
            when (state) {
                11 -> 0 // WIFI_AP_STATE_DISABLED
                13 -> 1 // WIFI_AP_STATE_ENABLED
                else -> -1
            }
        } catch (_: Throwable) {
            try {
                val wifi = shellContext().getSystemService("wifi")
                    ?: return -1
                val state = wifi.javaClass.getMethod("getWifiApState").invoke(wifi) as Int
                when (state) {
                    11 -> 0
                    13 -> 1
                    else -> -1
                }
            } catch (_: Throwable) {
                -1
            }
        }
    }

    // ---- Clipboard --------------------------------------------------------------------------
    //
    // IClipboard's AIDL shape has changed across releases (an attributionTag parameter was added
    // around API 30, and some trees carry a trailing deviceId int) and we have no build-time
    // dependency on the framework's hidden AIDL to compile against directly, so every call below
    // is tried against a short list of plausible signatures via reflection and the first one that
    // doesn't throw wins. This mirrors getHotspotConfig()'s multi-signature probing above.

    private fun clipboardService(): Any {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java).invoke(null, "clipboard") as? android.os.IBinder
            ?: throw IllegalStateException("clipboard service unavailable")
        return Class.forName("android.content.IClipboard\$Stub")
            .getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
    }

    /** Tries [method] with each of [argVariants] in turn; returns the first non-exceptional result (which may itself
     * be null, e.g. an empty clipboard, or a void method's always-null result). Throws the last variant's exception
     * if every variant threw -- callers turn that into "FAILED: ...". */
    private fun tryVariants(target: Any, method: String, argVariants: List<List<Any?>>): Any? {
        var lastError: Throwable? = null
        for (args in argVariants) {
            val candidates = target.javaClass.methods.filter { it.name == method && it.parameterTypes.size == args.size }
            for (m in candidates) {
                try {
                    m.isAccessible = true
                    return m.invoke(target, *args.toTypedArray())
                } catch (e: Throwable) { lastError = e }
            }
        }
        throw lastError ?: NoSuchMethodException("no $method(${argVariants.firstOrNull()?.size ?: 0} args) overload matched")
    }

    /**
     * The clipboard service rejects a package name that does not belong to the calling uid. A shell server is
     * "com.android.shell" (what scrcpy uses); "android" is only valid for system/root, so both are tried in the
     * order that suits our uid. Signatures vary by release: attribution tag (13+) and device id (14+).
     */
    private fun clipboardArgs(vararg leading: Any?): List<List<Any?>> {
        val packages = if (runningAsUid == 0) listOf("android", "com.android.shell")
        else listOf("com.android.shell", "android")
        return packages.flatMap { pkg ->
            listOf(
                listOf(*leading, pkg, null, 0, 0),
                listOf(*leading, pkg, null, 0),
                listOf(*leading, pkg, 0, 0),
                listOf(*leading, pkg, 0),
                listOf(*leading, pkg),
            )
        }
    }

    private fun readClipboardText(): String {
        return try {
            val svc = clipboardService()
            val clip = tryVariants(svc, "getPrimaryClip", clipboardArgs()) ?: return ""
            val itemCount = clip.javaClass.getMethod("getItemCount").invoke(clip) as Int
            if (itemCount == 0) return ""
            val item = clip.javaClass.getMethod("getItemAt", Int::class.javaPrimitiveType).invoke(clip, 0)
            val text = item.javaClass.getMethod("getText").invoke(item) as? CharSequence
            if (text.isNullOrEmpty()) return ""
            val description = runCatching { clip.javaClass.getMethod("getDescription").invoke(clip) }.getOrNull()
            // Never hand out a clip the source app marked as sensitive (passwords, one-time codes).
            val sensitive = runCatching {
                val extras = description!!.javaClass.getMethod("getExtras").invoke(description) as android.os.PersistableBundle
                extras.getBoolean("android.content.extra.IS_SENSITIVE", false)
            }.getOrDefault(false)
            if (sensitive) return ""
            val timestamp = runCatching {
                description!!.javaClass.getMethod("getTimestamp").invoke(description) as Long
            }.getOrDefault(0L)
            org.json.JSONObject().put("text", text.toString()).put("timestamp", timestamp).toString()
        } catch (e: Throwable) {
            "FAILED: ${controlError(e)}"
        }
    }

    private fun writeClipboardText(text: String): String {
        return try {
            val svc = clipboardService()
            val clipData = Class.forName("android.content.ClipData")
                .getMethod("newPlainText", CharSequence::class.java, CharSequence::class.java)
                .invoke(null, "Voltless", text)
            tryVariants(svc, "setPrimaryClip", clipboardArgs(clipData))
            "OK"
        } catch (e: Throwable) {
            "FAILED: ${controlError(e)}"
        }
    }

    private fun getSystemService(name: String, stubClass: String): Any {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java).invoke(null, name) as? android.os.IBinder
            ?: throw IllegalStateException("$name service unavailable")
        return Class.forName(stubClass)
            .getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
    }

    private fun invokeExact(target: Any, name: String, types: Array<Class<*>>, vararg args: Any?): Any? {
        val method = target.javaClass.getMethod(name, *types)
        method.isAccessible = true
        return method.invoke(target, *args)
    }

    private fun shellContext(): Context {
        val activityThread = Class.forName("android.app.ActivityThread")
        val current = runCatching {
            activityThread.getMethod("currentActivityThread").invoke(null)
        }.getOrNull() ?: activityThread.getMethod("systemMain").invoke(null)
        val systemContext = activityThread.getMethod("getSystemContext").invoke(current) as Context
        return systemContext.createPackageContext("com.android.shell", 0)
    }

    private fun runCommand(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val output = ByteArrayOutputStream()
        val reader = Thread({
            process.inputStream.use { input ->
                val buffer = ByteArray(1024)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    val accepted = minOf(count, 4096 - total)
                    if (accepted > 0) {
                        output.write(buffer, 0, accepted)
                        total += accepted
                    }
                }
            }
        }, "Voltless-command-output").apply { isDaemon = true; start() }

        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(500L)
            throw IllegalStateException("command timed out")
        }
        reader.join(500L)
        val detail = output.toString(Charsets.UTF_8.name()).trim()
        if (process.exitValue() != 0) {
            throw IllegalStateException(detail.ifBlank { "exit ${process.exitValue()}" })
        }
        return detail
    }

    private fun controlError(error: Throwable): String {
        var cause = error
        while (cause is java.lang.reflect.InvocationTargetException && cause.cause != null) {
            cause = cause.cause!!
        }
        return if (cause is SecurityException) "permission denied" else
            "${cause.javaClass.simpleName}: ${cause.message ?: "no detail"}"
    }
}
