// Fullscreen playback controls: an iOS-style fixed-center-bar moving timeline
// scrubber and a landscape Day & Activity selector drawer with a sticky-month
// shadcn-style calendar bubble strip.
package sh.whitebox.app.ui

import android.text.format.DateUtils
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DirectionsWalk
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.QuestionMark
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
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
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import sh.whitebox.app.model.CameraSession
import sh.whitebox.app.model.CameraSession.Mode
import sh.whitebox.kit.CloudSegmentMeta
import sh.whitebox.kit.DetectClass
import sh.whitebox.kit.MotionSpan
import sh.whitebox.kit.ThumbReply
import java.util.Calendar
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Fixed-center-bar moving timeline scrubber for fullscreen playback (iOS-style).
 *  The white indicator bar stays centered; the filmstrip, motion marks, and
 *  time ruler glide left and right beneath it. Drag left/right to scrub, tap
 *  anywhere on the strip to jump, or pinch to zoom the time span. */
@Composable
fun FullscreenTimelineScrubber(
    session: CameraSession,
    onScrubbingChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val rec = session.recordings ?: return
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val measurer = rememberTextMeasurer()

    // 10-minute default window (5 min left / 5 min right of center bar) so
    // scrubbing feels smooth and precise, with pinch-to-zoom from 1 min to all.
    var span by remember { mutableDoubleStateOf(600_000.0) }
    var scrubbing by remember { mutableStateOf<Double?>(null) }
    var held by remember { mutableStateOf<Double?>(null) }
    val playSeq = remember { IntArray(1) }

    val playing = session.mode == Mode.PLAYBACK && session.playback?.paused != true && scrubbing == null && held == null
    var wall by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(playing) {
        while (true) {
            wall = System.currentTimeMillis()
            delay(if (playing) 33 else 500)
        }
    }

    var widthPx by remember { mutableFloatStateOf(1f) }
    val tilePx = with(density) { 48.dp.toPx() }
    val slopPx = with(density) { 6.dp.toPx() }

    fun nowAt(w: Long) = rec.nowMs + (w - rec.fetchedMs).toDouble()
    fun floorAt(now: Double) = min(now - TL.DAY, rec.spans.firstOrNull()?.startMs?.toDouble() ?: now)
    fun allSpan(now: Double) = max(TL.DAY, (now - floorAt(now)) / (1.0 - TL.LEAD))
    fun playhead(w: Long, now: Double): Double {
        val t = scrubbing ?: held ?: (if (session.mode == Mode.PLAYBACK) session.playback?.position(w) else null) ?: now
        return t.coerceIn(floorAt(now), now)
    }
    fun spanAt(t: Double, slack: Double) = rec.spans.firstOrNull { it.startMs - slack <= t && t <= it.endMs + slack }
    fun recorded(t: Double, slack: Double) = spanAt(t, slack) != null

    val now = nowAt(wall)
    val head = playhead(wall, now)
    val winFrom = head - span / 2.0
    val winTo = head + span / 2.0
    val slot = TL.slot(span, tilePx, widthPx)

    fun play(t: Double, nowMs: Double) {
        if (t >= nowMs - 2_000) {
            playSeq[0]++
            held = null
            if (session.mode == Mode.PLAYBACK) session.goLive()
            return
        }
        if (!recorded(t, 3_000.0)) {
            held = null
            session.notice = CameraSession.Notice("Nothing recorded then.", false)
            return
        }
        val seq = ++playSeq[0]
        held = t
        scope.launch {
            session.play(t)
            if (seq == playSeq[0]) held = null
        }
    }

    // Fetch filmstrip thumbnails around the visible centered window.
    val latestHead by rememberUpdatedState(head)
    val latestSpan by rememberUpdatedState(span)
    val latestOnScrubbing by rememberUpdatedState(onScrubbingChange)
    LaunchedEffect(slot.toLong(), floor(winFrom / slot).toLong(), session.thumbnailsReady, rec.motion.size, session.cloudSegments.size) {
        delay(150)
        val c = latestHead
        val half = latestSpan / 2.0
        val n = nowAt(System.currentTimeMillis())
        val first = floor((c - half * 2.0) / slot).toLong()
        val last = ceil((c + half * 2.0) / slot).toLong()
        val times = (first..max(first, last)).map { (it + 0.5) * slot }
            .filter { it <= n && recorded(it, slot / 2) }
            .sortedBy { abs(it - c) }
            .map { it.toLong() }
        if (times.isNotEmpty()) session.wantThumbs(times.take(ThumbReply.MAX_TIMES), (slot / 2).toLong())
    }
    LaunchedEffect(session.mode) { if (session.mode == Mode.LIVE) held = null }
    DisposableEffect(Unit) {
        onDispose {
            session.scrub = null
            latestOnScrubbing(false)
        }
    }

    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        // Floating timestamp directly above the fixed center playhead while scrubbing.
        val scrubT = scrubbing
        if (scrubT != null) {
            val label = if (DateUtils.isToday(scrubT.toLong())) {
                Fmt.clock(context, scrubT)
            } else {
                "${Fmt.day(scrubT.toLong())} · ${Fmt.clock(context, scrubT)}"
            }
            Text(
                label,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                modifier = Modifier
                    .padding(bottom = 4.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Color.Black.copy(alpha = 0.78f))
                    .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(50))
                    .padding(horizontal = 10.dp, vertical = 3.dp),
            )
        }
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(56.dp)
                .onSizeChanged { widthPx = max(1, it.width).toFloat() }
                .semantics {
                    contentDescription = "Fullscreen playback timeline. Drag left or right to scrub under the center bar, tap to jump, pinch to zoom."
                }
                .pointerInput(rec) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val startX = down.position.x
                        val startHead = latestHead
                        val startSpan = latestSpan
                        var kind = 0 // 0 tap/undecided, 1 drag-scrub, 2 pinch-zoom
                        var zoom = 1f
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break
                            val width = max(1, size.width).toFloat()
                            val n = nowAt(System.currentTimeMillis())
                            if (pressed.size >= 2) {
                                if (kind == 1) {
                                    scrubbing = null
                                    session.scrub = null
                                    latestOnScrubbing(false)
                                }
                                kind = 2
                                zoom *= event.calculateZoom()
                                span = (startSpan / zoom).coerceIn(TL.MIN_SPAN, allSpan(n))
                                event.changes.forEach { it.consume() }
                                continue
                            }
                            if (kind == 2) continue
                            val change = pressed[0]
                            val dx = change.position.x - startX
                            if (kind == 0 && abs(dx) > slopPx) {
                                kind = 1
                                latestOnScrubbing(true)
                            }
                            if (kind == 1) {
                                // iOS-style: dragging right moves the timeline right (earlier in time);
                                // dragging left moves the timeline left (later in time).
                                val t = (startHead - dx / width * span).coerceIn(floorAt(n), n)
                                val s = TL.slot(span, tilePx, width)
                                scrubbing = t
                                session.scrub = CameraSession.Scrub(t, s)
                                val fine = max(TL.FINEST, s / 4)
                                session.wantThumbs(
                                    listOf((floor(t / fine) * fine + fine / 2).toLong()),
                                    (fine / 2).toLong(),
                                    urgent = true,
                                )
                                change.consume()
                            }
                        }
                        val n = nowAt(System.currentTimeMillis())
                        when (kind) {
                            1 -> {
                                val t = scrubbing
                                scrubbing = null
                                session.scrub = null
                                latestOnScrubbing(false)
                                if (t != null) play(t, n)
                            }
                            0 -> {
                                val width = max(1, size.width).toFloat()
                                val t = (startHead + (startX - width / 2f) / width * span).coerceIn(floorAt(n), n)
                                play(t, n)
                            }
                        }
                    }
                },
        ) {
            drawFullscreenScrubber(
                context = context,
                session = session,
                rec = rec,
                winFrom = winFrom,
                winTo = winTo,
                now = now,
                slot = slot,
                scrubbing = scrubbing != null,
                measurer = measurer,
                recorded = ::recorded,
            )
        }
    }
}

