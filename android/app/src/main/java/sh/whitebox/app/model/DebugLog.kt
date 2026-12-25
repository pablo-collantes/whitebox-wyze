// Recent app, WebRTC, hub, playback, cloud and alert events in memory, and
// feedback reports built from them for the relay's feedback inbox (iOS:
// Model/DebugLog.swift). Never holds keys, passwords or media.
package sh.whitebox.app.model

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import sh.whitebox.app.store.PairedCamera
import sh.whitebox.app.webrtc.CameraError
import sh.whitebox.kit.HubAuth
import sh.whitebox.kit.Http

object DebugLog {
    class Entry(val t: Long, val level: String, val category: String, val message: String)

    private const val MAX = 600
    private val entries = ArrayDeque<Entry>()

    fun log(level: String, category: String, message: String) {
        synchronized(entries) {
            entries.addLast(Entry(System.currentTimeMillis(), level, category, message))
            while (entries.size > MAX) entries.removeFirst()
        }
        Log.println(if (level == "E") Log.ERROR else if (level == "W") Log.WARN else Log.INFO, "whitebox", "[$category] $message")
    }

    fun info(category: String, message: String) = log("I", category, message)
    fun warn(category: String, message: String) = log("W", category, message)
    fun error(category: String, message: String) = log("E", category, message)

    fun snapshot(): List<Entry> = synchronized(entries) { entries.toList() }
    val count: Int get() = synchronized(entries) { entries.size }
}

enum class FeedbackCategory(val wire: String, val label: String) {
    BUG("bug", "Bug"),
    PLAYBACK("playback", "Playback"),
    CONNECTIVITY("connectivity", "Connectivity"),
    FEATURE("feature", "Feature Request"),
    OTHER("other", "Other"),
}

object Feedback {
    /** "wifi", "cellular", "ethernet", "other" or "offline". */
    fun networkType(context: Context): String {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return "unknown"
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "offline"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
    }

    private fun appVersion(context: Context): String = runCatching {
        val p = context.packageManager.getPackageInfo(context.packageName, 0)
        "${p.versionName} (${p.longVersionCode})"
    }.getOrDefault("?")

    /** Each camera's connection, playback and storage, and the recent log. */
    fun diagnostics(model: AppModel) = buildJsonObject {
        put("collectedMs", System.currentTimeMillis())
        putJsonArray("cameras") {
            for (paired in model.cameras) {
                val s = model.session(paired.id) ?: continue
                val now = System.currentTimeMillis()
                addJsonObject {
                    put("id", paired.id)
                    put("hubID", paired.camera.hubId)
                    put("name", s.name)
                    put("status", s.status.name.lowercase())
                    put("message", s.message)
                    put("online", s.online)
                    put("mode", s.mode.name.lowercase())
                    put("isCloudPlayback", s.isCloudPlayback)
                    put("controlReady", s.controlReady)
                    put("hasLocalSpans", s.recordings?.spans?.size ?: 0)
                    put("cloudSegmentsCount", s.cloudSegments.size)
                    put("playbackPosMs", s.playback?.position(now))
                    put("playbackSpeed", s.playback?.speed)
                    put("playbackPaused", s.playback?.paused)
                    put("bitrateKbps", s.stats?.kbps)
                    put("fps", s.stats?.fps)
                    put("resolution", s.stats?.let { st -> st.width?.let { w -> st.height?.let { "${w}x$it" } } })
                    val stor = s.storageStats
                    put("localUsedBytes", stor?.localUsedBytes)
                    put("localCapBytes", stor?.localBudgetBytes)
                    put("localFreeBytes", stor?.localFreeBytes)
                    put("localUsingSpool", stor?.localUsingSpool)
                    put("cloudEnabled", s.state?.storage?.cloudEnabled)
                    put("cloudMode", s.state?.storage?.cloudMode?.wire)
                    put("cloudUsedBytes", stor?.cloudUsedBytes)
                    put("cloudQuotaBytes", stor?.cloudQuotaBytes)
                    put("lastNotice", s.notice?.text)
                }
            }
        }
        putJsonArray("logs") {
            for (e in DebugLog.snapshot()) addJsonObject {
                put("t", e.t)
                put("l", e.level)
                put("c", e.category)
                put("m", e.message)
            }
        }
    }

    /** Send a report; its id. Signed for one of this phone's cameras, as the relay requires. */
    suspend fun submit(
        context: Context,
        model: AppModel,
        camera: PairedCamera?,
        category: FeedbackCategory,
        message: String,
        includeDiagnostics: Boolean,
    ): String {
        val keys = model.keys ?: throw CameraError.Camera("This phone's keys aren't ready.")
        val auth = camera ?: model.cameras.firstOrNull() ?: throw CameraError.Camera("Pair a camera before sending feedback.")
        val body = buildJsonObject {
            put("category", category.wire)
            put("message", message.trim())
            put("camera_id", camera?.id)
            put("camera_name", camera?.camera?.name)
            put("app_version", appVersion(context))
            // The relay's field is named for iOS; it is the OS version.
            put("ios_version", "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            put("device_model", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("network_type", networkType(context))
            if (includeDiagnostics) put("diagnostics", diagnostics(model))
        }
        return withContext(Dispatchers.IO) {
            val url = Http.url(auth.server, "api/feedback").addQueryParameter("camera", auth.camera.hubId).build()
            val req = Request.Builder().url(url)
                .header("Authorization", HubAuth.header(keys, auth.camera.hubId, HubAuth.Purpose.CLOUD))
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            Http.client.newCall(req).execute().use { r ->
                val text = r.body?.string().orEmpty()
                if (!r.isSuccessful) throw CameraError.Camera("Couldn't send feedback (${r.code}).")
                Json.parseToJsonElement(text).jsonObject["id"]?.jsonPrimitive?.content ?: ""
            }
        }
    }
}

