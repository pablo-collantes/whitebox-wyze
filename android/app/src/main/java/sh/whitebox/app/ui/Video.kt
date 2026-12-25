// The video surface and what is drawn over it: motion tags, privacy cover,
// the scrub preview, status, badges (the iOS app's VideoView.swift,
// MotionTags.swift and the stage in CameraScreen.swift).
package sh.whitebox.app.ui

import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.automirrored.filled.DirectionsWalk
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import sh.whitebox.app.model.CameraSession
import sh.whitebox.app.model.CameraSession.Mode
import sh.whitebox.app.model.CameraSession.Status
import sh.whitebox.app.webrtc.Peer
import sh.whitebox.app.cloud.CloudVideoView
import sh.whitebox.app.webrtc.Rtc
import sh.whitebox.kit.DetectClass
import sh.whitebox.kit.MotionBox
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** A WebRTC track on a SurfaceViewRenderer. One view shows live or recorded
 *  video and moves between the two tracks, keeping the last picture until the
 *  other track's first frame, so switching never flashes black. */
@Composable
fun VideoView(peer: Peer?, playback: Boolean, fill: Boolean, modifier: Modifier = Modifier) {
    val bound = remember { arrayOfNulls<Any>(2) } // [peer, playback]
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            SurfaceViewRenderer(ctx).apply {
                init(Rtc.egl.eglBaseContext, null)
                setEnableHardwareScaler(true)
            }
        },
        update = { v ->
            v.setScalingType(if (fill) RendererCommon.ScalingType.SCALE_ASPECT_FILL else RendererCommon.ScalingType.SCALE_ASPECT_FIT)
            val was = bound[0] as Peer?
            if (was !== peer) was?.detach(v)
            if (was !== peer || bound[1] != playback) peer?.attach(v, playback)
            bound[0] = peer
            bound[1] = playback
        },
        onRelease = { v ->
            (bound[0] as Peer?)?.detach(v)
            v.release()
        },
    )
}

/** Live and recorded video, and everything drawn over them. Swipe to pan and
 *  tilt; double-tap to fill. */