private fun DrawScope.drawFullscreenScrubber(
    context: android.content.Context,
    session: CameraSession,
    rec: CameraSession.Recordings,
    winFrom: Double,
    winTo: Double,
    now: Double,
    slot: Double,
    scrubbing: Boolean,
    measurer: TextMeasurer,
    recorded: (Double, Double) -> Boolean,
) {
    @Suppress("UNUSED_VARIABLE") val version = session.thumbsVersion
    val w = size.width
    val span = max(1.0, winTo - winFrom)
    fun x(ms: Double) = ((ms - winFrom) / span * w).toFloat()

    val top = 6.dp.toPx()
    val stripH = size.height - 12.dp.toPx()
    val laneH = 4.dp.toPx()
    val corner = CornerRadius(8.dp.toPx())
    val stripPath = Path().apply { addRoundRect(RoundRect(0f, top, w, top + stripH, corner)) }

    drawRoundRect(Color.Black.copy(alpha = 0.58f), Offset(0f, top), Size(w, stripH), corner)

    clipPath(stripPath) {
        // Recorded continuous stretches.
        for (s in rec.spans) {
            val a = max(0f, x(s.startMs.toDouble()))
            val b = min(w, x(s.endMs.toDouble()))
            if (b > a) drawRect(Color.White.copy(alpha = 0.14f), Offset(a, top), Size(b - a, stripH))
        }

        // Moving filmstrip thumbnail tiles.
        val first = floor(winFrom / slot).toLong()
        val last = ceil(winTo / slot).toLong()
        for (k in first..max(first, last)) {
            val a = k * slot
            val mid = a + slot / 2
            if (a > now || !recorded(mid, slot / 2)) continue
            val th = session.thumbs.nearest(mid.toLong(), (slot / 2).toLong())
                ?: session.thumbs.nearest(mid.toLong(), (slot * 4).toLong())
                ?: continue
            val x0 = x(a)
            val x1 = x(a + slot)
            val img = th.small
            val scale = max((x1 - x0) / img.width, stripH / img.height)
            val fw = img.width * scale
            val fh = img.height * scale
            clipRect(x0 + 0.5f, top, x1 - 0.5f, top + stripH) {
                drawImage(
                    img.asImageBitmap(),
                    IntOffset.Zero,
                    IntSize(img.width, img.height),
                    IntOffset(((x0 + x1) / 2 - fw / 2).toInt(), (top + stripH / 2 - fh / 2).toInt()),
                    IntSize(fw.toInt(), fh.toInt()),
                )
            }
        }

        // Subtle dark bottom band so time ticks & motion lane stay readable over bright tiles.
        val bandH = 16.dp.toPx()
        drawRect(Color.Black.copy(alpha = 0.52f), Offset(0f, top + stripH - bandH), Size(w, bandH))

        // Future (unrecorded) area past `now`.
        val nowX = x(now)
        if (nowX < w) {
            drawRect(Color.Black.copy(alpha = 0.68f), Offset(max(0f, nowX), top), Size(w - max(0f, nowX), stripH))
            if (nowX >= 0f) {
                drawRect(Color(0xFFFF453A).copy(alpha = 0.85f), Offset(nowX - 1.dp.toPx(), top), Size(2.dp.toPx(), stripH))
            }
        }

        // Moving ruler ticks & labels so time motion is unmistakable.
        val tickStep = chooseTickStepMs(span, w, 78.dp.toPx())
        val firstTick = ceil(winFrom / tickStep).toLong() * tickStep
        val tickStyle = TextStyle(color = Color.White.copy(alpha = 0.78f), fontSize = 9.sp, fontWeight = FontWeight.Medium)
        val fine = span <= TL.FINE_SPAN
        val multiDay = span > TL.DAY * 1.5
        var t = firstTick
        while (t <= winTo) {
            val tx = x(t.toDouble())
            drawLine(
                Color.White.copy(alpha = 0.35f),
                Offset(tx, top + stripH - laneH - 4.dp.toPx()),
                Offset(tx, top + stripH - laneH),
                strokeWidth = 1.dp.toPx(),
            )
            val label = when {
                fine -> Fmt.clock(context, t.toDouble())
                multiDay -> Fmt.day(max(0L, t))
                else -> Fmt.time(context, max(0L, t))
            }
            val laid = measurer.measure(label, tickStyle)
            val lx = tx - laid.size.width / 2f
            if (lx > 4.dp.toPx() && lx + laid.size.width < w - 4.dp.toPx()) {
                drawText(laid, topLeft = Offset(lx, top + stripH - laneH - laid.size.height - 2.dp.toPx()))
            }
            t += tickStep
        }

        // Motion & unsure markers in the bottom lane + subtle start vertical lines.
        val laneY = top + stripH - laneH
        for (u in rec.unsure) {
            if (u.endMs < winFrom || u.startMs > winTo) continue
            val x0 = max(0f, x(u.startMs.toDouble()))
            val x1 = min(w, max(x0 + 3.dp.toPx(), x(max(u.endMs, u.startMs + 1).toDouble())))
            if (x1 > x0) drawRect(UnsureTint.copy(alpha = 0.85f), Offset(x0, laneY), Size(x1 - x0, laneH))
        }
        for (m in rec.motion) {
            if (m.endMs < winFrom || m.startMs > winTo) continue
            val x0 = max(0f, x(m.startMs.toDouble()))
            val x1 = min(w, max(x0 + 3.dp.toPx(), x(max(m.endMs, m.startMs + 1).toDouble())))
            if (x1 > x0) {
                drawRect(Motion.copy(alpha = 0.95f), Offset(x0, laneY), Size(x1 - x0, laneH))
            }
            val sx = x(m.startMs.toDouble())
            if (sx in 0f..w) {
                drawRect(Motion.copy(alpha = 0.7f), Offset(sx - 0.75.dp.toPx(), top), Size(1.5.dp.toPx(), stripH - laneH))
            }
        }
    }

    // Crisp outer border of the moving timeline strip.
    drawRoundRect(
        Color.White.copy(alpha = if (scrubbing) 0.34f else 0.18f),
        Offset(0f, top),
        Size(w, stripH),
        corner,
        style = Stroke(1.dp.toPx()),
    )

    // Fixed center playhead bar (stays in the middle while the timeline moves).
    val cx = w / 2f
    val barW = (if (scrubbing) 3.5f else 3f).dp.toPx()
    val overhang = (if (scrubbing) 5f else 4f).dp.toPx()
    val barTop = top - overhang
    val barH = stripH + overhang * 2f
    // Soft dark outline for contrast over any thumbnail.
    drawRoundRect(
        Color.Black.copy(alpha = 0.65f),
        Offset(cx - barW / 2f - 1.5.dp.toPx(), barTop - 1.dp.toPx()),
        Size(barW + 3.dp.toPx(), barH + 2.dp.toPx()),
        CornerRadius((barW + 3.dp.toPx()) / 2f),
    )
    drawRoundRect(
        Color.White,
        Offset(cx - barW / 2f, barTop),
        Size(barW, barH),
        CornerRadius(barW / 2f),
    )
}

