// Everything on the camera's card: a timeline of pictures under a playhead,
// playback controls, and the motion events (the iOS app's RecordingsPanel.swift,
// which shows the last 24 hours).
package sh.whitebox.app.ui

import android.text.format.DateUtils
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DirectionsWalk
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Forward30
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Pets
import androidx.compose.material.icons.filled.QuestionMark
import androidx.compose.material.icons.filled.Replay30
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import sh.whitebox.app.model.CameraSession
import sh.whitebox.app.model.CameraSession.Mode
import sh.whitebox.app.model.CameraSession.Status
import sh.whitebox.app.model.ThumbStore
import sh.whitebox.kit.DetectClass
import sh.whitebox.kit.MotionSpan
import sh.whitebox.kit.ThumbReply
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A motion event picked in the list: the timeline moves there and plays it. */
private class TimelineFocus(val startMs: Double)

internal enum class ClipFilter { ALL, DETECTED, UNSURE }

internal val UnsureTint = Color(0xFFFFB340)
internal val KeepGreen = Color(0xFF30D158)
internal val DiscardRed = Color(0xFFFF6961)

@Composable
fun RecordingsPanel(session: CameraSession) {
    val rec = session.recordings
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    var focus by remember { mutableStateOf<TimelineFocus?>(null) }
    var filter by remember { mutableStateOf(ClipFilter.ALL) }
    var reviewing by remember { mutableStateOf<CameraSession.ReviewClip?>(null) }
    var activeClipStartMs by remember { mutableStateOf<Long?>(null) }
    // Keep reviewing in sync if the clip was kept/discarded.
    val activeReview = reviewing?.let { r -> rec?.unsure?.firstOrNull { it.eventId == r.eventId } }

    // Collapsible scrubber state: scrolling up on motion history collapses the
    // scrubber smoothly; scrolling back to the top of the day or clicking a
    // motion activity smoothly expands the scrubber again.
    var scrubberFullHeightPx by remember { mutableIntStateOf(0) }
    var collapsePx by remember { mutableFloatStateOf(0f) }
    var snapJob by remember { mutableStateOf<Job?>(null) }
    val motionListState = rememberLazyListState()
    val dayListState = rememberLazyListState()
    var dayStripWidthPx by remember { mutableIntStateOf(0) }
    var didInitialDayScroll by remember { mutableStateOf(false) }

    fun animateCollapseTo(target: Float) {
        snapJob?.cancel()
        val maxC = scrubberFullHeightPx.toFloat()
        val clamped = target.coerceIn(0f, maxC)
        if (abs(collapsePx - clamped) < 0.5f) {
            collapsePx = clamped
            return
        }
        snapJob = scope.launch {
            animate(
                initialValue = collapsePx,
                targetValue = clamped,
                animationSpec = spring(stiffness = Spring.StiffnessMediumLow, dampingRatio = Spring.DampingRatioNoBouncy),
            ) { value, _ -> collapsePx = value }
        }
    }

    fun expandScrubber() = animateCollapseTo(0f)

    val nestedScrollConnection = remember(motionListState) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                val maxC = scrubberFullHeightPx.toFloat()
                if (maxC <= 0f) return Offset.Zero
                val dy = available.y
                if (dy < 0f && collapsePx < maxC) {
                    // Dragging upward on motion history -> collapse scrubber first.
                    snapJob?.cancel()
                    val prev = collapsePx
                    val next = (prev - dy).coerceIn(0f, maxC)
                    collapsePx = next
                    return Offset(0f, -(next - prev))
                }
                if (dy > 0f && collapsePx > 0f && motionListState.firstVisibleItemIndex == 0 && motionListState.firstVisibleItemScrollOffset == 0) {
                    // At the top of the day -> expand scrubber before pull-to-refresh runs.
                    snapJob?.cancel()
                    val prev = collapsePx
                    val next = (prev - dy).coerceIn(0f, maxC)
                    collapsePx = next
                    return Offset(0f, prev - next)
                }
                return Offset.Zero
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                val maxC = scrubberFullHeightPx.toFloat()
                if (maxC <= 0f) return Offset.Zero
                val dy = available.y
                if (dy > 0f && collapsePx > 0f) {
                    // Reached top of the day mid-gesture -> seamlessly expand scrubber.
                    snapJob?.cancel()
                    val prev = collapsePx
                    val next = (prev - dy).coerceIn(0f, maxC)
                    collapsePx = next
                    return Offset(0f, prev - next)
                }
                return Offset.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                val maxC = scrubberFullHeightPx.toFloat()
                if (maxC <= 0f) return Velocity.Zero
                if (collapsePx in 1f..(maxC - 1f)) {
                    val target = when {
                        available.y < -350f -> maxC
                        available.y > 350f -> 0f
                        collapsePx > maxC * 0.45f -> maxC
                        else -> 0f
                    }
                    animateCollapseTo(target)
                }
                return Velocity.Zero
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        when {
            rec != null -> {
                val currentPlayMs = if (session.mode == Mode.PLAYBACK && session.playback != null) {
                    session.playback!!.position(System.currentTimeMillis()).toLong()
                } else {
                    activeClipStartMs
                }
                val currentPlayDayKey = currentPlayMs?.let(::dayStartMs)
                val days = remember(rec, session.cloudSegments, currentPlayDayKey) {
                    buildRecordedDays(rec, session.cloudSegments, currentPlayDayKey)
                }
                val monthGroups = remember(days) { buildMonthGroups(days) }
                val initialDayKey = remember(days.isNotEmpty()) {
                    val matched = if (currentPlayDayKey != null) days.firstOrNull { it.key == currentPlayDayKey } else null
                    (matched ?: days.lastOrNull())?.key
                }
                var selectedDayKey by remember(initialDayKey) { mutableStateOf(initialDayKey) }
                val selectedDayIndex = days.indexOfFirst { it.key == selectedDayKey }.takeIf { it >= 0 } ?: days.lastIndex.coerceAtLeast(0)
                val selectedDay = days.getOrNull(selectedDayIndex)

                LaunchedEffect(days.size, dayStripWidthPx) {
                    if (didInitialDayScroll || days.isEmpty() || dayStripWidthPx <= 0) return@LaunchedEffect
                    didInitialDayScroll = true
                    val bubblePx = with(density) { 38.dp.roundToPx() }
                    val offset = -((dayStripWidthPx - bubblePx) / 2).coerceAtLeast(0)
                    dayListState.scrollToItem(selectedDayIndex, offset)
                }

                // Collapsible scrubber section (TimelineBar + PlaybackControls).
                // Stays mounted so TimelineState & focus handling persist while collapsed.
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clipToBounds()
                        .layout { measurable, constraints ->
                            val placeable = measurable.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
                            val fullH = placeable.height
                            if (scrubberFullHeightPx != fullH && fullH > 0) {
                                scrubberFullHeightPx = fullH
                                if (collapsePx > fullH.toFloat()) collapsePx = fullH.toFloat()
                            }
                            val visibleH = (fullH - collapsePx.roundToInt()).coerceIn(0, fullH)
                            layout(placeable.width, visibleH) {
                                placeable.placeRelativeWithLayer(0, -(fullH - visibleH) / 2) {
                                    alpha = if (fullH > 0) (visibleH.toFloat() / fullH.toFloat()).coerceIn(0f, 1f) else 1f
                                }
                            }
                        },
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        TimelineBar(session, rec, focus, Modifier.padding(top = 6.dp))
                        Spacer(Modifier.height(4.dp))
                        PlaybackControls(session)
                        Spacer(Modifier.height(6.dp))
                    }
                }

                if (activeReview != null) {
                    UnsureReviewBar(
                        clip = activeReview,
                        onKeep = {
                            session.reviewClip(activeReview, keep = true)
                            reviewing = null
                        },
                        onDiscard = {
                            session.reviewClip(activeReview, keep = false)
                            reviewing = null
                        },
                        onClose = { reviewing = null },
                    )
                    Spacer(Modifier.height(6.dp))
                }

                val collapseFraction = if (scrubberFullHeightPx > 0) (collapsePx / scrubberFullHeightPx).coerceIn(0f, 1f) else 0f
                val dayUnsureCount = remember(rec, selectedDay) {
                    if (selectedDay == null) rec.unsure.size
                    else rec.unsure.count { it.startMs >= selectedDay.startMs && it.startMs < selectedDay.endMs }
                }

                // Expandable Motion History area with sticky-month calendar day strip.
                Column(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp))
                        .background(Color(0xFF0E0E10))
                        .border(
                            1.dp,
                            Color(0xFF232328),
                            RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
                        ),
                ) {
                    // Draggable header: handle pill + sticky-month day bubble strip + filters.
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .draggable(
                                orientation = Orientation.Vertical,
                                state = rememberDraggableState { dy ->
                                    val maxC = scrubberFullHeightPx.toFloat()
                                    if (maxC <= 0f) return@rememberDraggableState
                                    snapJob?.cancel()
                                    collapsePx = (collapsePx - dy).coerceIn(0f, maxC)
                                },
                                onDragStopped = { velocity ->
                                    val maxC = scrubberFullHeightPx.toFloat()
                                    if (maxC <= 0f) return@draggable
                                    val target = when {
                                        velocity < -350f -> maxC
                                        velocity > 350f -> 0f
                                        collapsePx > maxC * 0.45f -> maxC
                                        else -> 0f
                                    }
                                    animateCollapseTo(target)
                                },
                            ),
                    ) {
                        // Subtle sheet drag handle.
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (collapseFraction > 0.5f) expandScrubber()
                                    else animateCollapseTo(scrubberFullHeightPx.toFloat())
                                }
                                .padding(top = 8.dp, bottom = 2.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                Modifier
                                    .size(width = 34.dp, height = 4.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(Color(0xFF3F3F46)),
                            )
                        }

                        if (days.isNotEmpty()) {
                            CalendarDayStrip(
                                days = days,
                                monthGroups = monthGroups,
                                selectedIndex = selectedDayIndex,
                                listState = dayListState,
                                onMeasuredWidth = { dayStripWidthPx = it },
                                horizontalPadding = 16.dp,
                                onSelectDay = { idx ->
                                    selectedDayKey = days[idx].key
                                    scope.launch {
                                        val bubblePx = with(density) { 38.dp.roundToPx() }
                                        val offset = -((dayStripWidthPx - bubblePx) / 2).coerceAtLeast(0)
                                        dayListState.animateScrollToItem(idx, offset)
                                        motionListState.scrollToItem(0)
                                    }
                                },
                                trailing = {
                                    if (collapseFraction > 0.45f) {
                                        Row(
                                            Modifier
                                                .clip(RoundedCornerShape(50))
                                                .background(Color(0xFF1C1C20))
                                                .border(1.dp, Color(0xFF2E2E36), RoundedCornerShape(50))
                                                .clickable { expandScrubber() }
                                                .padding(horizontal = 8.dp, vertical = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                                        ) {
                                            Text("Scrubber", fontSize = 11.sp, fontWeight = FontWeight.Medium, color = Color(0xFFD4D4D8))
                                            Icon(Icons.Filled.KeyboardArrowDown, "Expand scrubber", tint = Color(0xFFD4D4D8), modifier = Modifier.size(14.dp))
                                        }
                                    } else if (selectedDay != null) {
                                        Text(
                                            Fmt.dayHeading(selectedDay.startMs),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = Secondary,
                                            modifier = Modifier.padding(end = 4.dp),
                                        )
                                    }
                                },
                            )
                        }

                        Spacer(Modifier.height(2.dp))
                        ClipFilterRow(
                            filter = filter,
                            unsureCount = dayUnsureCount,
                            onSelect = { filter = it },
                        )
                        Spacer(Modifier.height(8.dp))
                        HorizontalDivider(color = Color(0xFF232328), thickness = 1.dp)
                    }

                    MotionList(
                        session = session,
                        rec = rec,
                        selectedDay = selectedDay,
                        filter = filter,
                        activeClipStartMs = activeClipStartMs,
                        listState = motionListState,
                        nestedScrollConnection = nestedScrollConnection,
                        onSelectMotion = {
                            reviewing = null
                            activeClipStartMs = it.startMs
                            expandScrubber()
                            focus = TimelineFocus(it.startMs.toDouble())
                        },
                        onSelectUnsure = {
                            reviewing = it
                            activeClipStartMs = it.startMs
                            expandScrubber()
                            focus = TimelineFocus(it.startMs.toDouble())
                        },
                        onJumpToDayTime = { timeMs ->
                            reviewing = null
                            activeClipStartMs = null
                            expandScrubber()
                            focus = TimelineFocus(timeMs.toDouble())
                        },
                        onJumpToUnsureDay = { unsureDayStart ->
                            val idx = days.indexOfFirst { it.key == unsureDayStart }
                            if (idx >= 0) {
                                selectedDayKey = days[idx].key
                                scope.launch {
                                    val bubblePx = with(density) { 38.dp.roundToPx() }
                                    val offset = -((dayStripWidthPx - bubblePx) / 2).coerceAtLeast(0)
                                    dayListState.animateScrollToItem(idx, offset)
                                    motionListState.scrollToItem(0)
                                }
                            }
                        },
                        onReview = { clip, keep ->
                            session.reviewClip(clip, keep)
                            if (reviewing?.eventId == clip.eventId) reviewing = null
                        },
                        modifier = Modifier.fillMaxWidth().weight(1f),
                    )
                }
            }
            session.status == Status.LIVE -> Box(Modifier.fillMaxWidth().padding(top = 40.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            else -> Column(Modifier.fillMaxWidth().padding(top = 40.dp, start = 24.dp, end = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Outlined.Movie, null, tint = Secondary, modifier = Modifier.size(36.dp))
                Text("Recordings", fontWeight = FontWeight.Bold, fontSize = 20.sp, modifier = Modifier.padding(top = 8.dp))
                Text("No cloud recordings yet. Connect to the camera to see what is on its card.", color = Secondary, textAlign = TextAlign.Center)
            }
        }
    }
}

