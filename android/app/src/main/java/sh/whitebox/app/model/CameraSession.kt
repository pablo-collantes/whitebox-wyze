// One paired camera: a hub connection kept while the app is open (presence,
// motion, join requests) or while motion alerts are on, and, while the app is
// on screen, the WebRTC stream with its control channel: in standby (connected,
// no video) on the camera list, so opening a camera is instant, and live while
// its screen or the grid shows it. Everything to and
// from the camera is sealed or travels over DTLS: the hub only relays
// (docs/security.md). A port of the iOS app's CameraSession.swift.
package sh.whitebox.app.model

import android.Manifest
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.webrtc.PeerConnection.PeerConnectionState
import sh.whitebox.app.cloud.CloudPlayer
import sh.whitebox.app.store.PairedCamera
import sh.whitebox.app.webrtc.CameraError
import sh.whitebox.app.webrtc.FrameGrabber
import sh.whitebox.app.webrtc.Peer
import sh.whitebox.app.webrtc.PeerEvent
import sh.whitebox.app.webrtc.Rtc
import sh.whitebox.app.webrtc.StreamStats
import sh.whitebox.kit.CameraChannel
import sh.whitebox.kit.CameraEvent
import sh.whitebox.kit.CameraName
import sh.whitebox.kit.CameraState
import sh.whitebox.kit.ClipFeedbackItem
import sh.whitebox.kit.CloudAnalysis
import sh.whitebox.kit.CloudClient
import sh.whitebox.kit.CloudMotionMeta
import sh.whitebox.kit.CloudSegmentMeta
import sh.whitebox.kit.CloudUsageResponse
import sh.whitebox.kit.ControlFrame
import sh.whitebox.kit.ControlMsg
import sh.whitebox.kit.DetectClass
import sh.whitebox.kit.DeviceKeys
import sh.whitebox.kit.DeviceRole
import sh.whitebox.kit.DeviceSummary
import sh.whitebox.kit.ErrorCode
import sh.whitebox.kit.HubClient
import sh.whitebox.kit.HubFrame
import sh.whitebox.kit.HubMsg
import sh.whitebox.kit.Ice
import sh.whitebox.kit.MotionBox
import sh.whitebox.kit.MotionSpan
import sh.whitebox.kit.NightMode
import sh.whitebox.kit.NotifySettings
import sh.whitebox.kit.OtaRelease
import sh.whitebox.kit.OtaStatus
import sh.whitebox.kit.PendingJoin
import sh.whitebox.kit.RecordingSpan
import sh.whitebox.kit.ReplayCache
import sh.whitebox.kit.SealedMsg
import sh.whitebox.kit.StorageConfig
import sh.whitebox.kit.StorageStats
import sh.whitebox.kit.ThumbReply
import sh.whitebox.kit.Wire
import sh.whitebox.kit.b64u
import sh.whitebox.kit.fromB64u
import sh.whitebox.kit.randomBytes
import java.io.File
import java.io.IOException
import java.util.UUID

private const val TAG = "whitebox"

