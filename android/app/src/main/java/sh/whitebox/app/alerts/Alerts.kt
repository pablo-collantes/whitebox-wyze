// Motion alerts on Android.
//
// The iOS app gets alerts through Apple push: the camera seals a note for
// APNs and the relay forwards it. Android has no APNs and this app uses no
// Firebase, so alerts come from the app's own connection instead: while
// alerts are on, a foreground service (AlertService) keeps each camera's hub
// socket open, and the camera already sends every paired device a sealed
// `event` when motion starts (crates/whiteboxd signaling.rs). The phone opens
// it and posts the notification itself at once. The relay still sees only
// sealed boxes, and no third party is involved at all.
//
// The picture: this phone tells the camera it has no push service (`direct`
// in its settings), so the camera also sends it the note an iPhone's push
// would carry, as a sealed `alert`, once it has taken the picture. Its key
// opens the picture the relay keeps; the notification is then filled in with
// it, quietly. A camera without `direct` support never sends one: no picture.
//
// Android requires a foreground service to post a notification of its own.
// This one is silent and minimised, can be swiped away (Android 13+), and its
// "Hide" button opens the channel's settings to turn it off for good. The
// service keeps running either way.
//
// Object filters (alert only for a person, a pet or a vehicle): the camera
// applies them, as it does for an iPhone, and its `alert` comes as soon as it
// recognises one. A camera that has never sent this phone an `alert` (older
// whiteboxd) gets the filter applied here instead, to what it says it saw
// when the motion ends.
//
// What iOS has that this doesn't: "quiet at home" (a geofence reporting
// presence).
package sh.whitebox.app.alerts

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import sh.whitebox.app.MainActivity
import sh.whitebox.app.R
import sh.whitebox.app.model.CameraSession
import sh.whitebox.app.store.PairedCamera
import sh.whitebox.app.store.PushKeys
import sh.whitebox.kit.AlertImage
import sh.whitebox.kit.CameraEvent
import sh.whitebox.kit.DetectClass
import sh.whitebox.kit.NotifyMode
import sh.whitebox.kit.NotifySettings
import sh.whitebox.kit.PushEnv
import sh.whitebox.kit.PushNote
import sh.whitebox.kit.SealedMsg
import sh.whitebox.kit.Trust
import sh.whitebox.kit.b64u

class Alerts(private val context: Context, private val prefs: SharedPreferences, private val pushKeys: PushKeys) {
    /** The user turned motion alerts on (the service runs while this is true). */
    var enabled by mutableStateOf(prefs.getBoolean(KEY_ENABLED, false))
        private set

    /** Notifications are allowed (Android 13+ asks). */
    var permission by mutableStateOf(hasPermission(context))
        private set

    /** The alert connection's own notification would show (its channel is on). */
    var connectionShown by mutableStateOf(Notifications.connectionShown(context))
        private set
    var modes by mutableStateOf(loadModes())
        private set

    /** Per camera: only alert when one of these is seen (none: any motion). */
    var classes by mutableStateOf(loadClasses())
        private set

    private var imagesOn by mutableStateOf(prefs.getBoolean(KEY_IMAGES, true))

    /** Alerts carry a picture of what moved (fetched, sealed, from the relay). */
    var images: Boolean
        get() = imagesOn
        set(on) {
            imagesOn = on
            prefs.edit().putBoolean(KEY_IMAGES, on).apply()
            onSettingsChanged?.invoke()
        }

    /** The camera whose live view is on screen (its alerts aren't posted). */
    var watching: String? = null

    /** Settings changed: re-send them to every connected camera. */
    var onSettingsChanged: (() -> Unit)? = null

    /** Alerts turned on or off: the model connects or drops the hubs. */
    var onEnabledChanged: (() -> Unit)? = null

    private val lastAlert = HashMap<String, Long>()

    /** Per camera, when the motion its notification is about started (camera clock). */
    private val shown = HashMap<String, Long>()

    /** Cameras that send this phone `alert`s, so they apply its filter themselves. */
    private var direct = prefs.getStringSet(KEY_DIRECT, null).orEmpty()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun refreshPermission() {
        permission = hasPermission(context)
        connectionShown = Notifications.connectionShown(context)
    }