@Composable
fun VideoStage(
    session: CameraSession,
    tagging: Boolean,
    fill: Boolean,
    onFill: () -> Unit,
    fullscreen: Boolean,
    onFullscreen: (Boolean) -> Unit,
    flash: Boolean,
    takePhoto: () -> Unit,
    inRecordings: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val privacy = session.state?.privacy == true
    val playbackFullscreen = fullscreen && (session.mode == Mode.PLAYBACK || inRecordings)
    val canPtz by rememberUpdatedState(session.mode == Mode.LIVE && session.hasPtz && session.controlReady && !privacy)
    val toggleFill by rememberUpdatedState(onFill)
    var showActivityDrawer by remember { mutableStateOf(false) }
    var controlsVisible by remember { mutableStateOf(true) }
    var isScrubbing by remember { mutableStateOf(false) }
    var lastSelectedClipMs by remember { mutableStateOf<Long?>(null) }

    LaunchedEffect(fullscreen) {
        showActivityDrawer = false
        controlsVisible = true
        isScrubbing = false
    }

    val latestFullscreen by rememberUpdatedState(fullscreen)

    BackHandler(showActivityDrawer) { showActivityDrawer = false }

    Box(
        modifier.background(Color.Black)
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = {
                        if (latestFullscreen && !showActivityDrawer) controlsVisible = !controlsVisible
                    },
                    onDoubleTap = { toggleFill() },
                )
            }
            .pointerInput(session, canPtz) {
                if (!canPtz) return@pointerInput
                var total = Offset.Zero
                detectDragGestures(
                    onDragStart = { total = Offset.Zero },
                    onDragEnd = {
                        // Swipe the picture where you want to look: drag right pans left.
                        val pan = (-total.x / density * 3).toInt()
                        val tilt = (total.y / density * 2).toInt()
                        if (abs(pan) > 40 || abs(tilt) > 40) session.ptz(pan, tilt)
                    },
                ) { change, amount ->
                    change.consume()
                    total += amount
                }
            },
    ) {
        VideoView(session.peer, session.mode == Mode.PLAYBACK, fill, Modifier.fillMaxSize())
        if (session.isCloudPlayback) {
            CloudVideoView(session.cloudPlayer, fill, Modifier.fillMaxSize().background(Color.Black))
            if (session.cloudPlayer.isLoading) {
                Box(Modifier.align(Alignment.Center).clip(CircleShape).background(Color.Black.copy(alpha = 0.45f)).padding(12.dp)) {
                    CircularProgressIndicator(color = Color.White, modifier = Modifier.size(24.dp), strokeWidth = 2.5.dp)
                }
            }
        }
        if (tagging && session.mode == Mode.LIVE && session.status == Status.LIVE && !privacy) {
            MotionTags(session.motionBoxes, fill, Modifier.fillMaxSize())
        }
        AnimatedVisibility(privacy && session.mode == Mode.LIVE && session.status == Status.LIVE, enter = fadeIn(), exit = fadeOut()) {
            PrivacyCover(session)
        }
        session.scrub?.let { ScrubPreview(session, it.timeMs, it.within, fill, showClock = !playbackFullscreen) }
        AnimatedVisibility(session.status != Status.LIVE && !session.isCloudPlayback, enter = fadeIn(), exit = fadeOut()) { StatusOverlay(session) }
        if (flash) Box(Modifier.fillMaxSize().background(Color.White.copy(alpha = 0.6f)))

        val showHud = !fullscreen || (!showActivityDrawer && (controlsVisible || isScrubbing))
        AnimatedVisibility(showHud, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.matchParentSize()) {
            Box(Modifier.fillMaxSize()) {
                Overlays(
                    session = session,
                    fullscreen = fullscreen,
                    playbackFullscreen = playbackFullscreen,
                    onFullscreen = onFullscreen,
                    takePhoto = takePhoto,
                    onOpenActivity = {
                        showActivityDrawer = true
                    },
                    onScrubbingChange = { isScrubbing = it },
                )
            }
        }

        AnimatedVisibility(
            visible = playbackFullscreen && showActivityDrawer,
            enter = fadeIn() + slideInHorizontally { it / 2 },
            exit = fadeOut() + slideOutHorizontally { it / 2 },
            modifier = Modifier.matchParentSize(),
        ) {
            FullscreenActivityDrawer(
                session = session,
                lastSelectedClipMs = lastSelectedClipMs,
                onSelectClip = { startMs ->
                    lastSelectedClipMs = startMs
                    val rec = session.recordings
                    val spanStart = rec?.spans?.firstOrNull { it.startMs - 3_000 <= startMs && startMs <= it.endMs + 3_000 }?.startMs
                    val target = max(spanStart ?: 0L, startMs - TL.CLIP_PREROLL.toLong()).toDouble()
                    session.playAt(target)
                    showActivityDrawer = false
                },
                onJumpToTime = { timeMs ->
                    lastSelectedClipMs = null
                    session.playAt(timeMs.toDouble())
                    showActivityDrawer = false
                },
                onDismiss = {
                    showActivityDrawer = false
                    controlsVisible = false
                },
                onCloseButton = {
                    showActivityDrawer = false
                    controlsVisible = true
                },
            )
        }
    }
}