class CameraSession(
    paired: PairedCamera,
    private val keys: DeviceKeys,
    private val context: Context,
) {
    enum class Status { IDLE, CONNECTING, LIVE, OFFLINE, RECONNECTING, FAILED }

    enum class Mode { LIVE, PLAYBACK }

    /** A view showing this camera's live video. The stream runs while any
     *  does; only the camera screen plays sound, talks and plays recordings. */
    enum class StreamOwner { SCREEN, GRID }

    /** An analyzer clip awaiting Keep/Discard review (Unsure). */
    data class ReviewClip(
        val eventId: String,
        val bucket: Long,
        val startMs: Long,
        val endMs: Long,
        val labels: List<DetectClass>,
        val rawLabels: List<String>,
        val objects: List<String>,
        val score: Double,
        val avgScore: Double,
        val bbox: List<Double>?,
        val status: String,
    )

    data class Recordings(
        val spans: List<RecordingSpan>,
        val motion: List<MotionSpan>,
        /** Camera clock when listed. */
        val nowMs: Long,
        /** This phone's clock when listed. */
        val fetchedMs: Long = System.currentTimeMillis(),
        /** Borderline clips from the analyzer waiting for user Keep/Discard review. */
        val unsure: List<ReviewClip> = emptyList(),
    )

    /** Where playback was at `atMs`, as last reported; the playhead moves on
     *  from there at `speed` so it is smooth between the camera's reports. */
    data class Playback(val positionMs: Double, val speed: Double, val paused: Boolean, val atMs: Long, val buffering: Boolean = false) {
        fun position(nowMs: Long): Double = if (paused || buffering) positionMs else positionMs + (nowMs - atMs) * speed
    }

    data class Viewers(val live: Int, val playback: Int)

    data class Notice(val text: String, val isError: Boolean, val id: String = UUID.randomUUID().toString())

    /** While a finger scrubs the recordings filmstrip: the time under it (the
     *  video shows that moment's picture), and how close a picture must be. */
    data class Scrub(val timeMs: Double, val within: Double)

    /** Only the name changes in place (`applyName`); anything else is a new session. */
    var paired by mutableStateOf(paired)
        private set
    val id: String get() = paired.id
    val name: String get() = paired.camera.name
    val isOwner: Boolean get() = paired.role == DeviceRole.OWNER

    var status by mutableStateOf(Status.IDLE)
        private set
    var message by mutableStateOf<String?>(null)
        private set

    /** From the hub's presence list; null until known. */
    var online by mutableStateOf<Boolean?>(null)
        private set
    var mode by mutableStateOf(Mode.LIVE)
        private set
    var state by mutableStateOf<CameraState?>(null)
        private set
    var motion by mutableStateOf(false)
        private set

    /** Where things are moving in the live picture (camera-computed), for
     *  motion tagging. Empty when nothing is. */
    var motionBoxes by mutableStateOf<List<MotionBox>>(emptyList())
        private set
    var recordings by mutableStateOf<Recordings?>(null)
        private set
    var playback by mutableStateOf<Playback?>(null)
        private set
    var storageStats by mutableStateOf<StorageStats?>(null)
        private set
    var cloudUsage by mutableStateOf<CloudUsageResponse?>(null)
        private set
    var cloudSegments by mutableStateOf<List<CloudSegmentMeta>>(emptyList())
        private set

    /** Listing the card's recordings from before the last day (see [loadHistory]). */
    var loadingHistory by mutableStateOf(false)
        private set

    /** Speed for playback now and the next one (1×, 2×, 4×, 8×). */
    var playbackSpeed by mutableDoubleStateOf(1.0)
        private set

    /** Plays recordings already in cloud storage straight from the relay
     *  (decrypted here): no camera, no WebRTC, works with the camera offline. */
    val cloudPlayer = CloudPlayer()

    /** Playing from cloud storage rather than from the camera. */
    val isCloudPlayback: Boolean get() = mode == Mode.PLAYBACK && cloudPlayer.isActive

    /** A tapped alert's time, to play once the camera can (or the cloud has it). */
    var pendingAlertPlayMs by mutableStateOf<Long?>(null)
        private set

    /** A tapped alert asks for its recording: the camera screen opens Recordings (and clears this). */
    var showRecordings by mutableStateOf(false)
    var talking by mutableStateOf(false)
        private set
    var soundOn by mutableStateOf(false)
        private set
    var stats by mutableStateOf<StreamStats?>(null)
        private set
    var viewers by mutableStateOf<Viewers?>(null)
        private set
    var pendingJoins by mutableStateOf<List<PendingJoin>>(emptyList())
        private set

    /** A firmware update on the camera that is running or failed. */
    var otaStatus by mutableStateOf<OtaStatus?>(null)
        private set

    /** The last live picture seen here (small, in memory only) and when. */
    var lastFrame by mutableStateOf<Pair<Bitmap, Long>?>(null)
        private set

    /** This device was removed from the camera. */
    var revoked by mutableStateOf(false)
        private set

    /** Changes when the stream's connection does (views re-bind their video). */
    var peer by mutableStateOf<Peer?>(null)
        private set
    var controlReady by mutableStateOf(false)
        private set
    private var thumbsOpen by mutableStateOf(false)

    /** A notice for the user (failed command, playback ended…). */
    var notice by mutableStateOf<Notice?>(null)
    var scrub by mutableStateOf<Scrub?>(null)

    /** Bumped when thumbnails arrive, so views showing them redraw. */
    var thumbsVersion by mutableIntStateOf(0)
        private set

    val grabber = FrameGrabber()

    /** Recording thumbnails (in memory only). */
    val thumbs = ThumbStore()

    /** The camera's recordings have thumbnails and their channel is open. */
    val thumbnailsReady: Boolean get() = controlReady && thumbsOpen && state?.thumbnails == true

    var onRevoked: (() -> Unit)? = null

    /** The paired camera changed in place: its name (renamed here, or by
     *  another device), or where its cloud backups live. */
    var onChanged: ((PairedCamera) -> Unit)? = null

    /** A name to send once the control channel opens (named right after setup). */
    private var pendingName: String? = null

    /** Alert settings to give the camera on every hub connect. */
    var notifySettings: (() -> NotifySettings?)? = null

    /** Sealed messages worth an alert (motion, join requests). */
    var onAlert: ((SealedMsg) -> Unit)? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val channel = CameraChannel(keys, paired.camera)
    /** The camera's own recordings (SD card or RAM spool), as last listed. */
    private var localSpans = listOf<RecordingSpan>()

    private class Listing(val spans: List<RecordingSpan> = emptyList(), val motion: List<MotionSpan> = emptyList())

    /** The card from [historyTo] back to its oldest recording, listed once per
     *  connection; only retention (retiring the oldest) changes it. */
    private var history = Listing()
    private var historyTo = 0L
    private var historyJob: Job? = null

    /** How far back [history] reaches so far (0: not started); a listing cut
     *  short carries on from here at the next refresh. */
    private var historyFrom = 0L

    /** From [historyTo] on, listed on every refresh, and when (camera clock, phone clock). */
    private var recent = Listing()
    private var recentNowMs = 0L
    private var recentFetchedMs = 0L
    private var rawCloudSegments = listOf<CloudSegmentMeta>()
    private var cloudMotion = listOf<CloudMotionMeta>()

    /** What a paired computer's detector found in the backups (web/selfhost/analyzer). */
    private var cloudAnalysis = listOf<CloudAnalysis>()

    /** User Keep/Discard feedback by eventId (server + optimistic local updates). */
    private var cloudFeedback = HashMap<String, String>()
    private var cloudHistoryJob: Job? = null
    private var cloudHistoryLoaded = false

    /** Whether the last refresh got the cloud's timeline ([cloudSegments] is kept either way). */
    private var cloudListed = false
    private val fetchedCloudThumbs = HashSet<String>()
    private val inFlightCloudThumbs = HashSet<String>()
    private var lastThumbFlushMs = 0L
    /** Bumped by every play, seek and return to live: a slow reply to an older one is ignored. */
    private var playSeq = 0
    private var hub: HubClient? = null
    private var hubJob: Job? = null
    private var hubConnected = false
    private var streamOwners = setOf<StreamOwner>()
    private val wantsStream: Boolean get() = streamOwners.isNotEmpty()

    /** Sound plays only on the camera screen; grid tiles stay muted. */
    private val audible: Boolean get() = soundOn && StreamOwner.SCREEN in streamOwners

    /** The peer is connected but the camera sends no video or audio. */
    private var peerStandby = false

    /** From `CameraState.standby`: false on older cameras, which would stream
     *  live video to a "standby" peer, so none is kept on the camera list. */
    private var supportsStandby: Boolean? = null

    /** Remembered, so the pan/tilt pad shows at once on reopening, before
     *  the camera's state comes back. */
    private var cachedHasPtz = context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE).getBoolean(ptzKey(paired.id), false)

    /** The app is on screen; off (alerts keep the hub in the background), no stream. */
    private var foreground = true
    private var streamGeneration = 0
    private var session: String? = null
    private val replay = ReplayCache()
    private var nextId = 1L
    private val waiting = HashMap<Long, CompletableDeferred<ControlMsg>>()
    private var retryJob: Job? = null
    private var offerJob: Job? = null
    private var graceJob: Job? = null
    private var stateSyncJob: Job? = null
    private var liveJob: Job? = null
    private var thumbBumpJob: Job? = null
    private var statsJob: Job? = null
    private var boxesExpiry: Job? = null
    private var thumbReq = 0L

    /** Times views want pictures for, not answered yet (oldest dropped after 10 s). */
    private data class Want(val t: Long, val tolerance: Long, val atMs: Long)

    private var thumbWants = listOf<Want>()
    private var thumbFlush: Job? = null

    /** Whether the Talk button is held. Asking for the microphone is async: a
     *  quick tap can let go before it answers, and the mic must then stay off. */
    private var wantsTalk = false

    /** Timestamp to fall back to camera WebRTC if cloud fails before first frame. */
    private var cloudFallbackMs: Long? = null
    private var cloudFallbackSeq: Int = 0

    init {
        cloudPlayer.onPosition = { pos, speed, paused ->
            if (isCloudPlayback) {
                if (!cloudPlayer.isLoading) cloudFallbackMs = null
                playback = Playback(pos, speed, paused, System.currentTimeMillis(), cloudPlayer.isLoading)
            }
        }
        cloudPlayer.onEnded = {
            if (isCloudPlayback) {
                cloudFallbackMs = null
                cloudPlayer.stop()
                setMode(Mode.LIVE)
                resumeLiveIfStandby()
                notice = Notice("Reached the end of recordings.", false)
            }
        }
        cloudPlayer.onError = { err ->
            val fallback = cloudFallbackMs
            val fallbackSeq = cloudFallbackSeq
            cloudFallbackMs = null
            DebugLog.error("cloud", "[$name] $err")
            cloudPlayer.stop()
            if (fallback != null && fallbackSeq == playSeq && controlReady && onCard(fallback)) {
                DebugLog.info("playback", "[$name] Cloud failed before start; falling back to camera at $fallback")
                scope.launch { playFromCamera(fallback, playback?.speed ?: playbackSpeed, fallbackSeq, allowCloudFallback = false) }
            } else {
                if (mode == Mode.PLAYBACK) setMode(Mode.LIVE)
                resumeLiveIfStandby()
                notice = Notice(err, true)
            }
        }
    }

    private fun resumeLiveIfStandby() {
        if (wantsStream && peerStandby && controlReady) {
            enterLiveFromStandby(streamGeneration)
        } else if (!peerStandby) {
            peer?.setSoundOn(audible)
        }
    }

    // MARK: lifecycle

    /** Whether the camera has pan and tilt (its state once known, else as last seen). */
    val hasPtz: Boolean get() = state?.let { it.ptz != null } ?: cachedHasPtz

    /** Connect to the hub (app in the foreground, or alerts on). */
    fun activate() {
        if (revoked) return
        if (hub != null) {
            if (peer == null) startStreamIfPossible()
            return
        }
        val h = HubClient(paired.server, paired.camera.hubId, HubClient.Credentials.Device(keys))
        hub = h
        hubJob = scope.launch { h.events.collect { onHub(it) } }
        h.start()
        // Warm the TURN credentials so the first offer goes out at once.
        scope.launch { runCatching { IceCache.servers(paired.server, paired.camera.hubId, keys) } }
    }

    /** The phone switched networks or came back online: drop a hub socket
     *  that may be stuck on the old one, and restart a stream that isn't up
     *  yet once the new socket connects. */
    fun networkChanged() {
        if (revoked) return
        hub?.let {
            hubConnected = false
            it.reconnectNow()
        }
        if (status != Status.LIVE) {
            stopStream()
            if (wantsStream && foreground) set(Status.RECONNECTING, "Reconnecting…")
        }
    }

    /** Drop everything (app in the background, alerts off). */
    fun deactivate() {
        cloudPlayer.stop()
        cloud?.second?.clearSegmentCache()
        stopStream()
        hubJob?.cancel()
        hubJob = null
        hub?.stop()
        hub = null
        hubConnected = false
        online = null
        status = Status.IDLE
    }

    /** Forget this session for good (camera removed). */
    fun close() {
        deactivate()
        scope.cancel()
    }

    /** The app came to the foreground or left it (alerts keep the hub; the stream stops). */
    fun setForeground(on: Boolean) {
        foreground = on
        if (on) {
            activate()
        } else {
            cloudPlayer.stop()
            cloud?.second?.clearSegmentCache()
            stopStream()
            set(Status.IDLE, null)
        }
    }

    /** A view showing the live video appeared / disappeared. */
    fun setWantsStream(on: Boolean, by: StreamOwner = StreamOwner.SCREEN) {
        streamOwners = if (on) streamOwners + by else streamOwners - by
        if (on) {
            activate()
            if (online == false) {
                set(Status.OFFLINE, "The camera is offline.")
                return
            }
            val p = peer
            when {
                p == null -> startStreamIfPossible()
                peerStandby -> if (controlReady) enterLiveFromStandby(streamGeneration) else if (status != Status.RECONNECTING) set(Status.CONNECTING, "Connecting…")
                // Already connecting, live.
                status != Status.LIVE -> if (status != Status.RECONNECTING) set(Status.CONNECTING, "Connecting…")
                else -> p.setSoundOn(audible)
            }
        } else if (wantsStream) {
            if (by != StreamOwner.SCREEN) return
            // The camera screen closed but the grid still shows this camera
            // live: stop only what belongs to the screen.
            talk(false)
            scrub = null
            if (!peerStandby) peer?.setSoundOn(audible)
            if (mode == Mode.PLAYBACK) goLive()
        } else {
            liveJob?.cancel()
            retryJob?.cancel()
            statsJob?.cancel()
            talk(false)
            cloudPlayer.stop()
            playSeq++
            setMode(Mode.LIVE)
            stats = null
            scrub = null
            setBoxes(emptyList())
            val p = peer
            if (p != null && controlReady && supportsStandby == true) {
                // Keep ICE, DTLS and the channels up, so opening it again is instant.
                peerStandby = true
                p.setSoundOn(false)
                set(Status.IDLE, null)
                scope.launch { runCatching { request(ControlMsg.Standby, 4_000) } }
            } else {
                stopStream()
                set(Status.IDLE, null)
            }
        }
    }

    fun retryNow() = startStreamIfPossible(force = true)

    fun setSound(on: Boolean) {
        soundOn = on
        if (isCloudPlayback) cloudPlayer.setMuted(!audible) else if (!peerStandby) peer?.setSoundOn(audible)
    }

    // MARK: hub

    private suspend fun onHub(e: HubClient.Event) {
        when (e) {
            HubClient.Event.Connecting -> if (status != Status.LIVE && wantsStream && foreground) set(Status.CONNECTING, "Connecting…")
            is HubClient.Event.Connected -> {
                DebugLog.info("hub", "[$name] Hub connected")
                hubConnected = true
                sendNotify()
            }
            is HubClient.Event.Frame -> onHubFrame(e.frame)
            is HubClient.Event.Disconnected -> {
                DebugLog.warn("hub", "[$name] Hub disconnected")
                hubConnected = false
                if (wantsStream && foreground && status != Status.LIVE) set(Status.RECONNECTING, "Reconnecting…")
            }
            HubClient.Event.Unauthorized -> {
                // The relay is not trusted: a refusal from it (a wrong clock, a
                // lost registry, a hostile hub) must never delete the pairing.
                // Only the camera's own sealed `revoked` does that. HubClient keeps
                // retrying; the user can still remove the camera by hand.
                hubConnected = false
                stopPeer()
                set(Status.FAILED, "The relay refused this phone. Check the phone's date and time; if $name removed it, remove the camera here.")
            }
        }
    }

    private suspend fun onHubFrame(f: HubFrame) {
        when (val m = f.msg) {
            is HubMsg.Cameras -> {
                val isOnline = m.cameras.any { it.id == paired.camera.hubId && it.online }
                online = isOnline
                if (!isOnline) {
                    // A live connection doesn't need the hub: the camera's own
                    // socket to it drops now and then, and if the camera really
                    // went away the peer connection fails by itself.
                    if (status != Status.LIVE) {
                        stopStream()
                        if (wantsStream && foreground) set(Status.OFFLINE, "The camera is offline.")
                    }
                } else if (peer == null) {
                    startStreamIfPossible()
                }
            }
            is HubMsg.Sealed -> {
                val body = try {
                    withContext(Dispatchers.Default) { channel.open(m.enc, m.ct) }
                } catch (e: Exception) {
                    Log.w(TAG, "dropped a sealed message: $e")
                    return
                }
                if (!replay.insert(body.n)) return
                onSealed(body.msg)
            }
            is HubMsg.Error -> {
                if (m.code == ErrorCode.CAMERA_OFFLINE) {
                    online = false
                    if (status != Status.LIVE) {
                        stopStream()
                        if (wantsStream && foreground) set(Status.OFFLINE, "The camera is offline.")
                    }
                } else if (wantsStream && foreground) {
                    set(Status.FAILED, m.message)
                }
            }
            else -> {}
        }
    }

    private fun onSealed(msg: SealedMsg) {
        when (msg) {
            is SealedMsg.Answer -> {
                if (msg.session != session) return
                val p = peer ?: return
                if (p.hasAnswer) return
                scope.launch {
                    try {
                        p.accept(msg.sdp)
                    } catch (e: Exception) {
                        if (wantsStream) set(Status.FAILED, "The camera's answer was not usable.")
                        scheduleRetry(if (wantsStream) 3_000 else 6_000)
                    }
                }
            }
            is SealedMsg.Error -> {
                if (msg.session != null && msg.session != session) return
                if (wantsStream) set(if (msg.code == ErrorCode.BUSY) Status.RECONNECTING else Status.FAILED, msg.message)
                stopPeer()
                scheduleRetry(if (msg.code == ErrorCode.BUSY) 6_000 else if (wantsStream) 4_000 else 8_000)
            }
            is SealedMsg.Event -> when (msg.event) {
                is CameraEvent.MotionStarted -> {
                    motion = true
                    onAlert?.invoke(msg)
                }
                is CameraEvent.MotionEnded -> {
                    motion = false
                    setBoxes(emptyList())
                    onAlert?.invoke(msg)
                    if (controlReady) scope.launch { refreshRecordings() }
                }
                CameraEvent.Unknown -> {}
            }
            // The camera's own alert, with the picture's key (Alerts.onAlert).
            is SealedMsg.Alert -> onAlert?.invoke(msg)
            is SealedMsg.JoinRequest -> {
                if (addPending(msg.request)) onAlert?.invoke(msg)
            }
            SealedMsg.Revoked -> markRevoked()
            else -> {}
        }
    }

    /** Give the camera this phone's alert settings (sealed). Also re-sent on
     *  every connect, so a camera that lost them, or missed a change, catches up. */
    fun sendNotify() {
        val h = hub ?: return
        if (!hubConnected) return
        val s = notifySettings?.invoke() ?: return
        scope.launch {
            val frame = runCatching { withContext(Dispatchers.Default) { channel.seal(SealedMsg.Notify(s)) } }.getOrNull() ?: return@launch
            if (!h.send(frame)) Log.w(TAG, "alert settings to $name: not connected")
        }
    }

    private fun markRevoked() {
        if (revoked) return
        revoked = true
        deactivate()
        set(Status.FAILED, "This phone was removed from $name.")
        onRevoked?.invoke()
    }

    // MARK: stream

    private fun set(s: Status, m: String?) {
        status = s
        message = m
    }

    private fun startStreamIfPossible(force: Boolean = false) {
        if (!foreground || !hubConnected || online == false || (!wantsStream && supportsStandby == false) || (!force && peer != null)) return
        startStream()
    }

    private fun startStream() {
        stopPeer()
        streamGeneration++
        val generation = streamGeneration
        val s = "s-${randomBytes(6).b64u()}"
        session = s
        peerStandby = !wantsStream
        if (wantsStream && status != Status.RECONNECTING) set(Status.CONNECTING, "Connecting…")
        offerJob = scope.launch {
            try {
                val ice = IceCache.servers(paired.server, paired.camera.hubId, keys)
                if (generation != streamGeneration) return@launch
                val p = Peer(ice) { e -> scope.launch { onPeer(e, generation) } }
                p.setSoundOn(false)
                p.attach(grabber, mode == Mode.PLAYBACK)
                peer = p
                val sdp = p.makeOffer()
                val h = hub
                if (generation != streamGeneration || h == null) return@launch
                // Asked again after gathering: the camera may have been opened meanwhile.
                val standby = !wantsStream
                peerStandby = standby
                p.setSoundOn(!standby && audible)
                val frame = withContext(Dispatchers.Default) { channel.seal(SealedMsg.Offer(s, sdp, standby)) }
                if (!h.send(frame)) throw CameraError.NotConnected()
                delay(10_000)
                if (generation == streamGeneration && peer?.hasAnswer == false) {
                    if (wantsStream) set(Status.RECONNECTING, "No answer from the camera. Retrying…")
                    startStream()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation != streamGeneration) return@launch
                if (wantsStream) set(Status.RECONNECTING, streamErrorMessage(e))
                stopPeer()
                scheduleRetry(if (wantsStream) 3_000 else 8_000)
            }
        }
    }

    /** What to say while retrying: no raw network exceptions. */
    private fun streamErrorMessage(e: Exception): String = when (e) {
        is CameraError -> e.message ?: "Reconnecting…"
        is IOException -> "Reconnecting…"
        else -> "Connection failed. Retrying…"
    }

    /** Turn a connected standby peer live: one round trip. */
    private fun enterLiveFromStandby(generation: Int) {
        liveJob?.cancel()
        if (status != Status.LIVE && status != Status.RECONNECTING) set(Status.CONNECTING, "Connecting…")
        liveJob = scope.launch {
            try {
                request(ControlMsg.Live, 4_000)
                if (generation != streamGeneration) return@launch
                if (!wantsStream) {
                    // Closed again while `live` was on its way: back to standby.
                    peerStandby = true
                    peer?.setSoundOn(false)
                    runCatching { request(ControlMsg.Standby, 4_000) }
                    return@launch
                }
                peerStandby = false
                peer?.setSoundOn(audible)
                set(Status.LIVE, null)
                startStats()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: CameraError.Camera) {
                if (generation != streamGeneration || !wantsStream) return@launch
                set(Status.RECONNECTING, e.message)
                delay(5_000)
                if (generation != streamGeneration || !wantsStream) return@launch
                if (controlReady && peerStandby) enterLiveFromStandby(generation) else startStreamIfPossible(force = true)
            } catch (e: Exception) {
                if (generation != streamGeneration || !wantsStream) return@launch
                set(Status.RECONNECTING, "Reconnecting…")
                startStream()
            }
        }
    }

    private fun onPeer(e: PeerEvent, generation: Int) {
        if (generation != streamGeneration) return
        val p = peer ?: return
        when (e) {
            is PeerEvent.Candidate -> p.noteCandidate(e.srflx, e.relay)
            PeerEvent.GatheringComplete -> p.noteGatheringComplete()
            is PeerEvent.Path -> DebugLog.info("webrtc", "[$name] Path: ${e.description} (${if (e.relayed) "through TURN" else "direct"})")
            is PeerEvent.Connection -> when (e.state.also { DebugLog.info("webrtc", "[$name] Peer connection -> $it") }) {
                PeerConnectionState.CONNECTED -> {
                    graceJob?.cancel()
                    graceJob = null
                    if (wantsStream && !peerStandby) {
                        p.setSoundOn(audible)
                        set(Status.LIVE, null)
                        startStats()
                    }
                    if (!controlReady && p.isControlOpen) onControlOpen(generation)
                }
                PeerConnectionState.DISCONNECTED -> {
                    // Often brief (a Wi-Fi hiccup, a roam between access
                    // points): give it 3 s to come back before starting over.
                    if (graceJob != null) return
                    graceJob = scope.launch {
                        delay(3_000)
                        graceJob = null
                        if (generation != streamGeneration) return@launch
                        if (wantsStream) set(Status.RECONNECTING, "Connection lost. Reconnecting…")
                        stopPeer()
                        scheduleRetry(if (wantsStream) 1_000 else 5_000)
                    }
                }
                PeerConnectionState.FAILED -> {
                    if (wantsStream) set(Status.RECONNECTING, "Connection lost. Reconnecting…")
                    stopPeer()
                    scheduleRetry(if (wantsStream) 1_500 else 5_000)
                }
                else -> {}
            }
            PeerEvent.ControlOpen -> onControlOpen(generation)
            PeerEvent.ControlClosed -> {
                controlReady = false
                stateSyncJob?.cancel()
                failWaiting()
            }
            is PeerEvent.Control -> onControl(e.data)
            PeerEvent.ThumbsOpen -> thumbsOpen = true
            is PeerEvent.Thumb -> onThumb(e.data)
        }
    }

    private fun onControlOpen(generation: Int) {
        if (controlReady) return
        controlReady = true
        DebugLog.info("webrtc", "[$name] Control channel open")
        if (wantsStream && peerStandby) enterLiveFromStandby(generation)
        // An alert tapped while connecting: play it now (the camera plays
        // the segment it is still writing, on the card or its RAM spool).
        pendingAlertPlayMs?.let { at ->
            pendingAlertPlayMs = null
            scope.launch { play(at.toDouble()) }
        }
        stateSyncJob?.cancel()
        stateSyncJob = scope.launch {
            syncInitialState(generation)
            if (generation != streamGeneration || !controlReady) return@launch
            sendPendingName()
            refreshRecordings()
            if (thumbnailsReady && latestPicture == null) wantLatestThumb()
            if (isOwner) runCatching { listDevices() }
        }
    }

    /** The camera's state, retried a few times: a reply lost in the first
     *  burst of video must not leave it unknown (that hides the controls). */
    private suspend fun syncInitialState(generation: Int) {
        val hadState = state != null
        for (attempt in 0 until 5) {
            if (generation != streamGeneration || !controlReady) return
            val reply = try {
                request(ControlMsg.GetState, 4_000)
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (e is TimeoutCancellationException) null else throw e
            } catch (_: Exception) {
                null
            }
            if (reply is ControlMsg.State) {
                applyState(reply.state)
                return
            }
            if (hadState) return
            delay(minOf(attempt + 1, 3) * 1_000L)
        }
    }

    private fun scheduleRetry(afterMs: Long) {
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(afterMs)
            startStreamIfPossible(force = true)
        }
    }

    private fun stopPeer() {
        offerJob?.cancel()
        graceJob?.cancel()
        graceJob = null
        stateSyncJob?.cancel()
        liveJob?.cancel()
        thumbFlush?.cancel()
        thumbFlush = null
        thumbBumpJob?.cancel()
        thumbBumpJob = null
        statsJob?.cancel()
        val s = session
        val h = hub
        if (s != null && h != null && peer != null) {
            scope.launch { runCatching { h.send(withContext(Dispatchers.Default) { channel.seal(SealedMsg.Hangup(s)) }) } }
        }
        if (talking || wantsTalk) Rtc.talkAudio(context, false)
        peer?.close()
        peer = null
        grabber.clear()
        session = null
        peerStandby = false
        controlReady = false
        resetHistory()
        thumbsOpen = false
        thumbWants = emptyList()
        scrub = null
        failWaiting()
        talking = false
        wantsTalk = false
        // Cloud playback needs no peer: it carries on.
        if (!isCloudPlayback) {
            playSeq++
            mode = Mode.LIVE
            playback = null
        }
        stats = null
        viewers = null
        setBoxes(emptyList())
    }

    private fun stopStream() {
        retryJob?.cancel()
        streamGeneration++
        stopPeer()
    }

    private fun startStats() {
        statsJob?.cancel()
        peer?.resetStats()
        statsJob = scope.launch {
            while (isActive) {
                delay(1_000)
                val p = peer ?: return@launch
                p.videoStats(mode == Mode.PLAYBACK)?.let { stats = it }
            }
        }
    }

    // MARK: control channel

    private fun onControl(data: ByteArray) {
        val f = runCatching { ControlFrame.decode(data.decodeToString()) }.getOrNull() ?: return
        if (f.v != Wire.VERSION) return
        val waiter = f.id?.let { waiting.remove(it) }
        if (waiter != null) {
            val m = f.msg
            if (m is ControlMsg.Ack && !m.ok) {
                waiter.completeExceptionally(CameraError.Camera(m.message?.replaceFirstChar { it.uppercase() } ?: "The camera refused."))
            } else {
                waiter.complete(m)
            }
            return
        }
        when (val m = f.msg) {
            is ControlMsg.State -> applyState(m.state)
            is ControlMsg.Name -> applyName(m.name)
            is ControlMsg.OtaProgress -> {
                otaStatus = m.status
                state = state?.copy(ota = m.status)
            }
            is ControlMsg.Motion -> {
                motion = m.active
                if (!m.active) setBoxes(emptyList())
            }
            is ControlMsg.MotionBoxes -> setBoxes(m.boxes)
            is ControlMsg.Playback -> if (mode == Mode.PLAYBACK) {
                playback = Playback(m.positionMs.toDouble(), m.speed, m.paused, System.currentTimeMillis())
            }
            ControlMsg.PlaybackEnded -> {
                notice = Notice("Reached the end of the recording.", false)
                setMode(Mode.LIVE)
                // If playback started from standby on an older camera firmware,
                // explicitly send `live` so the live stream resumes cleanly.
                if (wantsStream && controlReady) {
                    scope.launch {
                        runCatching { request(ControlMsg.Live, 4_000) }
                        peerStandby = false
                        peer?.setSoundOn(audible)
                    }
                }
            }
            is ControlMsg.Viewers -> viewers = Viewers(m.live, m.playback)
            is ControlMsg.Privacy -> {
                state = state?.copy(privacy = m.on)
                if (m.on) {
                    motion = false
                    setBoxes(emptyList())
                }
            }
            is ControlMsg.JoinRequest -> addPending(m.request)
            is ControlMsg.StorageConfigMsg -> state = state?.copy(storage = m.config)
            is ControlMsg.StorageStatsMsg -> applyStorageStats(m.stats)
            else -> {}
        }
    }

    private fun failWaiting() {
        val w = waiting.values.toList()
        waiting.clear()
        w.forEach { it.completeExceptionally(CameraError.NotConnected()) }
    }

    suspend fun request(msg: ControlMsg, timeoutMs: Long = 6_000): ControlMsg {
        val p = peer
        if (p == null || !controlReady) throw CameraError.NotConnected()
        val id = nextId
        nextId = (nextId + 1) and 0xffff_ffffL
        val d = CompletableDeferred<ControlMsg>()
        waiting[id] = d
        if (!p.send(ControlFrame(msg, id).encoded().toByteArray())) {
            waiting.remove(id)
            throw CameraError.NotConnected()
        }
        return try {
            withTimeout(timeoutMs) { d.await() }
        } catch (_: TimeoutCancellationException) {
            throw CameraError.Timeout(msg.typeName)
        } finally {
            waiting.remove(id)
        }
    }

    /** Run a command; failures become a notice. Null when it failed. */
    private suspend fun run(msg: ControlMsg): ControlMsg? = try {
        request(msg)
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException && e !is TimeoutCancellationException) throw e
        notice = Notice(e.message ?: "Something went wrong.", true)
        null
    }

    private fun applyState(s: CameraState) {
        state = s
        supportsStandby = s.standby
        val ptz = s.ptz != null
        if (cachedHasPtz != ptz) {
            cachedHasPtz = ptz
            context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE).edit().putBoolean(ptzKey(id), ptz).apply()
        }
        // While `startUpdate` is on its way, keep showing "checking".
        otaStatus = s.ota ?: otaStatus.takeIf { it == OtaStatus.Checking }
        s.name?.let { if (pendingName == null) applyName(it) }
        viewers = Viewers(s.viewers - s.playbackViewers, s.playbackViewers)
        // An older camera ignores `standby` and streams at once: on the camera
        // list, don't keep a stream nobody sees.
        if (!wantsStream && peerStandby && !s.standby) stopStream()
    }

    suspend fun refreshState() {
        val s = (run(ControlMsg.GetState) as? ControlMsg.State)?.state ?: return
        applyState(s)
    }

    @Volatile
    private var cloud: Pair<String, CloudClient>? = null

    /** Cloud backups: on the camera's own storage server when it has one, else the relay. */
    private val cloudClient: CloudClient?
        get() {
            val server = paired.cloudServer ?: paired.server
            cloud?.let { (s, c) -> if (s == server) return c }
            val sig = paired.camera.sigPub.fromB64u() ?: return null
            return CloudClient(server, paired.camera.hubId, sig, keys).also { cloud = server to it }
        }

    /** Everything on the camera's card (when connected) merged with cloud storage
     *  (works with the camera offline). The last 24 h loads immediately; older
     *  days from both the card and cloud load in the background ([loadHistory],
     *  [loadCloudHistory]), or again when `full` (pull to refresh). */
    suspend fun refreshRecordings(full: Boolean = false) {
        val nowMs = System.currentTimeMillis()
        val dayAgo = (nowMs - DAY_MS).coerceAtLeast(0L)
        // A connection left open for days: list the days since in chunks too.
        if (full || (historyTo > 0 && nowMs - historyTo > 2 * DAY_MS)) resetHistory()
        if (historyTo == 0L) historyTo = dayAgo

        val r = if (controlReady) runCatching { request(ControlMsg.ListRecordings(historyTo, nowMs)) }.getOrNull() as? ControlMsg.Recordings else null
        // A reply lost while connected (a blip on mobile data) keeps the last listing.
        recent = if (r != null) Listing(r.spans, r.motion) else if (controlReady) recent else Listing()
        recentNowMs = r?.nowMs ?: nowMs
        recentFetchedMs = System.currentTimeMillis()
        val cloudSince = if (cloudHistoryLoaded && !full) 0L else dayAgo
        val cloud = withContext(Dispatchers.IO) { runCatching { cloudClient?.loadTimeline(cloudSince) }.getOrNull() }
        if (cloud != null) {
            rawCloudSegments = mergeCloudSegments(if (cloudSince == 0L) emptyList() else rawCloudSegments, cloud.first)
            cloudMotion = mergeCloudMotion(if (cloudSince == 0L) emptyList() else cloudMotion, cloud.second)
        }
        cloudListed = cloud != null || rawCloudSegments.isNotEmpty()
        if (cloud != null) {
            withContext(Dispatchers.IO) {
                runCatching { cloudClient?.loadAnalysis(cloudSince) }
                    .onFailure { Log.w(TAG, "Cloud analysis not loaded: $it") }
                    .getOrNull()
            }?.let { loaded ->
                val merged = mergeCloudAnalysis(if (cloudSince == 0L) emptyList() else cloudAnalysis, loaded)
                if (merged.size != cloudAnalysis.size) Log.i(TAG, "Cloud analysis: ${merged.size} hours, ${merged.sumOf { a -> a.events.size }} events")
                cloudAnalysis = merged
            }
            withContext(Dispatchers.IO) {
                runCatching { cloudClient?.loadFeedback() }.getOrNull()
            }?.let { items ->
                for (it in items) cloudFeedback[it.eventId] = it.decision
            }
            if (!cloudHistoryLoaded && cloudHistoryJob == null) {
                cloudHistoryJob = scope.launch { loadCloudHistory() }
            }
        }
        if (r != null && historyJob == null) {
            val to = historyTo
            historyJob = scope.launch { loadHistory(to) }
        }
        publishRecordings()
    }

    /** Load all older cloud manifests and analysis beyond the last 24 h so
     *  multi-day scrolling and scrubbing always find kept cloud clips. */
    private suspend fun loadCloudHistory() {
        try {
            val client = cloudClient ?: return
            val all = withContext(Dispatchers.IO) { runCatching { client.loadTimeline(0L) }.getOrNull() }
            if (all != null) {
                rawCloudSegments = all.first
                cloudMotion = all.second
                cloudListed = true
            }
            val analysis = withContext(Dispatchers.IO) { runCatching { client.loadAnalysis(0L) }.getOrNull() }
            if (analysis != null) {
                cloudAnalysis = analysis
            }
            cloudHistoryLoaded = all != null
            publishRecordings()
        } finally {
            cloudHistoryJob = null
        }
    }

    private fun mergeCloudSegments(existing: List<CloudSegmentMeta>, fresh: List<CloudSegmentMeta>): List<CloudSegmentMeta> {
        if (existing.isEmpty()) return fresh
        val byStart = LinkedHashMap<Long, CloudSegmentMeta>(existing.size + fresh.size)
        for (s in existing) byStart[s.startMs] = s
        for (s in fresh) byStart[s.startMs] = s
        return byStart.values.sortedBy { it.startMs }
    }

    private fun mergeCloudMotion(existing: List<CloudMotionMeta>, fresh: List<CloudMotionMeta>): List<CloudMotionMeta> {
        if (existing.isEmpty()) return fresh
        val byStart = LinkedHashMap<Long, CloudMotionMeta>(existing.size + fresh.size)
        for (m in existing) byStart[m.startMs] = m
        for (m in fresh) byStart[m.startMs] = m
        return byStart.values.sortedBy { it.startMs }
    }

    private fun mergeCloudAnalysis(existing: List<CloudAnalysis>, fresh: List<CloudAnalysis>): List<CloudAnalysis> {
        if (existing.isEmpty()) return fresh
        val byBucket = LinkedHashMap<Long, CloudAnalysis>(existing.size + fresh.size)
        for (a in existing) byBucket[a.bucket] = a
        for (a in fresh) byBucket[a.bucket] = a
        return byBucket.values.sortedBy { it.bucket }
    }

    /** The card's recordings from before `to`, newest day first, each shown as
     *  it comes. A day per request: one reply has to fit in a data channel
     *  message (256 KB), and a busy week of motion events doesn't. */
    private suspend fun loadHistory(to: Long) {
        loadingHistory = true
        try {
            refreshStorageStats()
            val oldest = storageStats?.localOldestMs
            if (oldest == null) {
                // A camera that doesn't say where its card starts: ask for all of it at once.
                val r = runCatching { request(ControlMsg.ListRecordings(null, to), 15_000) }.getOrNull() as? ControlMsg.Recordings
                if (historyTo != to) return
                if (r == null) {
                    historyJob = null
                    return
                }
                history = Listing(r.spans, r.motion)
                publishRecordings()
                return
            }
            var end = if (historyFrom > 0) historyFrom else to
            var failures = 0
            while (end > oldest && controlReady) {
                val start = maxOf(oldest, end - DAY_MS)
                val r = runCatching { request(ControlMsg.ListRecordings(start, end)) }.getOrNull() as? ControlMsg.Recordings
                if (historyTo != to) return
                if (r == null) {
                    // A reply lost on a blip (mobile data): the same day again shortly.
                    if (++failures > 3) break
                    delay(2_000L * failures)
                    continue
                }
                failures = 0
                history = Listing(r.spans + history.spans, r.motion + history.motion)
                historyFrom = start
                publishRecordings()
                end = start
            }
            if (end > oldest) {
                // Cut short: the next refresh carries on from [historyFrom].
                DebugLog.warn("playback", "[$name] Listing the card stopped at ${java.util.Date(end)}; will carry on")
                historyJob = null
                return
            }
            DebugLog.info("playback", "[$name] Listed the card back to ${java.util.Date(oldest)}: ${history.spans.size} spans, ${history.motion.size} motion events")
        } finally {
            if (historyTo == to) loadingHistory = false
        }
    }

    /** Forget the older days (disconnected, or a full refresh). */
    private fun resetHistory() {
        historyJob?.cancel()
        historyJob = null
        cloudHistoryJob?.cancel()
        cloudHistoryJob = null
        cloudHistoryLoaded = false
        history = Listing()
        historyTo = 0L
        historyFrom = 0L
        loadingHistory = false
    }

    /** User Keep / Discard review for an Unsure clip: updates the timeline
     *  optimistically and sends feedback to the self-hosted analyzer so it
     *  keeps/prunes the clip and calibrates future certainty. */
    fun reviewClip(clip: ReviewClip, keep: Boolean) {
        val decision = if (keep) "keep" else "discard"
        val prev = cloudFeedback[clip.eventId]
        cloudFeedback[clip.eventId] = decision
        publishRecordings()
        scope.launch {
            val client = cloudClient
            if (client == null) {
                notice = Notice("Cloud storage not configured.", true)
                return@launch
            }
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    client.submitFeedback(
                        ClipFeedbackItem(
                            eventId = clip.eventId,
                            bucket = clip.bucket,
                            startMs = clip.startMs,
                            endMs = clip.endMs,
                            decision = decision,
                            labels = clip.rawLabels,
                            objects = clip.objects,
                            score = clip.score,
                            bbox = clip.bbox,
                        ),
                    )
                }.onFailure { Log.w(TAG, "Feedback failed: $it") }.isSuccess
            }
            if (ok) {
                notice = Notice(if (keep) "Clip kept — improving future certainty." else "Clip discarded — will be pruned.", false)
            } else {
                if (prev == null) cloudFeedback.remove(clip.eventId) else cloudFeedback[clip.eventId] = prev
                publishRecordings()
                notice = Notice("Couldn't save decision. Check connection to storage server.", true)
            }
        }
    }

    /** Merge the card's history, its last day and the cloud's into [recordings]. */
    private fun publishRecordings() {
        val spans = ArrayList<RecordingSpan>(history.spans.size + recent.spans.size)
        spans.addAll(history.spans)
        spans.addAll(recent.spans)
        localSpans = spans.toList()
        // Exclude segments pruned by the self-hosted analyzer so the timeline never shows ghost footage.
        val prunedStarts = HashSet<Long>()
        for (a in cloudAnalysis) prunedStarts.addAll(a.prunedStarts)
        val activeCloud = if (prunedStarts.isEmpty()) rawCloudSegments else rawCloudSegments.filter { it.startMs !in prunedStarts }
        cloudSegments = activeCloud
        // A segment or event across the boundary between two listings comes in both.
        val motion = ArrayList((history.motion + recent.motion).distinctBy { it.startMs })
        if (cloudListed) {
            for (seg in activeCloud) spans.add(RecordingSpan(seg.startMs, seg.endMs))
            for (m in cloudMotion) {
                if (motion.none { kotlin.math.abs(it.startMs - m.startMs) < 2_000L }) {
                    motion.add(MotionSpan(m.startMs, m.endMs, m.peak, m.labels.map(DetectClass::of)))
                }
            }
        }
        val unsure = applyAnalysis(motion)
        if (spans.isEmpty() && motion.isEmpty() && unsure.isEmpty()) return
        spans.sortBy { it.startMs }
        val coalesced = ArrayList<RecordingSpan>()
        for (sp in spans) {
            val last = coalesced.lastOrNull()
            if (last != null && sp.startMs <= last.endMs + 3_000L) {
                coalesced[coalesced.lastIndex] = last.copy(endMs = maxOf(last.endMs, sp.endMs))
            } else {
                coalesced.add(sp)
            }
        }
        motion.sortBy { it.startMs }
        // Motion of the same kind less than 2 minutes apart is one event, so
        // sitting in front of the camera shows as one span, not dozens of clips.
        val grouped = ArrayList<MotionSpan>()
        for (m in motion) {
            val last = grouped.lastOrNull()
            if (last != null) {
                val prev = last.labels.filter { it != DetectClass.UNKNOWN }.toSet()
                val next = m.labels.filter { it != DetectClass.UNKNOWN }.toSet()
                val compatible = prev.isEmpty() || next.isEmpty() || prev.intersect(next).isNotEmpty()
                if (m.startMs <= last.endMs + 120_000 && compatible) {
                    val labels = prev + next
                    grouped[grouped.lastIndex] = last.copy(
                        endMs = maxOf(last.endMs, m.endMs),
                        peakPermille = maxOf(last.peakPermille, m.peakPermille),
                        labels = DetectClass.choices.filter { it in labels },
                    )
                    continue
                }
            }
            grouped.add(m)
        }
        recordings = Recordings(coalesced, grouped, recentNowMs, recentFetchedMs, unsure.sortedByDescending { it.startMs })
    }

    /** Where the computer's detector has looked, its findings stand in for the
     *  camera's: motion it found nothing in (a fan, light changing) goes,
     *  confirmed/kept person & pet clips come in, and borderline clips go to
     *  the returned Unsure list for quick human review. */
    private fun applyAnalysis(motion: MutableList<MotionSpan>): List<ReviewClip> {
        if (cloudAnalysis.isEmpty()) return emptyList()
        val looked = cloudAnalysis.flatMap { it.analyzed }
        val camera = motion.toList()
        motion.removeAll { m -> looked.any { (a, b) -> m.startMs in (a - 1_000)..(b + 1_000) } }
        val unsure = ArrayList<ReviewClip>()
        for (a in cloudAnalysis) {
            for (e in a.events) {
                val eid = e.eventId ?: "${a.bucket}:${e.startMs}"
                val effStatus = when (cloudFeedback[eid]) {
                    "keep" -> "kept"
                    "discard" -> "discarded"
                    else -> e.status
                }
                if (effStatus == "discarded") continue
                val classes = e.labels.map(DetectClass::of).distinct()
                if (effStatus == "unsure") {
                    unsure.add(
                        ReviewClip(
                            eventId = eid,
                            bucket = a.bucket,
                            startMs = e.startMs,
                            endMs = e.endMs,
                            labels = classes,
                            rawLabels = e.labels,
                            objects = e.objects,
                            score = e.score,
                            avgScore = e.avgScore ?: e.score,
                            bbox = e.bbox,
                            status = effStatus,
                        ),
                    )
                } else {
                    val peak = camera.filter { it.startMs <= e.endMs && it.endMs >= e.startMs }.maxOfOrNull { it.peakPermille } ?: 0L
                    motion.add(MotionSpan(e.startMs, e.endMs, peak, classes))
                }
            }
        }
        return unsure
    }

    suspend fun setStorageConfig(config: StorageConfig): Boolean {
        val before = state?.storage
        state = state?.copy(storage = config)
        if (run(ControlMsg.SetStorageConfig(config)) != null) {
            refreshStorageStats()
            refreshCloudUsage()
            return true
        }
        state = state?.copy(storage = before)
        return false
    }

    suspend fun refreshStorageStats() {
        val reply = runCatching { request(ControlMsg.GetStorageStats) }.getOrNull() as? ControlMsg.StorageStatsMsg ?: return
        applyStorageStats(reply.stats)
    }

    private fun applyStorageStats(s: StorageStats) {
        storageStats = s
        state = state?.copy(storageStats = s)
        // Where cloud backups live is the camera's to say; remembered for when it's offline.
        if (s.cloudServer != paired.cloudServer) {
            paired = paired.copy(cloudServer = s.cloudServer)
            onChanged?.invoke(paired)
        }
    }

    suspend fun refreshCloudUsage() {
        val u = withContext(Dispatchers.IO) { runCatching { cloudClient?.fetchUsage() }.getOrNull() }
        if (u != null) cloudUsage = u
    }

    fun pinSegment(startMs: Long, pinned: Boolean) {
        scope.launch { run(ControlMsg.PinSegment(startMs, pinned)) }
    }

    // MARK: thumbnails

    /** Ask for pictures near these times (`urgent`: ahead of earlier wants,
     *  e.g. under a finger). Prefers fast self-hosted cloud `.wbthm` packs
     *  (6–10 thumbnails in one ~8 ms HTTP GET) when available, falling back to
     *  the camera's WebRTC `thumbs` channel for live/local-only segments. */
    fun wantThumbs(times: List<Long>, tolerance: Long, urgent: Boolean = false) {
        val local = ArrayList<Long>()
        val cloudKeys = LinkedHashSet<String>()
        val fastCloud = paired.cloudServer != null
        for (t in times) {
            val key = cloudSegments.firstOrNull { it.startMs <= t + tolerance && it.endMs + tolerance >= t }?.thmKey
            if (fastCloud && key != null) {
                if (key !in fetchedCloudThumbs && key !in inFlightCloudThumbs) cloudKeys.add(key)
                continue
            }
            if (thumbnailsReady && hasLocalCoverage(t, tolerance)) {
                local.add(t)
                continue
            }
            when {
                key != null -> if (key !in fetchedCloudThumbs && key !in inFlightCloudThumbs) cloudKeys.add(key)
                thumbnailsReady -> local.add(t)
            }
        }
        val batchLimit = if (urgent) 4 else 8
        for (key in cloudKeys.take(batchLimit)) {
            inFlightCloudThumbs.add(key)
            scope.launch {
                try {
                    val entries = withContext(Dispatchers.IO) { runCatching { cloudClient?.fetchThumbnails(key) }.getOrNull() }
                    if (!entries.isNullOrEmpty()) {
                        fetchedCloudThumbs.add(key)
                        for (e in entries) {
                            val small = withContext(Dispatchers.Default) { ThumbStore.decodeTile(e.jpeg) } ?: continue
                            thumbs.addCloud(e.wallMs, e.motion, e.jpeg, small)
                        }
                        bumpThumbs()
                    }
                } finally {
                    inFlightCloudThumbs.remove(key)
                }
            }
        }
        if (!thumbnailsReady || local.isEmpty()) return
        val now = System.currentTimeMillis()
        thumbWants = thumbWants.filter { now - it.atMs <= 10_000 }
        val new = local.filter { t -> !thumbs.isAnswered(t) && thumbWants.none { it.t == t } }
        if (new.isEmpty()) return
        val items = new.map { Want(it, tolerance, now) }
        thumbWants = if (urgent) items + thumbWants else thumbWants + items
        if (urgent) {
            val since = now - lastThumbFlushMs
            if (since >= 80L) {
                thumbFlush?.cancel()
                thumbFlush = null
                flushThumbs()
                return
            }
            if (thumbFlush == null) {
                thumbFlush = scope.launch {
                    delay(80L - since)
                    thumbFlush = null
                    flushThumbs()
                }
            }
            return
        }
        if (thumbFlush != null) return
        thumbFlush = scope.launch {
            delay(50)
            thumbFlush = null
            flushThumbs()
        }
    }

    private fun flushThumbs() {
        val p = peer ?: return
        if (!thumbnailsReady || thumbWants.isEmpty()) return
        lastThumbFlushMs = System.currentTimeMillis()
        val batch = thumbWants.take(ThumbReply.MAX_TIMES)
        thumbReq = (thumbReq + 1) and 0xffff_ffffL
        val msg = ControlMsg.Thumbs(thumbReq, batch.map { it.t }, batch.maxOf { it.tolerance })
        // No id: the camera's ack isn't waited for; the pictures are the answer.
        p.send(ControlFrame(msg).encoded().toByteArray())
    }

    private fun onThumb(data: ByteArray) {
        val r = ThumbReply.parse(data) ?: return
        thumbWants = thumbWants.filter { it.t != r.askedMs }
        scope.launch {
            val small = r.jpeg?.let { withContext(Dispatchers.Default) { ThumbStore.decodeTile(it) } }
            thumbs.add(r, small, System.currentTimeMillis())
            bumpThumbs()
        }
    }

    /** Pictures come in bursts (up to 64 in a second): redraw at most every
     *  50 ms, or at once under a scrubbing finger. */
    private fun bumpThumbs() {
        if (scrub != null) {
            thumbBumpJob?.cancel()
            thumbBumpJob = null
            thumbsVersion++
            return
        }
        if (thumbBumpJob != null) return
        thumbBumpJob = scope.launch {
            delay(50)
            thumbBumpJob = null
            thumbsVersion++
        }
    }

    /** The newest picture of this camera on this phone: the last live frame
     *  seen here or the newest recording thumbnail, and its time. */
    val latestPicture: Pair<Bitmap, Long>?
        get() {
            @Suppress("UNUSED_VARIABLE") val v = thumbsVersion
            val thumb = thumbs.newest?.let { it.small to it.wallMs }
            val frame = lastFrame
            return when {
                frame != null && thumb != null -> if (frame.second >= thumb.second) frame else thumb
                else -> frame ?: thumb
            }
        }

    /** Ask for the camera's newest recording thumbnail (camera list). */
    fun wantLatestThumb() {
        val now = System.currentTimeMillis()
        val times = mutableListOf(now)
        // Not recording now: the end of the newest recording instead.
        recordings?.spans?.maxOfOrNull { it.endMs }?.let { if (it + LATEST_TOLERANCE < now) times += it }
        wantThumbs(times, LATEST_TOLERANCE, urgent = true)
    }

    /** Keep what the live view shows now, small, for the camera list. */
    suspend fun keepLastFrame() {
        val img = grabber.snapshot(maxWidth = 480) ?: return
        lastFrame = img to System.currentTimeMillis()
    }

    // MARK: commands

    fun ptz(pan: Int, tilt: Int) {
        scope.launch { run(ControlMsg.Ptz(pan, tilt)) }
    }

    /** Privacy mode: the camera stops watching, listening, recording and
     *  alerting, and turns its lens away. Every viewer hears of it. */
    fun setPrivacy(on: Boolean) {
        val before = state?.privacy
        state = state?.copy(privacy = on) // feels instant; put back if the camera refuses
        if (on) {
            motion = false
            setBoxes(emptyList())
        }
        scope.launch {
            if (run(ControlMsg.SetPrivacy(on)) == null && before != null) state = state?.copy(privacy = before)
        }
    }

    /** Developer mode: SSH into the camera as root with `password` (owner
     *  only; the caller asks for biometrics first). Throws the camera's refusal. */
    suspend fun setDevMode(on: Boolean, password: String?) {
        request(ControlMsg.SetDevMode(on, if (on) password else null))
        refreshState()
    }

    data class UpdateCheck(val current: String, val available: OtaRelease?, val upToDate: Boolean)

    /** Owner only: ask the camera to look for a signed firmware update. */
    suspend fun checkUpdate(): UpdateCheck {
        val r = request(ControlMsg.CheckUpdate, 35_000) as? ControlMsg.UpdateInfo ?: throw CameraError.Camera("Unexpected reply from the camera.")
        return UpdateCheck(r.current, r.available, r.upToDate)
    }

    /** Owner only (the caller asks for biometrics first): download, check,
     *  flash and reboot into a signed release. Progress comes as `otaStatus`. */
    suspend fun startUpdate(tag: String?) {
        otaStatus = OtaStatus.Checking
        try {
            request(ControlMsg.StartUpdate(tag), 15_000)
        } catch (e: Exception) {
            if (otaStatus == OtaStatus.Checking) otaStatus = null
            throw e
        }
    }

    /** Motion tracking: the camera turns to follow what moves. */
    fun setTracking(on: Boolean) {
        val before = state?.tracking
        state = state?.copy(tracking = on)
        scope.launch {
            if (run(ControlMsg.SetTracking(on)) == null) state = state?.copy(tracking = before)
        }
    }

    /** The camera sends an empty list when motion stops; if that is ever
     *  missed, boxes still fade after a few seconds without an update. */
    private fun setBoxes(b: List<MotionBox>) {
        boxesExpiry?.cancel()
        boxesExpiry = null
        if (b != motionBoxes) motionBoxes = b
        if (b.isEmpty()) return
        // The camera repeats unchanged boxes every second.
        boxesExpiry = scope.launch {
            delay(3_000)
            motionBoxes = emptyList()
        }
    }

    fun setNight(m: NightMode) {
        scope.launch { if (run(ControlMsg.Night(m)) != null) state = state?.copy(night = m) }
    }

    private fun hasLocalCoverage(ms: Long, marginMs: Long = 5_000) =
        localSpans.any { ms >= (it.startMs - marginMs).coerceAtLeast(0) && ms <= it.endMs + marginMs }

    private fun hasCloudCoverage(ms: Long, marginMs: Long = 10_000) =
        cloudSegments.any { ms >= (it.startMs - marginMs).coerceAtLeast(0) && ms <= it.endMs + marginMs }

    /** The camera's card has `ms`. Smart retention leaves gaps in the middle of
     *  older days, so never assume `ms >= localOldestMs` is on the card if we
     *  don't see a matching local span (otherwise WebRTC jumps forward to the
     *  next unrelated clip instead of playing this moment from cloud storage). */
    private fun onCard(ms: Long): Boolean {
        if (hasLocalCoverage(ms)) return true
        if (hasCloudCoverage(ms)) return false
        val oldest = storageStats?.localOldestMs ?: return false
        return loadingHistory && ms >= oldest && (historyFrom == 0L || ms < historyFrom)
    }

    /** A tapped alert: open Recordings and play from 3 s before it, from the
     *  camera when it is connected and has it (see [play]); while connecting,
     *  from the cloud if it has it, rather than waiting. */
    fun requestAlertPlayback(alertAtMs: Long) {
        val target = if (alertAtMs > 3_000) alertAtMs - 3_000 else alertAtMs
        DebugLog.info("alerts", "[$name] Alert playback at $target (controlReady=$controlReady)")
        showRecordings = true
        if (controlReady || hasCloudCoverage(target)) {
            pendingAlertPlayMs = null
            scope.launch {
                play(target.toDouble())
                refreshRecordings()
            }
            return
        }
        pendingAlertPlayMs = target
        // Meanwhile the cloud's timeline: an older alert (or an offline
        // camera) can start from there without waiting for the camera.
        scope.launch {
            refreshRecordings()
            if (pendingAlertPlayMs == target && hasCloudCoverage(target)) {
                pendingAlertPlayMs = null
                play(target.toDouble())
            }
        }
    }

    /** Play from `atMs`. From the camera when it is connected and its card has
     *  that moment: the open WebRTC connection streams it, starting in well
     *  under a second. Otherwise from cloud storage, streamed from the nearest
     *  keyframe (about a second over mobile data), which works with the camera
     *  offline and keeps what the card has already overwritten. If the camera
     *  turns it down after all (RAM spool, just evicted), the cloud. */
    /** Testing cloud playback with the camera connected, on a debug build:
     *  `adb shell run-as sh.whitebox.app touch files/prefer-cloud`. */
    private fun preferCloud(): Boolean =
        context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 && File(context.filesDir, "prefer-cloud").exists()

    suspend fun play(atMs: Double) {
        val seq = ++playSeq
        val start = maxOf(0.0, atMs).toLong()
        val speed = playback?.speed ?: playbackSpeed
        val client = cloudClient
        val inCloud = client != null && hasCloudCoverage(start)
        // Prefer the user's fast self-hosted cloud server when it already has
        // the clip (TCP-reliable 30 fps, RAM-cached seeks, zero camera CPU load),
        // automatically falling back to camera WebRTC if cloud fails before start.
        val preferFastCloud = paired.cloudServer != null || preferCloud()

        if (inCloud && (preferFastCloud || !(controlReady && onCard(start)))) {
            DebugLog.info("playback", "[$name] Playing from the cloud at $start (${speed}x)")
            startCloudPlayback(client!!, start, speed, seq)
            return
        }
        cloudFallbackMs = null
        cloudPlayer.stop()
        if (controlReady) {
            playFromCamera(start, speed, seq, allowCloudFallback = true)
            return
        }
        notice = Notice("No recording at that time.", true)
    }

    private fun startCloudPlayback(client: CloudClient, start: Long, speed: Double, seq: Int) {
        cloudFallbackMs = start
        cloudFallbackSeq = seq
        peer?.setSoundOn(false)
        // Pause hidden WebRTC live/playback media while watching from cloud so we
        // don't burn bandwidth, camera CPU, or a second hardware decoder.
        if (controlReady) {
            if (supportsStandby == true && !peerStandby) {
                peerStandby = true
                scope.launch { runCatching { request(ControlMsg.Standby, 3_000) } }
            } else if (mode == Mode.PLAYBACK && !isCloudPlayback) {
                scope.launch { runCatching { request(ControlMsg.Live, 3_000) } }
            }
        }
        setMode(Mode.PLAYBACK, Playback(start.toDouble(), speed, false, System.currentTimeMillis(), buffering = true))
        cloudPlayer.start(client, cloudSegments, start, speed, muted = !audible)
    }

    private suspend fun playFromCamera(start: Long, speed: Double, seq: Int, allowCloudFallback: Boolean) {
        DebugLog.info("playback", "[$name] Playing from the camera at $start (${speed}x)")
        // Switch VideoView onto recVideo before sending Play so the first keyframe
        // renders with zero recomposition delay as soon as it arrives.
        setMode(Mode.PLAYBACK, Playback(start.toDouble(), speed, false, System.currentTimeMillis(), buffering = true))
        try {
            request(ControlMsg.Play(start, speed))
            if (seq != playSeq) return
            peerStandby = false
            peer?.setSoundOn(audible)
            playback = Playback(start.toDouble(), speed, false, System.currentTimeMillis(), buffering = false)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException && e !is TimeoutCancellationException) throw e
            if (seq != playSeq) return
            DebugLog.warn("playback", "[$name] Camera play failed (${e.message}); checking the cloud")
            val client = cloudClient
            if (allowCloudFallback && client != null) {
                // Just uploaded from the camera's RAM spool? Look once more.
                refreshRecordings()
                if (seq != playSeq) return
                if (hasCloudCoverage(start)) {
                    startCloudPlayback(client, start, speed, seq)
                    return
                }
            }
            setMode(Mode.LIVE)
            resumeLiveIfStandby()
            notice = Notice(e.message ?: "Couldn't play that.", true)
        }
    }

    fun playAt(atMs: Double) {
        scope.launch { play(atMs) }
    }

    fun togglePause() {
        val p = playback ?: return
        if (isCloudPlayback) {
            cloudPlayer.pause(!p.paused)
            return
        }
        scope.launch {
            if (run(if (p.paused) ControlMsg.Resume else ControlMsg.Pause) != null) {
                val now = playback ?: return@launch
                val t = System.currentTimeMillis()
                playback = Playback(now.position(t), now.speed, !p.paused, t)
            }
        }
    }

    fun setSpeed(speed: Double) {
        playbackSpeed = speed
        if (mode != Mode.PLAYBACK) return
        if (isCloudPlayback) {
            cloudPlayer.changeSpeed(speed)
            return
        }
        scope.launch {
            if (run(ControlMsg.SetSpeed(speed)) != null) {
                val now = playback ?: return@launch
                val t = System.currentTimeMillis()
                playback = Playback(now.position(t), speed, now.paused, t)
            }
        }
    }

    fun goLive() {
        val seq = ++playSeq
        cloudFallbackMs = null
        if (isCloudPlayback) {
            cloudPlayer.stop()
            setMode(Mode.LIVE)
            resumeLiveIfStandby()
            return
        }
        cloudPlayer.stop()
        scope.launch {
            runCatching { request(ControlMsg.Live) }
            if (seq == playSeq) {
                peerStandby = false
                setMode(Mode.LIVE)
                peer?.setSoundOn(audible)
            }
        }
    }

    private fun setMode(m: Mode, p: Playback? = null) {
        mode = m
        if (m == Mode.PLAYBACK) setBoxes(emptyList())
        playback = if (m == Mode.PLAYBACK) p else null
        peer?.attach(grabber, m == Mode.PLAYBACK)
        peer?.resetStats()
    }

    /** Hold to talk. The caller has asked for the microphone permission. */
    fun talk(on: Boolean) {
        wantsTalk = on
        val p = peer ?: return
        if (!on) {
            if (talking) {
                p.setTalking(false)
                Rtc.talkAudio(context, false)
            }
            talking = false
            return
        }
        if (talking) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            wantsTalk = false
            notice = Notice("Allow the microphone to talk through the camera.", true)
            return
        }
        Rtc.talkAudio(context, true)
        p.setTalking(true)
        talking = true
    }

    /** A still from the shown stream, decoded on this phone. */
    suspend fun snapshot(): Bitmap? = if (isCloudPlayback) cloudPlayer.snapshot() else grabber.snapshot()

    // MARK: devices

    private fun addPending(r: PendingJoin): Boolean {
        if (!isOwner || pendingJoins.any { it.requestId == r.requestId }) return false
        pendingJoins = pendingJoins + r
        return true
    }

    suspend fun listDevices(): Pair<List<DeviceSummary>, String> {
        val d = request(ControlMsg.ListDevices) as? ControlMsg.Devices ?: throw CameraError.Camera("Unexpected reply.")
        if (isOwner) pendingJoins = d.pending
        return d.devices to d.you
    }

    suspend fun createInvite(): Pair<String, Long> {
        val i = request(ControlMsg.CreateInvite) as? ControlMsg.Invite ?: throw CameraError.Camera("Unexpected reply.")
        return i.secret to i.expiresMs
    }

    suspend fun approve(r: PendingJoin, asOwner: Boolean) {
        request(ControlMsg.ApproveJoin(r.requestId, asOwner))
        pendingJoins = pendingJoins.filter { it.requestId != r.requestId }
    }

    suspend fun deny(r: PendingJoin) {
        request(ControlMsg.DenyJoin(r.requestId))
        pendingJoins = pendingJoins.filter { it.requestId != r.requestId }
    }

    suspend fun revoke(deviceId: String) {
        request(ControlMsg.RevokeDevice(deviceId))
    }

    // MARK: name and leaving

    /** Owner only: rename the camera for every device. */
    suspend fun rename(name: String) {
        val n = CameraName.check(name).getOrElse { throw CameraError.Camera(it.message ?: "Use 1 to ${CameraName.MAX} characters.") }
        request(ControlMsg.SetName(n))
        applyName(n)
    }

    /** Rename once connected (right after setup the stream isn't up yet). */
    fun renameWhenConnected(name: String) {
        val n = CameraName.check(name).getOrNull() ?: return
        if (n == paired.camera.name) return
        pendingName = n
        applyName(n)
        if (controlReady) scope.launch { sendPendingName() }
    }

    private suspend fun sendPendingName() {
        val n = pendingName ?: return
        if (!isOwner) {
            pendingName = null
            return
        }
        if (runCatching { request(ControlMsg.SetName(n)) }.isSuccess) pendingName = null
    }

    /** Take this phone off the camera (the camera stops trusting it). */
    suspend fun leave() {
        request(ControlMsg.RevokeDevice(keys.id))
    }

    private fun applyName(n: String) {
        if (n == paired.camera.name) return
        paired = paired.copy(camera = paired.camera.copy(name = n))
        onChanged?.invoke(paired)
    }

    private companion object {
        const val DAY_MS = 86_400_000L

        /** The camera's limit (MAX_THUMB_TOLERANCE_MS). */
        const val LATEST_TOLERANCE = 10 * 60 * 1000L

        fun ptzKey(id: String) = "cameraHasPtz.$id"
    }
}