private val TICK_STEPS_MS = longArrayOf(
    10_000L, 15_000L, 30_000L,
    60_000L, 120_000L, 300_000L, 600_000L, 900_000L, 1_800_000L,
    3_600_000L, 7_200_000L, 14_400_000L, 21_600_000L, 43_200_000L, 86_400_000L,
)

private fun chooseTickStepMs(spanMs: Double, widthPx: Float, targetPx: Float): Long {
    val targetMs = spanMs * (targetPx / max(widthPx, 1f))
    return TICK_STEPS_MS.firstOrNull { it >= targetMs } ?: TICK_STEPS_MS.last()
}

// ---------------------------------------------------------------------------
// Fullscreen Landscape Day & Activity Selector Drawer
// ---------------------------------------------------------------------------

internal data class RecordedDay(
    val year: Int,
    val month: Int,
    val dayOfMonth: Int,
    val startMs: Long,
    val endMs: Long,
    val monthLabel: String,
    val hasMotion: Boolean,
    val hasUnsure: Boolean,
) {
    val key: Long get() = startMs
}

internal data class MonthGroup(
    val label: String,
    val year: Int,
    val month: Int,
    val startIndex: Int,
    val endIndex: Int,
)

internal fun dayStartMs(ms: Long): Long {
    val cal = Calendar.getInstance()
    cal.timeInMillis = ms
    cal.set(Calendar.HOUR_OF_DAY, 0)
    cal.set(Calendar.MINUTE, 0)
    cal.set(Calendar.SECOND, 0)
    cal.set(Calendar.MILLISECOND, 0)
    return cal.timeInMillis
}