@Composable
private fun BoxScope.Overlays(
    session: CameraSession,
    fullscreen: Boolean,
    playbackFullscreen: Boolean,
    onFullscreen: (Boolean) -> Unit,
    takePhoto: () -> Unit,
    onOpenActivity: () -> Unit,
    onScrubbingChange: (Boolean) -> Unit,
) {
    if (playbackFullscreen) {
        // Soft edge gradients so top controls and bottom scrubber stay readable over any footage.
        Box(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().height(76.dp)
                .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.68f), Color.Transparent))),
        )
        Box(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(112.dp)
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f)))),
        )
    }

    val cutoutPad = if (fullscreen) Modifier.windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)) else Modifier
    Column(Modifier.matchParentSize().then(cutoutPad).padding(horizontal = if (fullscreen) 14.dp else 10.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (fullscreen) {
                OverlayButton(Icons.Filled.Close, "Close") { onFullscreen(false) }
                Spacer(Modifier.width(8.dp))
            }
            ModeBadge(
                session = session,
                interactiveFullscreen = playbackFullscreen,
                onClick = if (playbackFullscreen) onOpenActivity else null,
            )
            Spacer(Modifier.weight(1f))
            AnimatedVisibility(session.mode == Mode.LIVE && session.motion, enter = scaleIn() + fadeIn(), exit = scaleOut() + fadeOut()) {
                Capsule(Motion.copy(alpha = 0.9f)) {
                    Icon(Icons.AutoMirrored.Filled.DirectionsWalk, null, tint = Color.Black, modifier = Modifier.size(14.dp))
                    Text("Motion", color = Color.Black, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            if (fullscreen) {
                Spacer(Modifier.width(8.dp))
                OverlayButton(Icons.Filled.PhotoCamera, "Take photo", takePhoto)
            }
        }
        Spacer(Modifier.weight(1f))
        if (playbackFullscreen) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 2.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Bottom-left: Pause / Play button.
                val p = session.playback
                val isPlayback = session.mode == Mode.PLAYBACK && p != null
                val paused = !isPlayback || p!!.paused
                Box(
                    Modifier
                        .padding(bottom = 6.dp)
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.6f))
                        .border(1.dp, Color.White.copy(alpha = 0.2f), CircleShape)
                        .clickable {
                            if (isPlayback) {
                                session.togglePause()
                            } else {
                                val rec = session.recordings
                                val target = rec?.spans?.lastOrNull()?.let { max(it.startMs, it.endMs - 10_000L) }
                                if (target != null) session.playAt(target.toDouble())
                            }
                        }
                        .semantics { contentDescription = if (paused) "Play" else "Pause" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (paused) Icons.Filled.PlayArrow else Icons.Filled.Pause,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(24.dp),
                    )
                }

                // Bottom-center: iOS-style fixed-center-bar moving timeline scrubber.
                FullscreenTimelineScrubber(
                    session = session,
                    onScrubbingChange = onScrubbingChange,
                    modifier = Modifier.weight(1f),
                )

                // Bottom-right: playback speed + mute/unmute.
                Row(
                    Modifier.padding(bottom = 11.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (isPlayback) {
                        val speed = p!!.speed
                        var speedOpen by remember { mutableStateOf(false) }
                        Box {
                            Box(
                                Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(if (speed > 1.0) Accent.copy(alpha = 0.75f) else Color.Black.copy(alpha = 0.45f))
                                    .clickable { speedOpen = true }
                                    .semantics { contentDescription = "Playback speed ${speed.toInt()} times" },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("${speed.toInt()}×", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White)
                            }
                            DropdownMenu(speedOpen, { speedOpen = false }) {
                                for (s in TL.speeds) {
                                    DropdownMenuItem({ Text("${s.toInt()}×") }, { speedOpen = false; session.setSpeed(s) })
                                }
                            }
                        }
                    }
                    OverlayButton(if (session.soundOn) Icons.AutoMirrored.Filled.VolumeUp else Icons.AutoMirrored.Filled.VolumeOff, if (session.soundOn) "Mute" else "Unmute") {
                        session.setSound(!session.soundOn)
                    }
                }
            }
        } else {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val v = session.viewers
                if (v != null && v.live + v.playback > 1) {
                    Capsule(Color.Black.copy(alpha = 0.45f)) {
                        Icon(Icons.Outlined.Visibility, "${v.live + v.playback} viewers", modifier = Modifier.size(12.dp))
                        Text("${v.live + v.playback}", fontSize = 11.sp, fontWeight = FontWeight.Medium)
                    }
                }
                Spacer(Modifier.weight(1f))
                OverlayButton(if (session.soundOn) Icons.AutoMirrored.Filled.VolumeUp else Icons.AutoMirrored.Filled.VolumeOff, if (session.soundOn) "Mute" else "Unmute") {
                    session.setSound(!session.soundOn)
                }
                if (!fullscreen) OverlayButton(Icons.Filled.Fullscreen, "Full screen") { onFullscreen(true) }
            }
        }
    }
}