@Composable
private fun ClipFilterRow(filter: ClipFilter, unsureCount: Int, onSelect: (ClipFilter) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Chip("All", filter == ClipFilter.ALL, Modifier.weight(1f)) { onSelect(ClipFilter.ALL) }
        Chip("People & Pets", filter == ClipFilter.DETECTED, Modifier.weight(1.2f)) { onSelect(ClipFilter.DETECTED) }
        val unsureLabel = if (unsureCount > 0) "Unsure ($unsureCount)" else "Unsure"
        Chip(
            unsureLabel,
            filter == ClipFilter.UNSURE,
            Modifier.weight(1.1f),
            onColor = UnsureTint.copy(alpha = 0.35f),
        ) { onSelect(ClipFilter.UNSURE) }
    }
}

@Composable
private fun UnsureReviewBar(
    clip: CameraSession.ReviewClip,
    onKeep: () -> Unit,
    onDiscard: () -> Unit,
    onClose: () -> Unit,
) {
    val label = clip.labels.firstOrNull { it != DetectClass.UNKNOWN }?.title ?: "Motion"
    val pct = (clip.score * 100).toInt().coerceIn(0, 100)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(UnsureTint.copy(alpha = 0.14f))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text("Review Unsure · $label ($pct%)", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = UnsureTint)
            Text("Scrub above, then keep or discard to train future clips.", fontSize = 11.sp, color = Secondary)
        }
        Button(
            onClick = onKeep,
            colors = ButtonDefaults.buttonColors(containerColor = KeepGreen, contentColor = Color.Black),
            modifier = Modifier.height(34.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 0.dp),
        ) {
            Icon(Icons.Filled.Check, null, Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text("Keep", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
        OutlinedButton(
            onClick = onDiscard,
            modifier = Modifier.height(34.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 0.dp),
        ) {
            Icon(Icons.Filled.Close, null, tint = DiscardRed, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text("Discard", fontSize = 12.sp, color = DiscardRed)
        }
        IconButton(onClick = onClose, modifier = Modifier.size(28.dp)) {
            Icon(Icons.Filled.Close, "Dismiss review", tint = Secondary, modifier = Modifier.size(16.dp))
        }
    }
}

/** Timeline constants (iOS points become dp). */
internal object TL {
    val presets = listOf("24h" to 86_400_000.0, "6h" to 21_600_000.0, "1h" to 3_600_000.0, "10m" to 600_000.0, "2m" to 120_000.0)
    val speeds = listOf(1.0, 2.0, 4.0, 8.0)
    const val DAY = 86_400_000.0
    const val MIN_SPAN = 60_000.0

    /** At or below this span, the ticks show seconds. */
    const val FINE_SPAN = 300_000.0

    /** A clip picked from the list starts this much before its motion. */
    const val CLIP_PREROLL = 3_000.0

    /** Narrowest tile (a tile is between this and twice it). */
    val tileWidth = 52.dp
    val stripHeight = 54.dp
    val laneHeight = 5.dp

    /** Room above the strip for the playhead's handle. */
    val top = 8.dp

    /** A drag starting this close to the playhead moves it; elsewhere it moves the range. */
    val grab = 26.dp

    /** While the range follows now, this much of it lies ahead of now. */
    const val LEAD = 0.04

    /** The camera takes a picture every 10 s: no grid finer than that. */
    const val FINEST = 10_000.0

    /** An event's picture, uncropped (16:9) and as tall as the strip. */
    val cardWidth = stripHeight * 16 / 9

    /** Least room between two event pictures. */
    val cardGap = 4.dp

    /** People, pets and vehicles before plain motion, then newest first. */
    val cardOrder = compareByDescending<MotionSpan> { m -> m.labels.any { it != DetectClass.UNKNOWN } }.thenByDescending { it.startMs }

    /** Tile duration for a zoom: the finest 10 s × 2ⁿ grid whose tiles are at least `tileWidth` wide. */
    fun slot(span: Double, tilePx: Float, widthPx: Float): Double {
        val target = span * (tilePx / max(widthPx, 1f))
        var slot = FINEST
        while (slot < target) slot *= 2
        return slot
    }
}

private data class Window(val from: Double, val to: Double) {
    operator fun contains(t: Double) = t in from..to
    val mid get() = (from + to) / 2
}

private class TimelineState {
    var span by mutableDoubleStateOf(3_600_000.0)

    /** Where the range ends once swiped; null: it ends just after now. */
    var end by mutableStateOf<Double?>(null)

    /** The playhead while a finger holds it. */
    var scrubbing by mutableStateOf<Double?>(null)

    /** The playhead after lifting, until playback starts there. */
    var held by mutableStateOf<Double?>(null)

    /** Bumped per play: only the newest clears `held`. */
    var playSeq = 0

    /** The range shown: where it was swiped to, else ending just after now.
     *  It goes back as far as `floor` (the oldest recording, or a day ago). */
    fun window(now: Double, floor: Double): Window {
        val latest = now + span * TL.LEAD
        val to = min(max(end ?: latest, floor + span), latest)
        return Window(to - span, to)
    }

    /** Frame `t` at this zoom, a little left of centre so playback has room ahead. */
    fun focusOn(t: Double, now: Double, floor: Double) {
        val target = t + span * 0.65
        end = if (target >= now + span * TL.LEAD * 0.5) null else min(max(target, floor + span), now + span * TL.LEAD)
    }

    /** A range following now keeps following it; a swiped one keeps its anchor in place. */
    fun rescale(newSpan: Double, startSpan: Double, startEnd: Double?, win: Window, head: Double) {
        span = newSpan
        if (startEnd == null) return
        val anchor = if (head in win) head else win.mid
        end = anchor + (startEnd - anchor) * newSpan / startSpan
    }
}

/** The recordings timeline: pictures side by side along time, and a playhead
 *  at what the video shows. Drag the playhead to look through the recordings
 *  (the video shows the picture under it) and lift to play from there; tap a
 *  moment to play it; swipe anywhere else to move the range; pinch to zoom.
 *  Until it is swiped, the range ends at now and moves with it. Motion shows
 *  as thin marks, or as shading where there is a lot of it. Pictures come
 *  from a grid per zoom level (10 s × 2ⁿ per tile), so panning reuses them and
 *  zooming in asks only for the times between. */
@Composable
private fun TimelineBar(session: CameraSession, rec: CameraSession.Recordings, focus: TimelineFocus?, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val st = remember { TimelineState() }
    val playing = session.mode == Mode.PLAYBACK && session.playback?.paused != true && st.scrubbing == null && st.held == null
    var wall by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(playing) {
        while (true) {
            wall = System.currentTimeMillis()
            delay(if (playing) 33 else 1_000)
        }
    }
    var widthPx by remember { mutableFloatStateOf(1f) }
    val tilePx = with(density) { TL.tileWidth.toPx() }
    fun nowAt(w: Long) = rec.nowMs + (w - rec.fetchedMs).toDouble()

    /** How far back the timeline goes: the oldest recording, and at least a day. */
    fun floorAt(now: Double) = min(now - TL.DAY, rec.spans.firstOrNull()?.startMs?.toDouble() ?: now)

    /** Zoomed all the way out: from the oldest recording to just after now. */
    fun allSpan(now: Double) = max(TL.DAY, (now - floorAt(now)) / (1 - TL.LEAD))
    fun playhead(w: Long, now: Double): Double {
        val t = st.scrubbing ?: st.held ?: (if (session.mode == Mode.PLAYBACK) session.playback?.position(w) else null) ?: now
        return t.coerceIn(floorAt(now), now)
    }
    fun spanAt(t: Double, slack: Double) = rec.spans.firstOrNull { it.startMs - slack <= t && t <= it.endMs + slack }
    fun recorded(t: Double, slack: Double) = spanAt(t, slack) != null

    /** `ms` before `t`, but not back out of its recording or past the oldest. */
    fun preroll(t: Double, ms: Double, now: Double): Double {
        val backed = max(floorAt(now), t - ms)
        return spanAt(t, 3_000.0)?.let { max(it.startMs.toDouble(), backed) } ?: backed
    }

    val now = nowAt(wall)
    val win = st.window(now, floorAt(now))
    val head = playhead(wall, now)
    val slot = TL.slot(st.span, tilePx, widthPx)

    /** Play from `t`; past the end of the recordings (now) means live. */
    fun play(t: Double, nowMs: Double) {
        if (t >= nowMs - 2_000) {
            st.playSeq++
            st.held = null
            if (session.mode == Mode.PLAYBACK) session.goLive()
            return
        }
        if (!recorded(t, 3_000.0)) {
            st.held = null
            session.notice = CameraSession.Notice("Nothing recorded then.", false)
            return
        }
        val seq = ++st.playSeq
        st.held = t
        scope.launch {
            session.play(t)
            if (seq == st.playSeq) st.held = null
        }
    }

    // A motion event picked in the list: bring it on screen (same zoom) and play it.
    LaunchedEffect(focus) {
        val f = focus ?: return@LaunchedEffect
        val n = nowAt(System.currentTimeMillis())
        st.scrubbing = null
        session.scrub = null
        val target = preroll(f.startMs, TL.CLIP_PREROLL, n)
        if (target !in st.window(n, floorAt(n))) st.focusOn(target, n, floorAt(n))
        play(target, n)
    }

    // Ask for the tiles on screen and a screen either side, nearest the
    // playhead (or the middle, if it is off screen) first.
    val latestWin by rememberUpdatedState(win)
    val latestHead by rememberUpdatedState(head)
    LaunchedEffect(slot.toLong(), floor(win.from / slot).toLong(), session.thumbnailsReady, rec.motion.size, session.cloudSegments.size) {
        delay(150)
        val w = latestWin
        val c = if (latestHead in w) latestHead else w.mid
        val n = nowAt(System.currentTimeMillis())
        val first = floor((w.from - st.span) / slot).toLong()
        val last = ceil((w.to + st.span) / slot).toLong()
        val times = (first..max(first, last)).map { (it + 0.5) * slot }
            .filter { it <= n && recorded(it, slot / 2) }
            .sortedBy { abs(it - c) }
            .map { it.toLong() }
        session.wantThumbs(times.take(ThumbReply.MAX_TIMES), (slot / 2).toLong())
        // Each event's own picture (taken as motion started), labelled and newest first.
        val events = rec.motion.filter { it.endMs >= w.from && it.startMs <= w.to && !session.thumbs.isAnswered(pictureTime(it)) }
            .sortedWith(TL.cardOrder).take(16).map(::pictureTime)
        if (events.isNotEmpty()) session.wantThumbs(events, PICTURE_TOLERANCE)
    }
    LaunchedEffect(session.mode) { if (session.mode == Mode.LIVE) st.held = null }
    DisposableEffect(Unit) { onDispose { session.scrub = null } }

    val badges = DetectClass.choices.associateWith { rememberVectorPainter(it.icon) }
    val grabPx = with(density) { TL.grab.toPx() }
    val slopPx = with(density) { 6.dp.toPx() }
    Column(modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Text(
            if (DateUtils.isToday(head.toLong())) Fmt.clock(context, head) else "${Fmt.day(head.toLong())} · ${Fmt.clock(context, head)}", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
            color = if (st.scrubbing == null && session.mode == Mode.LIVE) Color(0xFFFF453A) else Color.White,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(4.dp))
        Canvas(
            Modifier.fillMaxWidth().height(TL.top + TL.stripHeight + 3.dp + TL.laneHeight)
                .onSizeChanged { widthPx = it.width.toFloat() }
                .semantics { contentDescription = "Recordings timeline. Drag the playhead to look through the recordings and lift to play. Swipe elsewhere to move the range. Pinch to zoom." }
                .pointerInput(rec) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val startX = down.position.x
                        val n0 = nowAt(System.currentTimeMillis())
                        val w0 = st.window(n0, floorAt(n0))
                        val headX = ((latestHead - w0.from) / (w0.to - w0.from) * size.width).toFloat()
                        var kind = 0 // 0 undecided, 1 scrub, 2 pan, 3 pinch
                        var zoom = 1f
                        val startSpan = st.span
                        val startEnd = st.end
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break
                            val width = size.width.toFloat()
                            val n = nowAt(System.currentTimeMillis())
                            if (pressed.size >= 2) {
                                if (kind == 1) {
                                    st.scrubbing = null
                                    session.scrub = null
                                }
                                kind = 3
                                zoom *= event.calculateZoom()
                                // Out as far as the whole card.
                                val newSpan = (startSpan / zoom).coerceIn(TL.MIN_SPAN, allSpan(n))
                                st.rescale(newSpan, startSpan, startEnd, w0, latestHead)
                                event.changes.forEach { it.consume() }
                                continue
                            }
                            if (kind == 3) continue
                            val change = pressed[0]
                            val dx = change.position.x - startX
                            if (kind == 0 && abs(dx) > slopPx) kind = if (abs(startX - headX) <= grabPx) 1 else 2
                            when (kind) {
                                1 -> {
                                    val w = st.window(n, floorAt(n))
                                    val x = change.position.x.coerceIn(0f, width)
                                    val t = (w.from + x / width * (w.to - w.from)).coerceIn(floorAt(n), n)
                                    val s = TL.slot(st.span, tilePx, width)
                                    st.scrubbing = t
                                    session.scrub = CameraSession.Scrub(t, s)
                                    // A finer picture under the playhead, ahead of the rest.
                                    val fine = max(TL.FINEST, s / 4)
                                    session.wantThumbs(listOf((floor(t / fine) * fine + fine / 2).toLong()), (fine / 2).toLong(), urgent = true)
                                    change.consume()
                                }
                                2 -> {
                                    val to = w0.to - dx / width * st.span
                                    // Back at now: follow it again.
                                    st.end = if (to >= n + st.span * TL.LEAD * 0.5) null else to
                                    change.consume()
                                }
                            }
                        }
                        val n = nowAt(System.currentTimeMillis())
                        when (kind) {
                            1 -> {
                                val t = st.scrubbing
                                session.scrub = null
                                st.scrubbing = null
                                if (t != null) play(t, n)
                            }
                            0 -> {
                                // A tap: play exactly that moment.
                                val w = st.window(n, floorAt(n))
                                play(w.from + startX / size.width.toFloat() * (w.to - w.from), n)
                            }
                        }
                    }
                },
        ) {
            drawTimeline(session, rec, win, now, head, slot, st.scrubbing != null, badges, ::recorded)
        }
        Spacer(Modifier.height(4.dp))
        val fine = st.span <= TL.FINE_SPAN
        val days = st.span > TL.DAY * 1.5
        val ticks = if (fine) 3 else 4
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            for (i in 0..ticks) {
                val ms = win.from + (win.to - win.from) * i / ticks
                val label = when {
                    fine -> Fmt.clock(context, ms)
                    days -> Fmt.day(max(0.0, ms).toLong())
                    else -> Fmt.time(context, max(0.0, ms).toLong())
                }
                Text(label, fontSize = 11.sp, color = Tertiary, maxLines = 1)
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            // More than a day on the card: one tap to see all of it.
            if (allSpan(now) > TL.DAY * 1.05) {
                Chip("All", st.span > TL.DAY, Modifier.weight(1f).semantics { contentDescription = "Show all recordings" }) {
                    st.span = allSpan(now)
                    st.end = null
                }
            }
            for ((label, span) in TL.presets) {
                Chip(label, st.span == span, Modifier.weight(1f)) { st.rescale(span, st.span, st.end, win, head) }
            }
            val speed = session.playback?.speed ?: session.playbackSpeed
            var speeds by remember { mutableStateOf(false) }
            Box(Modifier.weight(1f)) {
                Chip("${speed.toInt()}×", speed > 1, Modifier.fillMaxWidth().semantics { contentDescription = "Playback speed ${speed.toInt()} times" }) { speeds = true }
                DropdownMenu(speeds, { speeds = false }) {
                    for (s in TL.speeds) DropdownMenuItem({ Text("${s.toInt()}×") }, { speeds = false; session.setSpeed(s) })
                }
            }
            // Swiped away: back to a range ending now (playback carries on).
            if (st.end != null) Chip("Now", true, Modifier.weight(1f), Color.White.copy(alpha = 0.12f)) { st.end = null }
        }
    }
}