    fun enable(on: Boolean) {
        enabled = on
        prefs.edit().putBoolean(KEY_ENABLED, on).apply()
        if (on) {
            AlertService.start(context)
            AlertCheck.schedule(context)
        } else {
            AlertService.stop(context)
            AlertCheck.cancel(context)
        }
        onEnabledChanged?.invoke()
        onSettingsChanged?.invoke()
    }

    /** Android offers Always and Off: "away" modes need presence, which this
     *  app doesn't report yet. */
    fun mode(camera: String): NotifyMode = modes[camera] ?: NotifyMode.ALWAYS

    fun setMode(mode: NotifyMode, camera: String) {
        modes = modes + (camera to mode)
        prefs.edit().putString(KEY_MODES, modes.entries.joinToString(",") { "${it.key}=${it.value.wire}" }).apply()
        onSettingsChanged?.invoke()
    }

    fun classes(camera: String): List<DetectClass> = classes[camera].orEmpty()

    fun setClass(c: DetectClass, on: Boolean, camera: String) {
        val list = classes(camera).filter { it != c } + if (on) listOf(c) else emptyList()
        classes = if (list.isEmpty()) classes - camera else classes + (camera to list)
        saveClasses()
        onSettingsChanged?.invoke()
    }

    private fun saveClasses() {
        prefs.edit().putString(KEY_CLASSES, classes.entries.joinToString(",") { (k, v) -> "$k=${v.joinToString("+") { it.wire }}" }).apply()
    }

    private fun loadClasses(): Map<String, List<DetectClass>> = (prefs.getString(KEY_CLASSES, "") ?: "").split(',').mapNotNull {
        val kv = it.split('=')
        val list = kv.getOrNull(1)?.split('+')?.map(DetectClass::of)?.filter { c -> c != DetectClass.UNKNOWN }.orEmpty()
        if (kv.size == 2 && list.isNotEmpty()) kv[0] to list else null
    }.toMap()

    private fun loadModes(): Map<String, NotifyMode> = (prefs.getString(KEY_MODES, "") ?: "").split(',').mapNotNull {
        val kv = it.split('=')
        if (kv.size == 2) kv[0] to NotifyMode.of(kv[1]) else null
    }.toMap()

    /** What to tell `camera`: no APNs token but `direct` (so its alerts come
     *  over the hub socket), this phone's push key for it, and the mode. */
    fun settings(camera: String): NotifySettings? = runCatching {
        NotifySettings(
            "", PushEnv.PRODUCTION, pushKeys.keyOrCreate(camera).b64u(), if (enabled) mode(camera) else NotifyMode.OFF,
            images, classes(camera), direct = true,
        )
    }.getOrNull()

    fun updateTargets(cameras: List<PairedCamera>) {
        val ids = cameras.map { it.id }.toSet()
        pushKeys.retain(ids)
        if (modes.keys.any { it !in ids }) {
            modes = modes.filterKeys { it in ids }
            prefs.edit().putString(KEY_MODES, modes.entries.joinToString(",") { "${it.key}=${it.value.wire}" }).apply()
        }
        if (classes.keys.any { it !in ids }) {
            classes = classes.filterKeys { it in ids }
            saveClasses()
        }
        if (direct.any { it !in ids }) {
            direct = direct.filter { it in ids }.toSet()
            prefs.edit().putStringSet(KEY_DIRECT, direct).apply()
        }
    }

    /** The app came to the foreground. */
    fun becameActive() {
        refreshPermission()
        if (enabled) AlertService.start(context)
    }