/** TURN credentials last 24 h; reuse them for 12. */
object IceCache {
    private val mutex = Mutex()
    private val cache = HashMap<String, Pair<List<Ice.Server>, Long>>()

    suspend fun servers(server: String, camera: String, keys: DeviceKeys): List<Ice.Server> = mutex.withLock {
        val key = "$server|$camera"
        cache[key]?.let { (s, until) -> if (until > System.currentTimeMillis()) return@withLock s }
        val s = Ice.servers(server, camera, keys)
        cache[key] = s to System.currentTimeMillis() + 12 * 3_600_000L
        s
    }
}

/** Recording thumbnails from one camera, kept in memory only while its
 *  session lives (never written to disk). */
class ThumbStore {
    class Thumb(val wallMs: Long, val motion: Boolean, val jpeg: ByteArray, val small: Bitmap)

    private val sorted = ArrayList<Thumb>()

    /** Times the camera has answered (with a picture or none). */
    private val answered = HashSet<Long>()
    private val large = ArrayDeque<Pair<Long, Bitmap>>()

    fun isAnswered(t: Long) = t in answered

    val newest: Thumb? get() = sorted.lastOrNull()

    /** A reply arrived (its picture, if any, decoded already). A "none" for a
     *  time in the last two minutes isn't remembered: a picture may still come. */
    fun add(reply: ThumbReply, small: Bitmap?, nowMs: Long) {
        if (reply.jpeg != null || reply.askedMs + 120_000 < nowMs) {
            // Bounded, so a long session doesn't grow it forever.
            if (answered.size >= 2_000) answered.clear()
            answered.add(reply.askedMs)
        }
        val jpeg = reply.jpeg ?: return
        if (small == null) return
        val i = index(reply.wallMs)
        if (i < sorted.size && sorted[i].wallMs == reply.wallMs) return
        sorted.add(i, Thumb(reply.wallMs, reply.motion, jpeg, small))
        // Over capacity: drop what is farthest in time from what just came.
        while (sorted.size > CAPACITY) {
            val far = kotlin.math.abs(sorted.first().wallMs - reply.wallMs) > kotlin.math.abs(sorted.last().wallMs - reply.wallMs)
            sorted.removeAt(if (far) 0 else sorted.size - 1)
        }
    }