@Composable
private fun Chip(label: String, on: Boolean, modifier: Modifier, onColor: Color = Accent.copy(alpha = 0.3f), onClick: () -> Unit) {
    Text(
        label, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = if (on) Color.White else Secondary, textAlign = TextAlign.Center, maxLines = 1,
        modifier = modifier.clip(RoundedCornerShape(50)).background(if (on) onColor else Color.White.copy(alpha = 0.08f))
            .clickable(onClick = onClick).padding(vertical = 6.dp),
    )
}

private fun DrawScope.drawTimeline(
    session: CameraSession,
    rec: CameraSession.Recordings,
    win: Window,
    now: Double,
    head: Double,
    slot: Double,
    scrubbing: Boolean,
    badges: Map<DetectClass, Painter>,
    recorded: (Double, Double) -> Boolean,
) {
    @Suppress("UNUSED_VARIABLE") val version = session.thumbsVersion // redraw when pictures arrive
    val top = TL.top.toPx()
    val stripH = TL.stripHeight.toPx()
    val w = size.width
    fun x(ms: Double) = ((ms - win.from) / (win.to - win.from) * w).toFloat()
    val corner = CornerRadius(8.dp.toPx())
    drawRoundRect(Color.White.copy(alpha = 0.04f), Offset(0f, top), Size(w, stripH), corner)
    val strip = Path().apply { addRoundRect(RoundRect(0f, top, w, top + stripH, corner)) }
    val visible = rec.motion.filter { it.endMs >= win.from && it.startMs <= win.to }
    clipPath(strip) {
        // Recorded stretches, under the pictures (shows through gaps still loading).
        for (s in rec.spans) {
            val a = max(0f, x(s.startMs.toDouble()))
            val b = min(w, x(s.endMs.toDouble()))
            if (b > a) drawRect(Color.White.copy(alpha = 0.12f), Offset(a, top), Size(b - a, stripH))
        }
        // Pictures, side by side: this grid's picture, or a coarser one until it comes.
        val first = floor(win.from / slot).toLong()
        val last = ceil(win.to / slot).toLong()
        for (k in first..max(first, last)) {
            val a = k * slot
            val mid = a + slot / 2
            if (a > now || !recorded(mid, slot / 2)) continue
            val th = session.thumbs.nearest(mid.toLong(), (slot / 2).toLong()) ?: session.thumbs.nearest(mid.toLong(), (slot * 4).toLong()) ?: continue
            val x0 = x(a)
            val x1 = x(a + slot)
            val img = th.small
            val scale = max((x1 - x0) / img.width, stripH / img.height)
            val fw = img.width * scale
            val fh = img.height * scale
            clipRect(x0 + 0.5f, top, x1 - 0.5f, top + stripH) {
                drawImage(
                    img.asImageBitmap(), IntOffset.Zero, IntSize(img.width, img.height),
                    IntOffset(((x0 + x1) / 2 - fw / 2).toInt(), (top + stripH / 2 - fh / 2).toInt()), IntSize(fw.toInt(), fh.toInt()),
                )
            }
        }
        // The future: nothing recorded yet.
        val nowX = x(now)
        if (nowX < w) {
            drawRect(Color.Black.copy(alpha = 0.6f), Offset(max(0f, nowX), top), Size(w - max(0f, nowX), stripH))
            drawRect(Color.Red.copy(alpha = 0.8f), Offset(nowX - 1.dp.toPx(), top), Size(2.dp.toPx(), stripH))
        }
        // Thin start marks across the pictures, only while they stay apart.
        val sparse = visible.size * 10.dp.toPx() <= w
        if (sparse) {
            for (m in visible) drawRect(Motion.copy(alpha = 0.95f), Offset(x(m.startMs.toDouble()) - 0.75.dp.toPx(), top), Size(1.5.dp.toPx(), stripH))
        }
        // At each event's start where there is room: its own picture, whole,
        // with what was seen (person, pet…) on it.
        val cards = eventCards(session, visible, ::x, top, stripH)
        for ((m, th, rect) in cards) {
            val shape = Path().apply { addRoundRect(RoundRect(rect, CornerRadius(6.dp.toPx()))) }
            clipPath(shape) {
                drawRect(Color.Black, rect.topLeft, rect.size)
                drawImage(th.small.asImageBitmap(), IntOffset.Zero, IntSize(th.small.width, th.small.height), IntOffset(rect.left.toInt(), rect.top.toInt()), IntSize(rect.width.toInt(), rect.height.toInt()))
            }
            drawPath(shape, Color.Black.copy(alpha = 0.5f), style = Stroke(3.dp.toPx()))
            drawPath(shape, Motion, style = Stroke(1.5.dp.toPx()))
            drawBadge(m.labels, Offset(rect.left + 4.dp.toPx(), rect.top + 4.dp.toPx()), badges)
        }
        // Labelled events with no picture shown: just the badge, at the mark.
        if (sparse) {
            val shown = cards.map { it.first.startMs }.toSet()
            for (m in visible) {
                if (m.startMs in shown || m.labels.none { it != DetectClass.UNKNOWN }) continue
                val mx = x(m.startMs.toDouble())
                if (cards.any { mx in it.third.left - 24.dp.toPx()..it.third.right + 24.dp.toPx() }) continue
                drawBadge(m.labels, Offset(min(max(mx + 2.dp.toPx(), 2.dp.toPx()), w - 30.dp.toPx()), top + 4.dp.toPx()), badges)
            }
        }
    }
    drawMotionLane(visible, rec.unsure.filter { it.endMs >= win.from && it.startMs <= win.to }, ::x, top + stripH + 3.dp.toPx())
    drawPlayhead(x(head), top, stripH, scrubbing)
}