@Composable
private fun ModeBadge(
    session: CameraSession,
    interactiveFullscreen: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    if (session.status != Status.LIVE && !session.isCloudPlayback && !interactiveFullscreen) return
    val context = LocalContext.current
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(500)
            value = System.currentTimeMillis()
        }
    }
    fun formatPlaybackTime(ms: Double): String =
        if (interactiveFullscreen && !DateUtils.isToday(ms.toLong())) {
            "${Fmt.day(ms.toLong())} · ${Fmt.clock(context, ms)}"
        } else {
            Fmt.clock(context, ms)
        }
    val clickMod = if (onClick != null) {
        Modifier
            .clip(RoundedCornerShape(50))
            .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .semantics { contentDescription = "Open recording days and activity menu" }
    } else {
        Modifier
    }
    val scrubT = session.scrub?.timeMs
    Capsule(color = Color.Black.copy(alpha = if (interactiveFullscreen) 0.62f else 0.5f), modifier = clickMod) {
        when {
            scrubT != null -> {
                Icon(if (session.isCloudPlayback) Icons.Filled.Cloud else Icons.Filled.History, null, modifier = Modifier.size(13.dp))
                Text(formatPlaybackTime(scrubT), fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            session.mode == Mode.LIVE && session.state?.privacy == true -> {
                Icon(Icons.Filled.VisibilityOff, null, modifier = Modifier.size(13.dp))
                Text("PRIVATE", fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            session.mode == Mode.LIVE -> {
                Box(Modifier.size(7.dp).clip(CircleShape).background(Color.Red))
                Text("LIVE", fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            // Playing from cloud storage, not the camera.
            session.isCloudPlayback -> {
                Icon(Icons.Filled.Cloud, null, modifier = Modifier.size(13.dp))
                Text(session.playback?.let { formatPlaybackTime(it.position(now)) } ?: "Cloud", fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            else -> {
                Icon(Icons.Filled.History, null, modifier = Modifier.size(13.dp))
                Text(session.playback?.let { formatPlaybackTime(it.position(now)) } ?: "Playback", fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
        }
        if (onClick != null) {
            Icon(Icons.Filled.KeyboardArrowDown, null, tint = Color.White.copy(alpha = 0.8f), modifier = Modifier.size(15.dp))
        }
    }
}

@Composable
private fun StatusOverlay(session: CameraSession) {
    Column(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)),
        verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        when (session.status) {
            Status.OFFLINE -> Icon(Icons.Outlined.WifiOff, null, modifier = Modifier.size(28.dp))
            Status.FAILED -> Icon(Icons.Outlined.Warning, null, modifier = Modifier.size(28.dp))
            else -> CircularProgressIndicator(color = Color.White, modifier = Modifier.size(28.dp), strokeWidth = 2.5.dp)
        }
        session.message?.let {
            Text(it, fontSize = 13.sp, textAlign = TextAlign.Center, color = Color.White.copy(alpha = 0.85f), modifier = Modifier.padding(horizontal = 32.dp))
        }
        if (session.status == Status.FAILED || session.status == Status.OFFLINE) {
            OutlinedButton(onClick = { session.retryNow() }) { Text("Retry") }
        }
    }
}

/** Over the live picture while privacy mode is on. */
@Composable
private fun PrivacyCover(session: CameraSession) {
    Column(
        Modifier.fillMaxSize().background(Color.Black),
        verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(Icons.Filled.VisibilityOff, null, modifier = Modifier.size(30.dp))
        Text("Privacy Mode", fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
        Text(
            "The camera isn't watching, listening, recording or sending alerts.",
            fontSize = 13.sp, textAlign = TextAlign.Center, color = Color.White.copy(alpha = 0.75f), modifier = Modifier.padding(horizontal = 32.dp),
        )
        OutlinedButton(onClick = { session.setPrivacy(false) }) { Text("Turn Off", color = Color.White) }
    }
}

/** The picture nearest the time under a finger scrubbing the filmstrip: its
 *  tile at once, then the full picture once it is decoded (off the main
 *  thread, so scrubbing stays smooth). */
@Composable
private fun ScrubPreview(session: CameraSession, timeMs: Double, within: Double, fill: Boolean, showClock: Boolean = true) {
    val context = LocalContext.current
    @Suppress("UNUSED_VARIABLE") val version = session.thumbsVersion
    val t = maxOf(0.0, timeMs).toLong()
    val th = session.thumbs.nearest(t, within.toLong())
        ?: session.thumbs.nearest(t, maxOf(within * 4, 120_000.0).toLong())
    val full by produceState(th?.let { session.thumbs.cachedFull(it.wallMs) }, th?.wallMs) {
        if (th != null && value == null) value = withContext(Dispatchers.Default) { session.thumbs.full(th) }
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val img = full ?: th?.small
        if (img != null) {
            Image(img.asImageBitmap(), null, contentScale = if (fill) ContentScale.Crop else ContentScale.Fit, modifier = Modifier.fillMaxSize())
        } else {
            CircularProgressIndicator(Modifier.align(Alignment.Center))
        }
        if (showClock) {
            Text(
                Fmt.clock(context, timeMs), fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp).clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
    }
}

/** Motion tagging: a box around each moving thing, drawn over the live
 *  picture. The camera finds the boxes (in fractions of its full 16:9 frame);
 *  this maps them onto the picture as it is shown, letterboxed (fit) or
 *  cropped (fill). */
@Composable
fun MotionTags(boxes: List<MotionBox>, fill: Boolean, modifier: Modifier = Modifier, aspect: Float = 16f / 9f) {
    val measurer = rememberTextMeasurer()
    val style = TextStyle(color = Color.Black, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    Canvas(modifier) {
        val video = videoRect(size, aspect, fill)
        val pad = 4.dp.toPx()
        clipRect(0f, 0f, size.width, size.height) {
            for (b in boxes.take(4)) {
                val tint = tagColor(b.label)
                val r = Rect(
                    video.left + b.x.toFloat() * video.width - pad, video.top + b.y.toFloat() * video.height - pad,
                    video.left + (b.x + b.w).toFloat() * video.width + pad, video.top + (b.y + b.h).toFloat() * video.height + pad,
                )
                drawRoundRect(Color.Black.copy(alpha = 0.4f), r.topLeft, r.size, CornerRadius(4.dp.toPx()), style = Stroke(3.5.dp.toPx()))
                drawRoundRect(tint, r.topLeft, r.size, CornerRadius(4.dp.toPx()), style = Stroke(2.dp.toPx()))
                // What it is, and how sure the camera is.
                val label = b.label?.takeIf { it != DetectClass.UNKNOWN } ?: continue
                val text = label.title + (b.score?.let { " ${(it * 100).roundToInt()}%" } ?: "")
                val laid = measurer.measure(text, style)
                val at = Offset(r.left + 2.dp.toPx(), r.top + 2.dp.toPx())
                val chip = Size(laid.size.width + 10.dp.toPx(), laid.size.height + 2.dp.toPx())
                drawRoundRect(tint, at, chip, CornerRadius(3.dp.toPx()))
                drawText(laid, topLeft = Offset(at.x + 5.dp.toPx(), at.y + 1.dp.toPx()))
            }
        }
    }
}

/** A box's color: green for a person (or just motion), orange for a pet, blue for a vehicle. */
fun tagColor(label: DetectClass?): Color = when (label) {
    DetectClass.PET -> Motion
    DetectClass.VEHICLE -> Color(0xFF4DBFFF)
    else -> Tag
}

/** Where a picture of `aspect` lands in `size`: centred, fitted or filling. */
fun videoRect(size: Size, aspect: Float, fill: Boolean): Rect {
    if (size.width <= 0 || size.height <= 0) return Rect.Zero
    val wider = size.width / size.height > aspect
    // Fit: the limiting side is the shorter one; fill: the other.
    val byHeight = wider != fill
    val w = if (byHeight) size.height * aspect else size.width
    val h = if (byHeight) size.height else size.width / aspect
    return Rect(Offset((size.width - w) / 2, (size.height - h) / 2), Size(w, h))
}