    /** A sealed message from a camera that may deserve a notification. */
    fun onCameraMessage(session: CameraSession, msg: SealedMsg) {
        if (!permission) return
        when (msg) {
            is SealedMsg.Event -> {
                if (!wanted(session.id)) return
                val filter = classes(session.id)
                val (startMs, text) = when (val e = msg.event) {
                    // Unfiltered: as soon as it starts.
                    is CameraEvent.MotionStarted -> if (filter.isEmpty()) e.atMs to "Motion detected" else return
                    // Filtered, by a camera that doesn't do it itself: when
                    // the motion ends, if it saw one of them.
                    is CameraEvent.MotionEnded -> {
                        if (filter.isEmpty() || session.id in direct || e.labels.none { it in filter }) return
                        e.startMs to DetectClass.alertBody(e.labels.filter { it in filter }, "motion")
                    }
                    CameraEvent.Unknown -> return
                }
                // At most one a minute per camera, as the camera does for push.
                val now = System.currentTimeMillis()
                if (now - (lastAlert[session.id] ?: 0) < 60_000) return
                lastAlert[session.id] = now
                shown[session.id] = startMs
                Notifications.motion(context, session.id, session.name, text, startMs)
            }
            is SealedMsg.Alert -> onAlert(session, msg.note)
            is SealedMsg.JoinRequest -> {
                if (watching == session.id) return
                Notifications.joinRequest(context, session.id, session.name, msg.request.device.name, Trust.formatSafety(msg.request.safety))
            }
            else -> {}
        }
    }

    private fun wanted(camera: String) = enabled && mode(camera) != NotifyMode.OFF && watching != camera

    /** The camera's own alert. Unfiltered, it comes just after its `event`
     *  (same `at_ms`): fill that notification in with what was seen and the
     *  picture. Filtered, it is the alert. If the event's was held back (our
     *  cooldown and the camera's disagree), the camera decided: post. */
    private fun onAlert(session: CameraSession, note: PushNote) {
        val camera = session.id
        if (note.camera != session.paired.camera.id || note.kind != "motion") return
        if (camera !in direct) {
            direct = direct + camera
            prefs.edit().putStringSet(KEY_DIRECT, direct).apply()
        }
        if (!wanted(camera)) return
        val filter = classes(camera)
        val seen = if (filter.isEmpty()) note.labels else note.labels.filter { it in filter }
        // Sent before the camera had this filter: not one of ours.
        if (filter.isNotEmpty() && seen.isEmpty()) return
        val text = DetectClass.alertBody(seen, "motion")
        if (shown[camera] != note.atMs) {
            lastAlert[camera] = System.currentTimeMillis()
            shown[camera] = note.atMs
            Notifications.motion(context, camera, session.name, text, note.atMs)
        } else if (seen.isNotEmpty() && Notifications.showing(context, camera)) {
            Notifications.motion(context, camera, session.name, text, note.atMs, quiet = true)
        }
        // Off here wins, even before the camera has the new settings.
        val img = note.img?.takeIf { images } ?: return
        val server = session.paired.server
        val hubId = session.paired.camera.hubId
        scope.launch {
            val picture = withContext(Dispatchers.IO) {
                runCatching {
                    val jpeg = AlertImage.open(img, note.camera, note.atMs, AlertImage.fetch(server, hubId, img))
                    BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                }.getOrNull()
            } ?: return@launch
            // Newer motion took its place, or it was dismissed: leave it.
            if (shown[camera] != note.atMs || !Notifications.showing(context, camera)) return@launch
            Notifications.motion(context, camera, session.name, text, note.atMs, picture, quiet = true)
        }
    }

    companion object {
        private const val KEY_ENABLED = "alerts.enabled"
        private const val KEY_MODES = "alerts.modes"
        private const val KEY_CLASSES = "alerts.classes"
        private const val KEY_IMAGES = "alerts.images"
        private const val KEY_DIRECT = "alerts.direct"

        /** Android 12 has no notification permission: only the app-wide switch. */
        fun hasPermission(context: Context): Boolean =
            if (Build.VERSION.SDK_INT >= 33) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            } else {
                NotificationManagerCompat.from(context).areNotificationsEnabled()
            }
    }
}

object Notifications {
    const val MOTION = "motion"
    const val JOINS = "joins"
    const val SERVICE = "service"
    const val SERVICE_ID = 1
    const val EXTRA_CAMERA = "camera"