/** Where events' own pictures go: at each event's start, never overlapping;
 *  when they don't all fit, people and pets first, then the newest. Events
 *  whose picture hasn't come yet take no room. */
private fun DrawScope.eventCards(session: CameraSession, visible: List<MotionSpan>, x: (Double) -> Float, top: Float, stripH: Float): List<Triple<MotionSpan, ThumbStore.Thumb, Rect>> {
    val w = size.width
    val cardW = TL.cardWidth.toPx()
    val gap = TL.cardGap.toPx()
    if (w <= cardW * 1.5f) return emptyList()
    val cards = ArrayList<Triple<MotionSpan, ThumbStore.Thumb, Rect>>()
    for (m in visible.sortedWith(TL.cardOrder)) {
        val mx = x(m.startMs.toDouble())
        if (mx < -cardW / 2 || mx > w) continue
        val left = min(max(mx, 0f), w - cardW)
        val rect = Rect(left, top, left + cardW, top + stripH)
        if (cards.any { it.third.left - gap < rect.right && rect.left < it.third.right + gap }) continue
        val th = session.thumbs.eventShot(pictureTime(m), PICTURE_TOLERANCE) ?: continue
        cards.add(Triple(m, th, rect))
        if (cards.size >= (w / cardW).toInt()) break
    }
    return cards
}