    /** First index whose time is ≥ `t`. */
    private fun index(t: Long): Int {
        var lo = 0
        var hi = sorted.size
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (sorted[mid].wallMs < t) lo = mid + 1 else hi = mid
        }
        return lo
    }

    /** A picture decrypted from cloud storage (`.wbthm`). */
    fun addCloud(wallMs: Long, motion: Boolean, jpeg: ByteArray, small: Bitmap) {
        val i = index(wallMs)
        if (i < sorted.size && sorted[i].wallMs == wallMs) return
        sorted.add(i, Thumb(wallMs, motion, jpeg, small))
        while (sorted.size > CAPACITY) {
            val far = kotlin.math.abs(sorted.first().wallMs - wallMs) > kotlin.math.abs(sorted.last().wallMs - wallMs)
            sorted.removeAt(if (far) 0 else sorted.size - 1)
        }
    }

    /** The picture for a motion event: the one taken as motion started
     *  (flagged `motion`) if near `t`, else the nearest. */
    fun eventShot(t: Long, within: Long): Thumb? {
        var i = index((t - within).coerceAtLeast(0))
        var best: Thumb? = null
        while (i < sorted.size && sorted[i].wallMs <= t + within) {
            val th = sorted[i]
            if (th.motion && (best == null || kotlin.math.abs(th.wallMs - t) < kotlin.math.abs(best.wallMs - t))) best = th
            i++
        }
        return best ?: nearest(t, within)
    }

    fun nearest(t: Long, within: Long): Thumb? {
        val i = index(t)
        val best = listOf(i - 1, i).filter { it in sorted.indices }.map { sorted[it] }.minByOrNull { kotlin.math.abs(it.wallMs - t) } ?: return null
        return if (kotlin.math.abs(best.wallMs - t) <= within) best else null
    }

    /** The full picture (640x360) if it is decoded already. */
    @Synchronized
    fun cachedFull(wallMs: Long): Bitmap? = large.firstOrNull { it.first == wallMs }?.second

    /** Decode the full picture (off the main thread); a few are kept. */
    fun full(th: Thumb): Bitmap? {
        cachedFull(th.wallMs)?.let { return it }
        val img = BitmapFactory.decodeByteArray(th.jpeg, 0, th.jpeg.size) ?: return null
        synchronized(this) {
            large.removeAll { it.first == th.wallMs }
            large.addLast(th.wallMs to img)
            if (large.size > 6) large.removeFirst()
        }
        return img
    }

    companion object {
        /** At most this many (~25 KB of JPEG plus a small tile each). */
        const val CAPACITY = 800

        /** A picture as a filmstrip tile (call off the main thread). */
        fun decodeTile(jpeg: ByteArray): Bitmap? {
            val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
            val b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) ?: return null
            return if (b.width <= 240) b else Bitmap.createScaledBitmap(b, 240, 240 * b.height / b.width, true)
        }
    }
}