    /** A motion alert's time: tapping it plays the recording from then. */
    const val EXTRA_AT = "at"

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannels(
            listOf(
                NotificationChannel(MOTION, "Motion", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "When a camera sees motion"
                },
                NotificationChannel(JOINS, "Join requests", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "When someone asks to join a camera you own"
                },
                NotificationChannel(SERVICE, "Alert connection", NotificationManager.IMPORTANCE_MIN).apply {
                    description = "Shown while Whitebox stays connected to your cameras for alerts"
                    setShowBadge(false)
                },
            ),
        )
    }

    private fun open(context: Context, camera: String?, atMs: Long? = null): PendingIntent {
        val i = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        camera?.let { i.putExtra(EXTRA_CAMERA, it) }
        atMs?.let { i.putExtra(EXTRA_AT, it) }
        // One per camera and kind: an alert's tap must not reuse a join request's extras.
        val code = (camera?.hashCode() ?: 0) * 31 + if (atMs != null) 1 else 0
        return PendingIntent.getActivity(context, code, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun motionId(camera: String) = "motion:$camera".hashCode()

    /** `quiet`: the same alert again, filled in (what was seen, the picture),
     *  without a second sound. */
    fun motion(context: Context, camera: String, name: String, text: String, atMs: Long, picture: Bitmap? = null, quiet: Boolean = false) {
        val n = NotificationCompat.Builder(context, MOTION)
            .setSmallIcon(R.drawable.ic_logo)
            .setContentTitle(name)
            .setContentText(text)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setOnlyAlertOnce(quiet)
            .setWhen(atMs)
            .setShowWhen(true)
            .setContentIntent(open(context, camera, atMs))
        if (picture != null) {
            n.setLargeIcon(picture)
                .setStyle(NotificationCompat.BigPictureStyle().bigPicture(picture).bigLargeIcon(null as Bitmap?))
        }
        post(context, motionId(camera), n.build())
    }

    /** `camera`'s motion notification is still up (not dismissed or opened). */
    fun showing(context: Context, camera: String): Boolean =
        context.getSystemService(NotificationManager::class.java).activeNotifications.any { it.id == motionId(camera) }

    fun joinRequest(context: Context, camera: String, cameraName: String, device: String, safety: String) {
        val n = NotificationCompat.Builder(context, JOINS)
            .setSmallIcon(R.drawable.ic_logo)
            .setContentTitle("$device wants to join $cameraName")
            .setContentText("Check the code $safety matches, then approve in Devices.")
            .setCategory(NotificationCompat.CATEGORY_SOCIAL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(open(context, camera))
            .build()
        post(context, "join:$camera".hashCode(), n)
    }

    /** The alert service's notification, which Android requires. Not ongoing,
     *  so Android 13+ lets it be swiped away while the service runs on. */
    fun service(context: Context): Notification = NotificationCompat.Builder(context, SERVICE)
        .setSmallIcon(R.drawable.ic_logo)
        .setContentTitle("Motion alerts are on")
        .setContentText("Hide this notification and alerts keep working.")
        .setPriority(NotificationCompat.PRIORITY_MIN)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setSilent(true)
        .setShowWhen(false)
        .setOngoing(false)
        .setContentIntent(open(context, null))
        .addAction(0, "Hide", PendingIntent.getActivity(context, 1, connectionSettings(context), PendingIntent.FLAG_IMMUTABLE))
        .build()

    /** Whether the service's notification would show. Android raises a
     *  minimised service channel to "low" until the user picks a level, so
     *  only the user turning the channel off hides it. */
    fun connectionShown(context: Context): Boolean {
        val nm = context.getSystemService(NotificationManager::class.java)
        val channel = nm.getNotificationChannel(SERVICE) ?: return true
        return nm.areNotificationsEnabled() && channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    /** The system page for the service's channel, where it can be turned off. */
    fun connectionSettings(context: Context): Intent {
        ensureChannels(context)
        return Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .putExtra(Settings.EXTRA_CHANNEL_ID, SERVICE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun post(context: Context, id: Int, n: Notification) {
        if (!Alerts.hasPermission(context)) return
        NotificationManagerCompat.from(context).notify(id, n)
    }
}