/** Person / pet / vehicle symbols on a dark capsule, its top-left at `p`. */
private fun DrawScope.drawBadge(labels: List<DetectClass>, p: Offset, badges: Map<DetectClass, Painter>) {
    val known = labels.filter { it != DetectClass.UNKNOWN }
    if (known.isEmpty()) return
    val icon = 11.dp.toPx()
    val pad = 5.dp.toPx()
    val h = icon + 4.dp.toPx()
    val wd = known.size * icon + (known.size - 1) * 2.dp.toPx() + pad * 2
    drawRoundRect(Color.Black.copy(alpha = 0.65f), p, Size(wd, h), CornerRadius(h / 2))
    known.forEachIndexed { i, c ->
        val painter = badges[c] ?: return@forEachIndexed
        translate(p.x + pad + i * (icon + 2.dp.toPx()), p.y + 2.dp.toPx()) {
            with(painter) { draw(Size(icon, icon), colorFilter = ColorFilter.tint(Color.White)) }
        }
    }
}

/** A lane under the pictures: each (grouped) motion event as one capsule, plus
 *  subtle amber capsules for Unsure clips awaiting review. */
private fun DrawScope.drawMotionLane(
    visible: List<MotionSpan>,
    visibleUnsure: List<CameraSession.ReviewClip>,
    x: (Double) -> Float,
    laneY: Float,
) {
    val laneH = TL.laneHeight.toPx()
    for (u in visibleUnsure) {
        val x0 = max(0f, x(u.startMs.toDouble()))
        val x1 = min(size.width, max(x0 + 3.dp.toPx(), x(max(u.endMs, u.startMs + 1).toDouble())))
        if (x1 <= x0) continue
        drawRoundRect(UnsureTint.copy(alpha = 0.75f), Offset(x0, laneY), Size(x1 - x0, laneH), CornerRadius(laneH / 2))
    }
    for (m in visible) {
        val x0 = max(0f, x(m.startMs.toDouble()))
        val x1 = min(size.width, max(x0 + 3.dp.toPx(), x(max(m.endMs, m.startMs + 1).toDouble())))
        if (x1 <= x0) continue
        drawRoundRect(Motion.copy(alpha = 0.9f), Offset(x0, laneY), Size(x1 - x0, laneH), CornerRadius(laneH / 2))
    }
}