internal fun nextDayStartMs(dayStart: Long): Long {
    val cal = Calendar.getInstance()
    cal.timeInMillis = dayStart
    cal.add(Calendar.DAY_OF_MONTH, 1)
    return cal.timeInMillis
}

internal fun buildRecordedDays(
    rec: CameraSession.Recordings,
    cloudSegments: List<CloudSegmentMeta>,
    extraMs: Long?,
): List<RecordedDay> {
    val dayStarts = LinkedHashSet<Long>()
    fun addRange(startMs: Long, endMs: Long) {
        if (startMs <= 0L) return
        val end = max(startMs, endMs)
        var d = dayStartMs(startMs)
        val last = dayStartMs(end)
        var guard = 0
        while (d <= last && guard < 400) {
            dayStarts.add(d)
            d = nextDayStartMs(d)
            guard++
        }
    }
    for (s in rec.spans) addRange(s.startMs, s.endMs)
    for (m in rec.motion) addRange(m.startMs, m.endMs)
    for (u in rec.unsure) addRange(u.startMs, u.endMs)
    for (c in cloudSegments) addRange(c.startMs, c.endMs)
    if (extraMs != null && extraMs > 0L) dayStarts.add(dayStartMs(extraMs))

    val sorted = dayStarts.sorted()
    val cal = Calendar.getInstance()
    return sorted.map { start ->
        val end = nextDayStartMs(start)
        cal.timeInMillis = start
        RecordedDay(
            year = cal.get(Calendar.YEAR),
            month = cal.get(Calendar.MONTH),
            dayOfMonth = cal.get(Calendar.DAY_OF_MONTH),
            startMs = start,
            endMs = end,
            monthLabel = Fmt.monthShort(start),
            hasMotion = rec.motion.any { it.endMs >= start && it.startMs < end },
            hasUnsure = rec.unsure.any { it.endMs >= start && it.startMs < end },
        )
    }
}

internal fun buildMonthGroups(days: List<RecordedDay>): List<MonthGroup> {
    if (days.isEmpty()) return emptyList()
    val multiYear = days.map { it.year }.distinct().size > 1
    val out = ArrayList<MonthGroup>()
    var i = 0
    while (i < days.size) {
        val d = days[i]
        var j = i
        while (j + 1 < days.size && days[j + 1].year == d.year && days[j + 1].month == d.month) {
            j++
        }
        val label = if (multiYear) "${d.monthLabel} '${d.year % 100}" else d.monthLabel
        out.add(MonthGroup(label, d.year, d.month, i, j))
        i = j + 1
    }
    return out
}

/** Landscape overlay drawer opened from the top-left time badge or top-right
 *  activity selector. Shows a sticky-month calendar bubble strip of recorded
 *  days at the top, and the selected day's motion activity list below. When
 *  reopened, automatically selects the currently playing day and vertically
 *  centers the active clip. */
