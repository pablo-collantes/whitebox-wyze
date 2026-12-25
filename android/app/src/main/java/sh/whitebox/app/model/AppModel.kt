// App-wide state: this phone's keys, its paired cameras, their sessions, and
// the screen stack. One per process (WhiteboxApp), shared by the activity and
// the alert service, because a device has one hub socket per camera: a second
// socket for the same device replaces the first.
package sh.whitebox.app.model

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import sh.whitebox.app.alerts.Alerts
import sh.whitebox.app.store.CameraStore
import sh.whitebox.app.store.IdentityStore
import sh.whitebox.app.store.PairedCamera
import sh.whitebox.app.store.SecureFiles
import sh.whitebox.kit.DeviceInfo
import sh.whitebox.kit.DeviceKeys
import sh.whitebox.kit.WhiteboxLink
import sh.whitebox.kit.b64u

class AppModel(private val context: Context, val prefs: SharedPreferences, files: SecureFiles, val alerts: Alerts) {
    var keys: DeviceKeys? = null
        private set
    var keyError by mutableStateOf<String?>(null)
        private set

    /** Where this phone's keys live, for Settings. */
    var keysDescription = ""
        private set
    var cameras by mutableStateOf<List<PairedCamera>>(emptyList())
        private set
    var sessions by mutableStateOf<Map<String, CameraSession>>(emptyMap())
        private set

    /** A join link to act on (scanned, pasted or opened). */
    var pendingLink by mutableStateOf<WhiteboxLink?>(null)

    /** The camera whose screen is showing (navigation); empty: the camera list. */
    var path by mutableStateOf<List<String>>(emptyList())
    var removedNotice by mutableStateOf<String?>(null)

    var deviceName by mutableStateOf(prefs.getString(Prefs.DEVICE_NAME, null) ?: defaultName(context))
        private set

    /** The app is on screen. */
    var foreground = false
        private set

    private val store = CameraStore(files)

    init {
        try {
            val loaded = IdentityStore.loadOrCreate(files)
            keys = loaded.keys
            keysDescription = loaded.description
        } catch (e: Exception) {
            keyError = e.message ?: e.toString()
        }
        cameras = store.load()
        rebuildSessions()
        alerts.updateTargets(cameras)
        alerts.onSettingsChanged = { sessions.values.forEach { it.sendNotify() } }
        // One camera: open straight into its live view.
        if (cameras.size == 1) path = listOf(cameras[0].id)
        startNetworkMonitor()
    }

    private var network: Network? = null
    private var networkLost = false

    /** Wi-Fi to mobile data (or back), or online again after none: hub
     *  sockets on the old network reconnect now instead of after a 45 s
     *  silence or a backoff. Alerts keep hubs in the background too. */
    private fun startNetworkMonitor() {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        val main = Handler(Looper.getMainLooper())
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) {
                main.post {
                    val changed = (network != null && network != n) || networkLost
                    network = n
                    networkLost = false
                    if (changed) {
                        DebugLog.info("app", "Network changed")
                        sessions.values.forEach { it.networkChanged() }
                    }
                }
            }

            override fun onLost(n: Network) {
                main.post { if (network == n) networkLost = true }
            }
        })
    }

    fun updateDeviceName(name: String) {
        deviceName = name
        prefs.edit().putString(Prefs.DEVICE_NAME, name).apply()
    }

    /** The device as cameras see it. */
    val deviceInfo: DeviceInfo?
        get() {
            val k = keys ?: return null
            val name = deviceName.trim().ifEmpty { defaultName(context) }.take(64)
            return DeviceInfo(k.id, name, MODEL, k.sigPub.b64u(), k.kemPub.b64u())
        }

    fun session(id: String): CameraSession? = sessions[id]

    private fun rebuildSessions() {
        val k = keys ?: return
        val next = HashMap<String, CameraSession>()
        for (c in cameras) {
            val existing = sessions[c.id]
            if (existing != null && existing.paired == c) {
                next[c.id] = existing
                continue
            }
            val s = runCatching { CameraSession(c, k, context) }.getOrNull() ?: continue
            s.onRevoked = { forget(c.id, removed = true) }
            s.onChanged = { changed(it) }
            s.notifySettings = { alerts.settings(c.id) }
            s.onAlert = { alerts.onCameraMessage(s, it) }
            next[c.id] = s
        }
        for ((id, s) in sessions) if (next[id] !== s) s.close()
        sessions = next
        if (keepConnected) next.values.forEach { it.activate() }
    }

    fun add(camera: PairedCamera) {
        cameras = cameras.filter { it.id != camera.id } + camera
        store.save(cameras)
        rebuildSessions()
        alerts.updateTargets(cameras)
        sessions[camera.id]?.activate()
        path = listOf(camera.id)
    }

    /** The camera's name or cloud storage server changed: keep it. The
     *  session has it already, so it stays connected (`rebuildSessions`
     *  compares the whole camera). */
    private fun changed(p: PairedCamera) {
        val i = cameras.indexOfFirst { it.id == p.id }
        if (i < 0 || cameras[i] == p) return
        cameras = cameras.toMutableList().also { it[i] = p }
        store.save(cameras)
    }

    /** Cameras being removed from here: their "you were removed" is expected. */
    private val leaving = HashSet<String>()

    /** Remove a camera: take this phone off it (the camera stops trusting
     *  it), then forget it here. Throws if the camera couldn't be told (it is
     *  offline, or refused); `forget` then removes it from this phone only. */
    suspend fun remove(id: String) {
        leaving += id
        try {
            try {
                sessions[id]?.leave()
            } catch (e: Exception) {
                // The camera's "removed" can beat its reply and close the stream.
                if (cameras.any { it.id == id }) throw e
            }
            forget(id)
        } finally {
            leaving -= id
        }
    }

    /** Forget a camera on this phone (after it removed us, or by choice). */
    fun forget(id: String, removed: Boolean = false) {
        // Already gone (e.g. its "you were removed" after we removed it).
        val name = cameras.firstOrNull { it.id == id }?.camera?.name ?: return
        cameras = cameras.filter { it.id != id }
        store.save(cameras)
        path = path.filter { it != id }
        rebuildSessions()
        alerts.updateTargets(cameras)
        if (removed && id !in leaving) removedNotice = "This phone was removed from $name."
    }

    fun open(link: String) {
        WhiteboxLink.parse(link)?.let { pendingLink = it }
    }

    /** Hubs stay connected while the app is on screen, or while motion alerts are on. */
    private val keepConnected: Boolean get() = foreground || alerts.enabled

    /** The app came to the foreground or left it. */
    fun onForeground(on: Boolean) {
        foreground = on
        for (s in sessions.values) {
            when {
                on -> s.setForeground(true)
                alerts.enabled -> s.setForeground(false)
                else -> s.deactivate()
            }
        }
        if (on) alerts.becameActive()
    }

    /** Motion alerts turned on or off (the service calls this too). */
    fun alertsChanged() {
        for (s in sessions.values) {
            if (keepConnected) s.activate() else s.deactivate()
        }
    }

    companion object {
        val MODEL: String = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}".take(64)

        fun defaultName(context: Context): String =
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: Build.MODEL
    }
}

/** Keys of this phone's own preferences (SharedPreferences "whitebox"). */
object Prefs {
    const val FILE = "whitebox"
    const val DEVICE_NAME = "deviceName"
    const val APP_LOCK = "appLock"

    /** Draw boxes around motion in the live picture. */
    const val MOTION_TAGGING = "motionTagging"
}