/** A bar with a handle on top; off screen, an arrow at that edge. */
private fun DrawScope.drawPlayhead(px: Float, top: Float, stripH: Float, scrubbing: Boolean) {
    val outline = Color.Black.copy(alpha = 0.45f)
    val w = size.width
    if (px < -1 || px > w + 1) {
        val left = px < 0
        val ex = if (left) 0f else w
        val dir = if (left) 1f else -1f
        val my = top + stripH / 2
        val arrow = Path().apply {
            moveTo(ex, my)
            lineTo(ex + dir * 11.dp.toPx(), my - 9.dp.toPx())
            lineTo(ex + dir * 11.dp.toPx(), my + 9.dp.toPx())
            close()
        }
        drawPath(arrow, Color.White)
        drawPath(arrow, outline, style = Stroke(0.5.dp.toPx()))
        return
    }
    val barW = 3.dp.toPx()
    drawRoundRect(Color.White, Offset(px - barW / 2, top - 2.dp.toPx()), Size(barW, stripH + 4.dp.toPx()), CornerRadius(barW / 2))
    val r = (if (scrubbing) 8 else 6).dp.toPx()
    drawCircle(Color.White, r, Offset(px, top + 1.dp.toPx()))
    drawCircle(outline, r, Offset(px, top + 1.dp.toPx()), style = Stroke(0.5.dp.toPx()))
}