@Composable
fun FullscreenActivityDrawer(
    session: CameraSession,
    lastSelectedClipMs: Long?,
    onSelectClip: (startMs: Long) -> Unit,
    onJumpToTime: (timeMs: Long) -> Unit,
    onDismiss: () -> Unit,
    onCloseButton: () -> Unit = onDismiss,
    modifier: Modifier = Modifier,
) {
    val rec = session.recordings
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        if (session.recordings == null) session.refreshRecordings()
    }

    // Snapshot the active playback timestamp when the menu opens.
    val openPosMs = remember {
        if (session.mode == Mode.PLAYBACK && session.playback != null) {
            session.playback!!.position(System.currentTimeMillis()).toLong()
        } else {
            lastSelectedClipMs
        }
    }

    val days = remember(rec, session.cloudSegments, openPosMs) {
        if (rec == null) emptyList() else buildRecordedDays(rec, session.cloudSegments, openPosMs)
    }
    val monthGroups = remember(days) { buildMonthGroups(days) }

    val initialDayKey = remember(days.isNotEmpty()) {
        val pos = openPosMs
        val matched = if (pos != null) days.firstOrNull { pos >= it.startMs && pos < it.endMs } else null
        (matched ?: days.lastOrNull())?.key
    }
    var selectedDayKey by remember(initialDayKey) { mutableStateOf(initialDayKey) }
    var filter by remember { mutableStateOf(ClipFilter.ALL) }

    val selectedDayIndex = days.indexOfFirst { it.key == selectedDayKey }.takeIf { it >= 0 } ?: (days.lastIndex).coerceAtLeast(0)
    val selectedDay = days.getOrNull(selectedDayIndex)

    // Clips for the selected day (newest first, matching portrait RecordingsPanel).
    val dayMotion = remember(rec, selectedDay, filter) {
        if (rec == null || selectedDay == null) {
            emptyList()
        } else {
            rec.motion
                .filter { it.startMs >= selectedDay.startMs && it.startMs < selectedDay.endMs }
                .let { list ->
                    when (filter) {
                        ClipFilter.ALL -> list
                        ClipFilter.DETECTED -> list.filter { m -> m.labels.any { it == DetectClass.PERSON || it == DetectClass.PET } }
                        ClipFilter.UNSURE -> emptyList()
                    }
                }
                .asReversed()
        }
    }
    val dayUnsure = remember(rec, selectedDay, filter) {
        if (rec == null || selectedDay == null || filter != ClipFilter.UNSURE) {
            emptyList()
        } else {
            rec.unsure.filter { it.startMs >= selectedDay.startMs && it.startMs < selectedDay.endMs }
        }
    }
    val dayUnsureCount = remember(rec, selectedDay) {
        if (rec == null || selectedDay == null) 0
        else rec.unsure.count { it.startMs >= selectedDay.startMs && it.startMs < selectedDay.endMs }
    }

    // Identify which clip corresponds to the currently playing / last-selected clip.
    val activeMotionIndex = remember(dayMotion, openPosMs, lastSelectedClipMs) {
        if (dayMotion.isEmpty()) return@remember -1
        val pos = openPosMs
        if (pos != null) {
            // 1. Exact last-selected clip if playback is still inside or near it.
            if (lastSelectedClipMs != null) {
                val exactIdx = dayMotion.indexOfFirst { it.startMs == lastSelectedClipMs }
                if (exactIdx >= 0) {
                    val m = dayMotion[exactIdx]
                    if (pos in (m.startMs - 8_000)..(m.endMs + 10_000)) return@remember exactIdx
                }
            }
            // 2. Any clip spanning the current playback position (with preroll slack).
            val containing = dayMotion.indexOfFirst { pos in (it.startMs - 5_000)..(it.endMs + 5_000) }
            if (containing >= 0) return@remember containing
            // 3. Closest clip on this day to the current playback position.
            val closestIdx = dayMotion.indices.minByOrNull { idx ->
                val m = dayMotion[idx]
                min(abs(pos - m.startMs), abs(pos - m.endMs))
            }
            if (closestIdx != null) return@remember closestIdx
        }
        if (lastSelectedClipMs != null) {
            dayMotion.indexOfFirst { it.startMs == lastSelectedClipMs }
        } else {
            -1
        }
    }

    val dayListState = rememberLazyListState()
    val activityListState = rememberLazyListState()
    var dayStripWidthPx by remember { mutableIntStateOf(0) }
    var listHeightPx by remember { mutableIntStateOf(0) }
    var didInitialDayScroll by remember { mutableStateOf(false) }
    var scrolledForDayKey by remember { mutableStateOf<Long?>(null) }

    // Center the initially selected day bubble in the horizontal day strip on open.
    LaunchedEffect(days.size, dayStripWidthPx) {
        if (didInitialDayScroll || days.isEmpty() || dayStripWidthPx <= 0) return@LaunchedEffect
        didInitialDayScroll = true
        val bubblePx = with(density) { 38.dp.roundToPx() }
        val offset = -((dayStripWidthPx - bubblePx) / 2).coerceAtLeast(0)
        dayListState.scrollToItem(selectedDayIndex, offset)
    }

    // Center the active clip vertically when the menu opens (or when re-selecting the playing day).
    LaunchedEffect(selectedDayKey, activeMotionIndex, listHeightPx) {
        val dayKey = selectedDayKey ?: return@LaunchedEffect
        if (scrolledForDayKey == dayKey || listHeightPx <= 0) return@LaunchedEffect
        scrolledForDayKey = dayKey
        if (activeMotionIndex >= 0) {
            val rowHeightPx = with(density) { 58.dp.roundToPx() }
            val offset = -((listHeightPx - rowHeightPx) / 2).coerceAtLeast(0)
            activityListState.scrollToItem(activeMotionIndex, offset)
        } else {
            activityListState.scrollToItem(0)
        }
    }

    // Prefetch thumbnails for the selected day's visible clips.
    LaunchedEffect(selectedDayKey, dayMotion.size, dayUnsure.size, filter, session.thumbnailsReady) {
        val times = if (filter == ClipFilter.UNSURE) {
            dayUnsure.take(ThumbReply.MAX_TIMES).map { it.startMs + 1_000 }
        } else {
            dayMotion.take(ThumbReply.MAX_TIMES).map(::pictureTime)
        }
        if (times.isNotEmpty()) session.wantThumbs(times, PICTURE_TOLERANCE)
    }

    Box(Modifier.fillMaxSize()) {
        // Dim scrim over the video on the left; tapping it closes the drawer.
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.45f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
        )

        // Right-side shadcn-styled landscape panel.
        Column(
            Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .width(370.dp)
                .clip(RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp))
                .background(Color(0xF5111113))
                .border(
                    1.dp,
                    Color(0xFF27272A),
                    RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp),
                )
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.End))
                // Absorb taps so touches inside the panel don't hit the video behind it.
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
        ) {
            // Top bar: sticky-pushing Month header + calendar day bubbles + close button.
            if (rec == null) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Recordings", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    IconButton(onClick = onCloseButton, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Filled.Close, "Close", tint = Secondary, modifier = Modifier.size(18.dp))
                    }
                }
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = Color.White, strokeWidth = 2.dp, modifier = Modifier.size(24.dp))
                }
                return@Column
            }

            if (days.isNotEmpty()) {
                CalendarDayStrip(
                    days = days,
                    monthGroups = monthGroups,
                    selectedIndex = selectedDayIndex,
                    listState = dayListState,
                    onMeasuredWidth = { dayStripWidthPx = it },
                    onSelectDay = { idx ->
                        val picked = days[idx]
                        selectedDayKey = picked.key
                        scope.launch {
                            // Keep the tapped day bubble comfortably in view.
                            val bubblePx = with(density) { 38.dp.roundToPx() }
                            val offset = -((dayStripWidthPx - bubblePx) / 2).coerceAtLeast(0)
                            dayListState.animateScrollToItem(idx, offset)
                        }
                    },
                    trailing = {
                        IconButton(onClick = onCloseButton, modifier = Modifier.size(26.dp)) {
                            Icon(Icons.Filled.Close, "Close", tint = Secondary, modifier = Modifier.size(16.dp))
                        }
                    },
                )
            } else {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("No recordings yet", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    IconButton(onClick = onCloseButton, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Filled.Close, "Close", tint = Secondary, modifier = Modifier.size(18.dp))
                    }
                }
            }

            HorizontalDivider(color = Color(0xFF27272A), thickness = 1.dp)

            // Selected day summary + compact filter chips.
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val heading = selectedDay?.let { Fmt.dayHeading(it.startMs) } ?: "Activity"
                Text(
                    heading,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Secondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                DrawerFilterChip("All", filter == ClipFilter.ALL) { filter = ClipFilter.ALL }
                DrawerFilterChip("People & Pets", filter == ClipFilter.DETECTED) { filter = ClipFilter.DETECTED }
                if (dayUnsureCount > 0 || filter == ClipFilter.UNSURE) {
                    val uLabel = if (dayUnsureCount > 0) "Unsure ($dayUnsureCount)" else "Unsure"
                    DrawerFilterChip(uLabel, filter == ClipFilter.UNSURE, activeColor = UnsureTint.copy(alpha = 0.28f), activeText = UnsureTint) {
                        filter = ClipFilter.UNSURE
                    }
                }
            }

            // Motion activity list for the selected day.
            LazyColumn(
                state = activityListState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .onSizeChanged { listHeightPx = it.height },
                contentPadding = PaddingValues(bottom = 12.dp),
            ) {
                if (filter == ClipFilter.UNSURE) {
                    if (dayUnsure.isEmpty()) {
                        item {
                            Text(
                                "No unsure clips on ${selectedDay?.let { Fmt.day(it.startMs) } ?: "this day"}.",
                                fontSize = 13.sp,
                                color = Secondary,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 16.dp),
                            )
                        }
                    } else {
                        itemsIndexed(dayUnsure, key = { _, u -> "fu:${u.eventId}" }) { _, u ->
                            @Suppress("UNUSED_VARIABLE") val version = session.thumbsVersion
                            val picT = u.startMs + 1_000
                            val th = session.thumbs.eventShot(picT, PICTURE_TOLERANCE)
                            if (th == null) {
                                LaunchedEffect(u.eventId, session.thumbnailsReady) {
                                    session.wantThumbs(listOf(picT), PICTURE_TOLERANCE)
                                }
                            }
                            val pct = (u.score * 100).toInt().coerceIn(0, 100)
                            val objName = u.objects.firstOrNull()?.replaceFirstChar { it.uppercase() }
                                ?: u.labels.firstOrNull { it != DetectClass.UNKNOWN }?.title
                                ?: "Motion"
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { onSelectClip(u.startMs) }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    Modifier.size(64.dp, 36.dp).clip(RoundedCornerShape(6.dp)).background(Color(0xFF1C1C1E)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (th != null) {
                                        Image(th.small.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                                    } else {
                                        Icon(Icons.Filled.QuestionMark, null, tint = UnsureTint, modifier = Modifier.size(18.dp))
                                    }
                                }
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Text(Fmt.time(context, u.startMs), fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                                        Capsule(UnsureTint.copy(alpha = 0.22f)) {
                                            Text("$objName $pct%", fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = UnsureTint, maxLines = 1)
                                        }
                                    }
                                    Text(Fmt.duration(max(1_000L, u.endMs - u.startMs)), fontSize = 12.sp, color = Secondary, maxLines = 1)
                                }
                                IconButton(onClick = { session.reviewClip(u, true) }, modifier = Modifier.size(32.dp)) {
                                    Icon(Icons.Filled.Check, "Keep", tint = KeepGreen, modifier = Modifier.size(18.dp))
                                }
                                IconButton(onClick = { session.reviewClip(u, false) }, modifier = Modifier.size(32.dp)) {
                                    Icon(Icons.Filled.Close, "Discard", tint = DiscardRed, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                } else {
                    if (dayMotion.isEmpty()) {
                        item {
                            Column(
                                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 18.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                val label = selectedDay?.let { Fmt.day(it.startMs) } ?: "this day"
                                Text(
                                    if (filter == ClipFilter.DETECTED) "No person or pet clips on $label." else "No motion activity on $label.",
                                    fontSize = 13.sp,
                                    color = Secondary,
                                )
                                if (selectedDay != null) {
                                    val daySpan = rec.spans.firstOrNull { it.endMs >= selectedDay.startMs && it.startMs < selectedDay.endMs }
                                    if (daySpan != null) {
                                        OutlinedButton(
                                            onClick = { onJumpToTime(max(daySpan.startMs, selectedDay.startMs)) },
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
                        itemsIndexed(dayMotion, key = { _, m -> "fm:${m.startMs}" }) { index, m ->
                            @Suppress("UNUSED_VARIABLE") val version = session.thumbsVersion
                            val th = session.thumbs.eventShot(pictureTime(m), PICTURE_TOLERANCE)
                            if (th == null) {
                                LaunchedEffect(m.startMs, session.thumbnailsReady) {
                                    session.wantThumbs(listOf(pictureTime(m)), PICTURE_TOLERANCE)
                                }
                            }
                            val isActive = index == activeMotionIndex
                            val rowBg = if (isActive) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f) else Color.Transparent
                            val rowBorder = if (isActive) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f) else Color.Transparent
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(rowBg)
                                    .border(1.dp, rowBorder, RoundedCornerShape(10.dp))
                                    .clickable { onSelectClip(m.startMs) }
                                    .padding(horizontal = 8.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    Modifier.size(64.dp, 36.dp).clip(RoundedCornerShape(5.dp)).background(Color(0xFF1C1C1E)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (th != null) {
                                        Image(th.small.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                                    } else {
                                        Icon(Icons.AutoMirrored.Filled.DirectionsWalk, null, tint = Motion, modifier = Modifier.size(18.dp))
                                    }
                                }
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            Fmt.time(context, m.startMs),
                                            fontSize = 14.sp,
                                            fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Medium,
                                            color = if (isActive) Color.White else Color(0xFFF4F4F5),
                                            maxLines = 1,
                                        )
                                        for (c in m.labels.filter { it != DetectClass.UNKNOWN }) {
                                            Capsule(Color.White.copy(alpha = 0.12f)) {
                                                Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                                                    Icon(c.icon, null, Modifier.size(10.dp))
                                                    Text(c.title, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                                }
                                            }
                                        }
                                    }
                                    Text(Fmt.relative(m.startMs), fontSize = 11.sp, color = Secondary, maxLines = 1)
                                }
                                Text(Fmt.duration(m.endMs - m.startMs), fontSize = 13.sp, color = if (isActive) Color.White else Secondary)
                                Spacer(Modifier.width(8.dp))
                                Icon(
                                    Icons.Filled.PlayCircle,
                                    null,
                                    tint = if (isActive) MaterialTheme.colorScheme.primary else Accent.copy(alpha = 0.85f),
                                    modifier = Modifier.size(22.dp),
                                )
                            }
                        }
                    }
                }
                if (session.loadingHistory) {
                    item {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = Secondary)
                            Text("Loading older days…", fontSize = 12.sp, color = Secondary)
                        }
                    }
                }
            }
        }
    }
}