@Composable
private fun PlaybackControls(session: CameraSession) {
    val p = session.playback
    Row(
        Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (p != null && session.mode == Mode.PLAYBACK) {
            fun skip(ms: Long) = session.playAt(p.position(System.currentTimeMillis()) + ms)
            IconButton(onClick = { skip(-30_000) }) { Icon(Icons.Filled.Replay30, "Back 30 seconds") }
            IconButton(onClick = { skip(-10_000) }) { Icon(Icons.Filled.Replay10, "Back 10 seconds") }
            IconButton(onClick = { session.togglePause() }) {
                Icon(if (p.paused) Icons.Filled.PlayArrow else Icons.Filled.Pause, if (p.paused) "Play" else "Pause", modifier = Modifier.size(36.dp))
            }
            IconButton(onClick = { skip(10_000) }) { Icon(Icons.Filled.Forward10, "Forward 10 seconds") }
            IconButton(onClick = { skip(30_000) }) { Icon(Icons.Filled.Forward30, "Forward 30 seconds") }
        } else {
            Text("Drag the playhead or tap a moment to play it.", fontSize = 13.sp, color = Secondary, modifier = Modifier.padding(horizontal = 8.dp))
        }
    }
}

/** The camera takes an event's picture a moment after motion starts. */
internal fun pictureTime(m: MotionSpan) = m.startMs + 1_000
internal const val PICTURE_TOLERANCE = 5_000L

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MotionList(
    session: CameraSession,
    rec: CameraSession.Recordings,
    selectedDay: RecordedDay?,
    filter: ClipFilter,
    activeClipStartMs: Long?,
    listState: LazyListState,
    nestedScrollConnection: NestedScrollConnection,
    onSelectMotion: (MotionSpan) -> Unit,
    onSelectUnsure: (CameraSession.ReviewClip) -> Unit,
    onJumpToDayTime: (Long) -> Unit,
    onJumpToUnsureDay: (Long) -> Unit,
    onReview: (CameraSession.ReviewClip, Boolean) -> Unit,
    modifier: Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }

    val shownMotion = remember(rec.motion, selectedDay, filter) {
        val dayScoped = if (selectedDay == null) {
            rec.motion
        } else {
            rec.motion.filter { it.startMs >= selectedDay.startMs && it.startMs < selectedDay.endMs }
        }
        when (filter) {
            ClipFilter.ALL -> dayScoped.asReversed()
            ClipFilter.DETECTED -> dayScoped.filter { m -> m.labels.any { it == DetectClass.PERSON || it == DetectClass.PET } }.asReversed()
            ClipFilter.UNSURE -> emptyList()
        }
    }
    val shownUnsure = remember(rec.unsure, selectedDay, filter) {
        if (filter != ClipFilter.UNSURE) {
            emptyList()
        } else if (selectedDay == null) {
            rec.unsure
        } else {
            rec.unsure.filter { it.startMs >= selectedDay.startMs && it.startMs < selectedDay.endMs }
        }
    }

    LaunchedEffect(selectedDay?.key, shownMotion.size, shownUnsure.size, filter, session.thumbnailsReady) {
        val times = if (filter == ClipFilter.UNSURE) {
            shownUnsure.take(ThumbReply.MAX_TIMES).map { it.startMs + 1_000 }
        } else {
            shownMotion.take(ThumbReply.MAX_TIMES).map(::pictureTime)
        }
        if (times.isNotEmpty()) session.wantThumbs(times, PICTURE_TOLERANCE)
    }

    PullToRefreshBox(refreshing, onRefresh = {
        refreshing = true
        scope.launch {
            session.refreshRecordings(full = true)
            refreshing = false
        }
    }, modifier = modifier) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .nestedScroll(nestedScrollConnection),
            contentPadding = PaddingValues(top = 6.dp, bottom = 14.dp),
        ) {
            if (filter == ClipFilter.UNSURE) {
                if (shownUnsure.isEmpty() && !session.loadingHistory) {
                    item {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            val label = selectedDay?.let { Fmt.day(it.startMs) } ?: "this day"
                            Text("No unsure clips on $label.", color = Secondary, fontSize = 14.sp)
                            val latestOtherUnsure = rec.unsure.firstOrNull()
                            if (latestOtherUnsure != null) {
                                OutlinedButton(
                                    onClick = { onJumpToUnsureDay(dayStartMs(latestOtherUnsure.startMs)) },
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                ) {
                                    Text("View unsure on ${Fmt.day(latestOtherUnsure.startMs)}", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                } else {
                    itemsIndexed(shownUnsure, key = { _, u -> "u:${u.eventId}" }) { _, u ->
                        @Suppress("UNUSED_VARIABLE") val version = session.thumbsVersion
                        val picT = u.startMs + 1_000
                        val th = session.thumbs.eventShot(picT, PICTURE_TOLERANCE)
                        if (th == null) LaunchedEffect(u.eventId, session.thumbnailsReady) { session.wantThumbs(listOf(picT), PICTURE_TOLERANCE) }
                        val pct = (u.score * 100).toInt().coerceIn(0, 100)
                        val objName = u.objects.firstOrNull()?.replaceFirstChar { it.uppercase() }
                            ?: u.labels.firstOrNull { it != DetectClass.UNKNOWN }?.title
                            ?: "Motion"
                        Row(
                            Modifier.fillMaxWidth().clickable { onSelectUnsure(u) }.padding(horizontal = 16.dp, vertical = 8.dp)
                                .semantics {
                                    contentDescription = "Unsure $objName $pct percent at ${Fmt.time(context, u.startMs)}, ${Fmt.duration(u.endMs - u.startMs)}. Play to review."
                                },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.size(64.dp, 36.dp).clip(RoundedCornerShape(5.dp)).background(Color(0xFF1C1C1E)), contentAlignment = Alignment.Center) {
                                if (th != null) {
                                    Image(th.small.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                                } else {
                                    Icon(Icons.Filled.QuestionMark, null, tint = UnsureTint)
                                }
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(Fmt.time(context, u.startMs), fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                                    Capsule(UnsureTint.copy(alpha = 0.22f)) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                                            val icon = u.labels.firstOrNull { it != DetectClass.UNKNOWN }?.icon ?: Icons.Filled.QuestionMark
                                            Icon(icon, null, tint = UnsureTint, modifier = Modifier.size(11.dp))
                                            Text("$objName $pct%", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = UnsureTint, maxLines = 1)
                                        }
                                    }
                                }
                                Text("${Fmt.relative(u.startMs)} · ${Fmt.duration(max(1_000L, u.endMs - u.startMs))}", fontSize = 12.sp, color = Secondary, maxLines = 1)
                            }
                            IconButton(
                                onClick = { onReview(u, true) },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(Icons.Filled.Check, "Keep clip", tint = KeepGreen)
                            }
                            IconButton(
                                onClick = { onReview(u, false) },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(Icons.Filled.Close, "Discard clip", tint = DiscardRed)
                            }
                        }
                    }
                }
            } else {
                if (shownMotion.isEmpty() && !session.loadingHistory) {
                    item {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            val label = selectedDay?.let { Fmt.day(it.startMs) } ?: "this day"
                            val emptyText = when (filter) {
                                ClipFilter.DETECTED -> "No person or pet clips on $label."
                                else -> "No motion activity on $label."
                            }
                            Text(emptyText, color = Secondary, fontSize = 14.sp)
                            if (selectedDay != null) {
                                val daySpan = rec.spans.firstOrNull { it.endMs >= selectedDay.startMs && it.startMs < selectedDay.endMs }
                                if (daySpan != null) {
                                    OutlinedButton(
                                        onClick = { onJumpToDayTime(max(daySpan.startMs, selectedDay.startMs)) },
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        Icon(Icons.Filled.PlayArrow, null, Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Play $label recordings", fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    itemsIndexed(shownMotion, key = { _, m -> "m:${m.startMs}" }) { _, m ->
                        @Suppress("UNUSED_VARIABLE") val version = session.thumbsVersion
                        val th = session.thumbs.eventShot(pictureTime(m), PICTURE_TOLERANCE)
                        if (th == null) LaunchedEffect(m.startMs, session.thumbnailsReady) { session.wantThumbs(listOf(pictureTime(m)), PICTURE_TOLERANCE) }
                        val isActive = session.mode == Mode.PLAYBACK && activeClipStartMs == m.startMs
                        val rowBg = if (isActive) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else Color.Transparent
                        val rowBorder = if (isActive) MaterialTheme.colorScheme.primary.copy(alpha = 0.4f) else Color.Transparent
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 2.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(rowBg)
                                .border(1.dp, rowBorder, RoundedCornerShape(10.dp))
                                .clickable { onSelectMotion(m) }
                                .padding(horizontal = 10.dp, vertical = 8.dp)
                                .semantics {
                                    val seen = m.labels.filter { it != DetectClass.UNKNOWN }.joinToString { it.title }.let { if (it.isEmpty()) "" else ", $it" }
                                    contentDescription = "Motion at ${Fmt.time(context, m.startMs)}$seen, ${Fmt.duration(m.endMs - m.startMs)}. Play."
                                },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.size(64.dp, 36.dp).clip(RoundedCornerShape(5.dp)).background(Color(0xFF1C1C1E)), contentAlignment = Alignment.Center) {
                                if (th != null) {
                                    Image(th.small.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                                } else {
                                    Icon(Icons.AutoMirrored.Filled.DirectionsWalk, null, tint = Motion)
                                }
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        Fmt.time(context, m.startMs),
                                        fontSize = 15.sp,
                                        fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Medium,
                                        maxLines = 1,
                                    )
                                    for (c in m.labels.filter { it != DetectClass.UNKNOWN }) {
                                        Capsule(Color.White.copy(alpha = 0.12f)) {
                                            Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                                                Icon(c.icon, null, Modifier.size(11.dp))
                                                Text(c.title, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                            }
                                        }
                                    }
                                }
                                Text(Fmt.relative(m.startMs), fontSize = 12.sp, color = Secondary, maxLines = 1)
                            }
                            Text(Fmt.duration(m.endMs - m.startMs), fontSize = 14.sp, color = if (isActive) Color.White else Secondary)
                            Spacer(Modifier.width(10.dp))
                            Icon(Icons.Filled.PlayCircle, null, tint = Accent)
                        }
                    }
                }
            }
            if (session.loadingHistory) {
                item {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text("Loading older recordings…", fontSize = 13.sp, color = Secondary, modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

/** Its symbol (badges on the timeline and in the motion list). */
val DetectClass.icon: ImageVector
    get() = when (this) {
        DetectClass.PERSON -> Icons.Filled.Person
        DetectClass.PET -> Icons.Filled.Pets
        DetectClass.VEHICLE -> Icons.Filled.DirectionsCar
        DetectClass.UNKNOWN -> Icons.Filled.QuestionMark
    }