/** Sticky-pushing Month label row + shadcn-style horizontal calendar bubble
 *  scrollbar. As the user scrolls backward past the 1st of a month (e.g. Dec 1),
 *  "Dec" travels right alongside the "1" bubble while "Nov" glides in from the
 *  left edge and sticks at top-left. */
@Composable
internal fun CalendarDayStrip(
    days: List<RecordedDay>,
    monthGroups: List<MonthGroup>,
    selectedIndex: Int,
    listState: androidx.compose.foundation.lazy.LazyListState,
    onMeasuredWidth: (Int) -> Unit,
    onSelectDay: (Int) -> Unit,
    horizontalPadding: androidx.compose.ui.unit.Dp = 12.dp,
    trailing: (@Composable () -> Unit)? = null,
) {
    val measurer = rememberTextMeasurer()
    val monthStyle = TextStyle(color = Color(0xFFA1A1AA), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    val primary = MaterialTheme.colorScheme.primary
    val labelWidths = remember(monthGroups) {
        monthGroups.associateWith { measurer.measure(it.label, monthStyle).size.width.toFloat() }
    }

    // Compute sticky-pushing X coordinates for every month group directly from LazyRow layoutInfo.
    val monthPositions by remember(monthGroups, labelWidths) {
        derivedStateOf {
            val info = listState.layoutInfo
            val visible = info.visibleItemsInfo
            val stickyX = info.beforeContentPadding.toFloat()
            if (visible.isEmpty()) {
                val g = monthGroups.lastOrNull()
                return@derivedStateOf if (g != null) listOf(g to stickyX) else emptyList()
            }
            val anchor = visible.first()
            val itemW = anchor.size.toFloat()
            val pitch = (anchor.size + info.mainAxisItemSpacing).toFloat()
            // Exact container-relative X of item 0 (accounts for contentPadding).
            val anchorX = (anchor.offset - info.viewportStartOffset).toFloat()
            val baseLeft = anchorX - anchor.index * pitch
            val viewportW = info.viewportSize.width.toFloat()

            monthGroups.mapNotNull { g ->
                val groupLeft = baseLeft + g.startIndex * pitch
                val groupRight = baseLeft + g.endIndex * pitch + itemW
                val labelW = labelWidths[g] ?: 32f
                val labelX = if (groupLeft >= stickyX) {
                    groupLeft
                } else {
                    min(stickyX, groupRight - labelW)
                }
                if (labelX + labelW < -8f || labelX > viewportW + 8f) null else g to labelX
            }
        }
    }

    Column(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 6.dp)) {
        // Row 1: Sticky-pushing month header (left) + optional trailing control (right).
        Row(
            Modifier.fillMaxWidth().padding(end = if (trailing != null) horizontalPadding - 4.dp else 0.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .weight(1f)
                    .height(22.dp)
                    .clipToBounds(),
                contentAlignment = Alignment.CenterStart,
            ) {
                for ((group, tx) in monthPositions) {
                    Text(
                        group.label,
                        style = monthStyle,
                        maxLines = 1,
                        modifier = Modifier.graphicsLayer { translationX = tx },
                    )
                }
            }
            trailing?.invoke()
        }

        Spacer(Modifier.height(4.dp))

        // Row 2: Horizontal shadcn-style calendar day bubbles.
        LazyRow(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .onSizeChanged { onMeasuredWidth(it.width) },
            contentPadding = PaddingValues(horizontal = horizontalPadding),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(days, key = { _, d -> d.key }) { index, day ->
                val selected = index == selectedIndex
                val isToday = DateUtils.isToday(day.startMs)
                val bg = if (selected) primary else Color(0xFF18181B)
                val borderColor = when {
                    selected -> primary
                    isToday -> primary.copy(alpha = 0.55f)
                    else -> Color(0xFF2E2E36)
                }
                val textColor = if (selected) Color.White else Color(0xFFE4E4E7)
                Box(
                    Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(bg)
                        .border(1.dp, borderColor, CircleShape)
                        .clickable { onSelectDay(index) }
                        .semantics { contentDescription = "${day.monthLabel} ${day.dayOfMonth}" },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "${day.dayOfMonth}",
                        fontSize = 13.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        color = textColor,
                    )
                    if (day.hasMotion || day.hasUnsure) {
                        val dotColor = when {
                            selected -> Color.White.copy(alpha = 0.9f)
                            day.hasMotion -> Motion
                            else -> UnsureTint
                        }
                        Box(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 4.dp)
                                .size(3.5.dp)
                                .clip(CircleShape)
                                .background(dotColor),
                        )
                    }
                }
            }
        }

        // Subtle thin horizontal scrollbar thumb when there are more days than fit on screen.
        val scrollFraction by remember(days.size) {
            derivedStateOf {
                val info = listState.layoutInfo
                val total = info.totalItemsCount
                val visible = info.visibleItemsInfo.size
                if (total <= visible || visible == 0) {
                    null
                } else {
                    val maxFirst = max(1, total - visible)
                    val pos = (listState.firstVisibleItemIndex.toFloat() / maxFirst).coerceIn(0f, 1f)
                    val thumbFrac = (visible.toFloat() / total.toFloat()).coerceIn(0.18f, 0.85f)
                    pos to thumbFrac
                }
            }
        }
        scrollFraction?.let { (pos, thumbFrac) ->
            Spacer(Modifier.height(5.dp))
            Canvas(Modifier.fillMaxWidth().padding(horizontal = horizontalPadding).height(2.5.dp)) {
                val trackW = size.width
                val thumbW = trackW * thumbFrac
                val thumbX = (trackW - thumbW) * pos
                val r = CornerRadius(size.height / 2f)
                drawRoundRect(Color.White.copy(alpha = 0.08f), Offset.Zero, size, r)
                drawRoundRect(Color.White.copy(alpha = 0.30f), Offset(thumbX, 0f), Size(thumbW, size.height), r)
            }
        }
    }
}

@Composable
private fun DrawerFilterChip(
    label: String,
    active: Boolean,
    activeColor: Color = Accent.copy(alpha = 0.28f),
    activeText: Color = Color.White,
    onClick: () -> Unit,
) {
    Text(
        label,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        color = if (active) activeText else Secondary,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (active) activeColor else Color(0xFF18181B))
            .border(1.dp, if (active) activeColor else Color(0xFF27272A), RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}
