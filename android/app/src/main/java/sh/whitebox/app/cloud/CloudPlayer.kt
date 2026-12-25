// Recordings played straight from the relay's cloud storage (Cloudflare R2),
// decrypted on this phone (iOS: Cloud/CloudPlayer.swift). Segments come as
// sealed `.wbrec` files, decrypted as they download so playback starts on the
// first keyframe; their H.264/H.265 frames go through MediaCodec onto a
// TextureView's surface and their Opus packets through MediaCodec into an
// AudioTrack, both paced by one clock. No WebRTC and no camera involved: it
// works with the camera offline, and the server only ever serves sealed bytes.
package sh.whitebox.app.cloud

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.PlaybackParams
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.TextureView
import java.net.HttpURLConnection
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import sh.whitebox.app.model.DebugLog
import sh.whitebox.kit.CloudClient
import sh.whitebox.kit.CloudSegmentMeta
import sh.whitebox.kit.DecryptedFrame
import sh.whitebox.kit.WbrecHeader
import sh.whitebox.kit.WbrecStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

private const val TAG = "whitebox"

class CloudPlayer {
    /** Downloading or decrypting: before the first frame, or waiting for the next segment. */
    var isLoading by mutableStateOf(false)
        private set

    /** Playing (or paused) from the cloud. */
    var isActive by mutableStateOf(false)
        private set
    var speed by mutableDoubleStateOf(1.0)
        private set
    var isPaused by mutableStateOf(false)
        private set

    /** The video's size once the decoder knows it. */
    var videoSize by mutableStateOf<IntSize?>(null)
        private set

    var onPosition: ((positionMs: Double, speed: Double, paused: Boolean) -> Unit)? = null
    var onEnded: (() -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())

    @Volatile private var surface: Surface? = null
    private var run: Run? = null
    private var muted = true

    /** What the view shows now (photos); set by CloudVideoView. Main thread only. */
    var snapshot: () -> Bitmap? = { null }

    /** The view's surface came or went (CloudVideoView). */
    fun attach(s: Surface?) {
        surface = s
        run?.surfaceChanged(s)
    }

    fun start(client: CloudClient, segments: List<CloudSegmentMeta>, atMs: Long, speed: Double, muted: Boolean) {
        stop()
        val ordered = segments.sortedBy { it.startMs }
        // The segment holding `atMs`, or one starting within 10 s after it.
        val first = ordered.indexOfFirst { it.endMs >= atMs }
        if (first < 0 || ordered[first].startMs > atMs + 10_000) {
            onError?.invoke("No cloud recording at that time.")
            return
        }
        this.speed = speed
        this.muted = muted
        isPaused = false
        isActive = true
        isLoading = true
        val r = Run(client, ordered, first, maxOf(atMs, ordered[first].startMs), speed, muted)
        run = r
        r.start()
    }

    fun pause(paused: Boolean) {
        if (!isActive) return
        isPaused = paused
        run?.setPaused(paused)
        onPosition?.invoke(currentPositionMs(), speed, paused)
    }

    fun changeSpeed(newSpeed: Double) {
        if (!isActive) return
        speed = newSpeed
        run?.setSpeed(newSpeed)
        onPosition?.invoke(currentPositionMs(), newSpeed, isPaused)
    }

    fun setMuted(m: Boolean) {
        muted = m
        run?.setMuted(m)
    }

    fun stop() {
        run?.cancel()
        run = null
        isLoading = false
        isActive = false
        isPaused = false
        videoSize = null
    }

    fun currentPositionMs(): Double = run?.positionMs() ?: 0.0

    /** A media clock in microseconds of the timeline (0 = `originMs`). */
    private class Clock {
        private var baseNs = 0L
        private var baseUs = 0L
        private var rate = 0.0

        @Synchronized fun set(us: Long, r: Double) {
            baseNs = System.nanoTime()
            baseUs = us
            rate = r
        }

        @Synchronized fun setRate(r: Double) = set(nowUs(), r)

        @Synchronized fun nowUs(): Long = baseUs + ((System.nanoTime() - baseNs) / 1000.0 * rate).toLong()
    }

    /** One playback, from `start` to `stop` (a new one for every seek). */
    private inner class Run(
        private val client: CloudClient,
        private val segments: List<CloudSegmentMeta>,
        private val firstIdx: Int,
        private val startMs: Long,
        speed: Double,
        muted: Boolean,
    ) {
        @Volatile var cancelled = false
        private val clock = Clock()
        private val began = System.nanoTime()
        /** The segment playing and the one after it, both downloading or downloaded. */
        @Volatile private var playing: Download? = null
        @Volatile private var upcoming: Download? = null
        @Volatile private var started = false
        @Volatile private var stalled = false
        @Volatile private var paused = false
        @Volatile private var rate = speed
        @Volatile private var muted = muted
        @Volatile private var originMs = startMs
        @Volatile private var lastVideoUs = 0L
        @Volatile private var video: MediaCodec? = null
        @Volatile private var audio: MediaCodec? = null
        @Volatile private var track: AudioTrack? = null
        private var noAudio = false
        private val audioQueue = ArrayBlockingQueue<Pair<ByteArray, Long>>(256)
        @Volatile private var videoOut: Thread? = null
        @Volatile private var audioIn: Thread? = null
        @Volatile private var audioOut: Thread? = null
        private val feeder = Thread({ feed() }, "cloud-feed")

        fun start() {
            feeder.start()
            main.postDelayed(::report, 500)
        }

        fun positionMs(): Double = originMs + if (started) clock.nowUs() / 1000.0 else 0.0

        private fun current() = run === this && !cancelled

        private fun report() {
            if (!current()) return
            if (started && !stalled) onPosition?.invoke(positionMs(), rate, paused)
            main.postDelayed(::report, 500)
        }

        private fun applyRate() = clock.setRate(if (!started || paused || stalled) 0.0 else rate)

        fun setPaused(p: Boolean) {
            paused = p
            applyRate()
            track?.let { t -> runCatching { if (p) t.pause() else t.play() } }
        }

        fun setSpeed(s: Double) {
            rate = s
            applyRate()
            if (s > 2.0) audioQueue.clear()
            track?.let { t ->
                runCatching {
                    if (s > 2.0) {
                        t.pause()
                        t.flush()
                    } else {
                        t.playbackParams = PlaybackParams().setSpeed(s.toFloat())
                        if (!paused) t.play()
                    }
                }
            }
        }

        fun setMuted(m: Boolean) {
            muted = m
            track?.let { t -> runCatching { t.setVolume(if (m) 0f else 1f) } }
        }

        fun surfaceChanged(s: Surface?) {
            val c = video ?: return
            if (s != null) runCatching { c.setOutputSurface(s) }
        }

        fun cancel() {
            cancelled = true
            playing?.cancel()
            upcoming?.cancel()
            audioQueue.clear()
            // Release off the main thread once the producer and output loops have let go.
            Thread({
                runCatching { feeder.join(500) }
                runCatching { audioIn?.join(500) }
                listOf(videoOut, audioOut).forEach { runCatching { it?.join(1_000) } }
                video?.let { runCatching { it.stop() }; runCatching { it.release() } }
                audio?.let { runCatching { it.stop() }; runCatching { it.release() } }
                track?.let { runCatching { it.pause() }; runCatching { it.flush() }; runCatching { it.release() } }
            }, "cloud-release").start()
        }

        private fun ui(block: () -> Unit) = main.post { if (current()) block() }

        private fun fail(message: String) = ui {
            stop()
            onError?.invoke(message)
        }

        private fun ended() = ui { onEnded?.invoke() }

        // MARK: feeding

        private fun feed() {
            var idx = firstIdx
            var seekMs = startMs
            var d = Download(client, segments[idx], seekMs)
            try {
                while (!cancelled) {
                    playing = d
                    val seg = segments[idx]
                    val next = idx + 1
                    val contiguous = next < segments.size && segments[next].startMs <= seg.endMs + 5_000
                    val frames = try {
                        feedSegment(seg, d, seekMs) {
                            // This one is in: fetch the next while it plays.
                            if (contiguous && upcoming == null) upcoming = Download(client, segments[next], segments[next].startMs)
                        }
                    } catch (e: Exception) {
                        if (cancelled) return
                        DebugLog.error("cloud", "Fetch segment ${seg.segKey} failed: $e")
                        upcoming?.cancel()
                        if (!started) fail("Could not load the cloud recording.") else ended()
                        return
                    }
                    d.cancel()
                    // An empty segment is skipped whether or not the next one follows on.
                    if (next >= segments.size || (frames > 0 && !contiguous)) break
                    idx = next
                    seekMs = segments[next].startMs
                    d = upcoming ?: Download(client, segments[next], seekMs)
                    upcoming = null
                }
                // Let what is queued play out.
                while (!cancelled && started && clock.nowUs() < lastVideoUs + 150_000) Thread.sleep(100)
                if (cancelled) return
                if (!started) fail("Could not decode the cloud recording.") else ended()
            } catch (_: InterruptedException) {
            } catch (e: Exception) {
                if (cancelled) return
                Log.w(TAG, "cloud: playback: $e")
                if (!started) fail("Could not play the cloud recording.") else ended()
            }
        }

        /** Waiting on the network: once what was queued has played, hold the playhead. */
        private fun waiting() {
            if (started && !stalled && clock.nowUs() >= lastVideoUs - 100_000) {
                stalled = true
                applyRate()
                ui { isLoading = true }
            }
        }

        /** Frame `i` of `d` once it has arrived; null at the segment's end. Throws if the download failed. */
        private fun frameAt(d: Download, i: Int): DecryptedFrame? {
            while (!cancelled) {
                d.frame(i, 30)?.let { f ->
                    // Going again after a stall once a second is in hand, or all of it.
                    if (stalled && (d.isComplete || d.aheadUs(i) >= 1_000_000)) {
                        stalled = false
                        applyRate()
                        ui { isLoading = false }
                    }
                    return f
                }
                if (d.ended(i)) {
                    d.error?.let { throw it }
                    return null
                }
                waiting()
            }
            return null
        }

        /** Plays one segment while it downloads; `loaded` runs once all of it is in.
         *  Returns how many frames it had. */
        private fun feedSegment(seg: CloudSegmentMeta, d: Download, seekMs: Long, loaded: () -> Unit): Int {
            var hdr: WbrecHeader? = null
            while (!cancelled && hdr == null) {
                hdr = d.header(30)
                if (hdr == null && d.ended(0)) {
                    d.error?.let { throw it }
                    return 0
                }
                if (hdr == null) waiting()
            }
            if (hdr == null) return 0
            // Anchor `basePts` on the first VIDEO frame (never an audio frame whose
            // hardware clock may have drifted seconds ahead of video).
            var firstVideo: DecryptedFrame? = null
            var scan = 0
            while (!cancelled && firstVideo == null) {
                val f = frameAt(d, scan) ?: return 0
                if (!f.isAudio) firstVideo = f
                scan++
            }
            val firstFrame = firstVideo ?: return 0
            // Wall time of a frame: the file's start plus its pts past the segment's
            // first. After a Range seek the first one read isn't the segment's
            // first; the keyframe index says what was.
            val basePts = d.basePtsUs ?: firstFrame.ptsUs
            val startWallUs = hdr.startWallMs * 1000
            fun wallUs(ptsUs: Long) = startWallUs + maxOf(0L, ptsUs - basePts)

            // Asked for a time partway in: begin at the keyframe the index picked,
            // else the last one at or before the asked time (+0.5 s).
            var from = 0
            if (!started && seekMs > seg.startMs) {
                val known = d.startKeyPtsUs
                val target = seekMs * 1000 + 500_000
                var best = -1
                var j = 0
                while (!cancelled) {
                    val f = frameAt(d, j) ?: break
                    if (!f.isAudio && f.keyframe) {
                        if (known != null) {
                            if (f.ptsUs >= known) {
                                best = j
                                break
                            }
                        } else if (wallUs(f.ptsUs) <= target) {
                            best = j
                        } else {
                            break
                        }
                    }
                    j++
                }
                if (best >= 0) {
                    from = best
                    originMs = wallUs((frameAt(d, best) ?: firstFrame).ptsUs) / 1000
                }
            }
            if (!started) DebugLog.info("cloud", "Cloud segment ${seg.segKey}: first frames in ${(System.nanoTime() - began) / 1_000_000} ms (h265=${hdr.h265})")
            var haveRef = false
            var lastVideoPtsUs: Long? = null
            // Signed offset (raw_audio_pts - video_pts) when the camera's audio and
            // video hardware clocks drifted apart, so audio aligns with video and
            // never stalls the feed loop in waitWindow().
            var audioSkewUs: Long? = null
            var prefetchedNext = false
            var i = from
            while (!cancelled) {
                val f = frameAt(d, i) ?: break
                d.release(i)
                i++
                // Only prefetch the next ~20 MB segment once this one has finished
                // downloading AND playback is within ~15 s of the segment boundary,
                // avoiding wasted downloads while the user scrubs/taps between clips.
                if (!prefetchedNext && d.isComplete) {
                    val remainingMs = seg.endMs - positionMs()
                    val prefetchWindowMs = if (rate > 2.0) 30_000.0 else 15_000.0
                    if (remainingMs <= prefetchWindowMs) {
                        prefetchedNext = true
                        loaded()
                    }
                }
                if (f.isAudio) {
                    val vPts = lastVideoPtsUs ?: continue
                    if (!started || rate > 2.0) continue
                    val rawDiff = f.ptsUs - vPts
                    val skew = audioSkewUs.let { prev ->
                        when {
                            prev == null -> (if (kotlin.math.abs(rawDiff) > 250_000L) rawDiff else 0L).also { audioSkewUs = it }
                            kotlin.math.abs((f.ptsUs - prev) - vPts) > 500_000L -> rawDiff.also { audioSkewUs = it }
                            else -> prev
                        }
                    }
                    val tUs = wallUs(f.ptsUs - skew) - originMs * 1000
                    // Never block video feeding on an audio codec/timestamp; drop outlier audio.
                    if (tUs < 0 || tUs > lastVideoUs + 500_000L) continue
                    enqueueAudio(f.data, tUs)
                    continue
                }
                val tUs = wallUs(f.ptsUs) - originMs * 1000
                if (tUs < 0) continue
                lastVideoPtsUs = f.ptsUs
                // Past 2× only keyframes; a skipped frame breaks the chain until the next one.
                if (!f.keyframe && (!haveRef || rate > 2.0)) {
                    haveRef = false
                    continue
                }
                if (f.keyframe) haveRef = true
                if (video == null && !configureVideo(hdr, f.data)) continue
                if (started) waitWindow(tUs)
                if (queue(video, f.data, tUs, if (f.keyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)) {
                    lastVideoUs = maxOf(lastVideoUs, tUs)
                }
            }
            if (!cancelled && !prefetchedNext && d.isComplete) loaded()
            return i
        }

        /** Hold back until `tUs` is within the decode window ahead of the clock. */
        private fun waitWindow(tUs: Long) {
            while (!cancelled) {
                val maxAhead = (maxOf(2.5, 1.5 * rate) * 1_000_000).toLong()
                if (tUs - clock.nowUs() <= maxAhead) return
                Thread.sleep(20)
            }
        }

        private fun queue(codec: MediaCodec?, data: ByteArray, tUs: Long, flags: Int): Boolean {
            val c = codec ?: return false
            while (!cancelled) {
                val i = try {
                    c.dequeueInputBuffer(10_000)
                } catch (_: IllegalStateException) {
                    return false
                }
                if (i < 0) continue
                val buf = c.getInputBuffer(i) ?: return false
                if (data.size > buf.capacity()) {
                    c.queueInputBuffer(i, 0, 0, tUs, 0)
                    return false
                }
                buf.clear()
                buf.put(data)
                c.queueInputBuffer(i, 0, data.size, tUs, flags)
                return true
            }
            return false
        }

        // MARK: video

        private fun configureVideo(hdr: WbrecHeader, keyframe: ByteArray): Boolean {
            val nals = splitAnnexB(keyframe)
            val mime = if (hdr.h265) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            val format = MediaFormat.createVideoFormat(mime, maxOf(hdr.width, 16), maxOf(hdr.height, 16))
            if (hdr.h265) {
                val params = listOf(32, 33, 34).map { t -> nals.firstOrNull { it.isNotEmpty() && (it[0].toInt() shr 1) and 0x3f == t } ?: return false }
                format.setByteBuffer("csd-0", ByteBuffer.wrap(params.fold(ByteArray(0)) { a, n -> a + START + n }))
            } else {
                val sps = nals.firstOrNull { it.isNotEmpty() && it[0].toInt() and 0x1f == 7 } ?: return false
                val pps = nals.firstOrNull { it.isNotEmpty() && it[0].toInt() and 0x1f == 8 } ?: return false
                format.setByteBuffer("csd-0", ByteBuffer.wrap(START + sps))
                format.setByteBuffer("csd-1", ByteBuffer.wrap(START + pps))
            }
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 shl 20)
            format.setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            format.setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (Build.VERSION.SDK_INT >= 30) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            // The view is put up when playback starts: give its surface a moment.
            var waited = 0
            while (surface == null && waited < 3_000 && !cancelled) {
                Thread.sleep(20)
                waited += 20
            }
            if (cancelled) return false
            val c = try {
                MediaCodec.createDecoderByType(mime).apply {
                    configure(format, surface, null, 0)
                    start()
                }
            } catch (e: Exception) {
                Log.w(TAG, "cloud: video decoder: $e")
                return false
            }
            video = c
            videoOut = Thread({ drainVideo(c) }, "cloud-video").apply { start() }
            return true
        }

        private fun drainVideo(c: MediaCodec) {
            val info = MediaCodec.BufferInfo()
            var statSinceNs = System.nanoTime()
            var statRendered = 0
            var statDropped = 0
            var lastRenderNs = 0L
            while (!cancelled) {
                val i = try {
                    c.dequeueOutputBuffer(info, 10_000)
                } catch (_: IllegalStateException) {
                    return
                }
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    runCatching {
                        val f = c.outputFormat
                        val w = if (f.containsKey("crop-right")) f.getInteger("crop-right") - f.getInteger("crop-left") + 1 else f.getInteger(MediaFormat.KEY_WIDTH)
                        val h = if (f.containsKey("crop-bottom")) f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1 else f.getInteger(MediaFormat.KEY_HEIGHT)
                        ui { videoSize = IntSize(w, h) }
                    }
                    continue
                }
                if (i < 0) continue
                val pts = info.presentationTimeUs
                if (!started) {
                    started = true
                    DebugLog.info("cloud", "Cloud playback showing after ${(System.nanoTime() - began) / 1_000_000} ms")
                    clock.set(pts, 0.0)
                    applyRate()
                    statSinceNs = System.nanoTime()
                    val at = positionMs()
                    ui {
                        isLoading = false
                        onPosition?.invoke(at, rate, paused)
                    }
                }
                while (!cancelled) {
                    val d = pts - clock.nowUs()
                    if (d <= 2_000) break
                    Thread.sleep((d / 1000).coerceIn(1, 5))
                }
                if (cancelled) {
                    runCatching { c.releaseOutputBuffer(i, false) }
                    return
                }
                // Far behind (a slow phone, a burst after waiting): drop to catch up,
                // but still render at least periodically so the picture never freezes.
                val nowNs = System.nanoTime()
                val lateUs = clock.nowUs() - pts
                val render = surface != null && (lateUs < 250_000 || lastRenderNs == 0L || nowNs - lastRenderNs >= 150_000_000L)
                if (runCatching { c.releaseOutputBuffer(i, render) }.isFailure) {
                    runCatching { c.releaseOutputBuffer(i, false) }
                    statDropped++
                } else if (render) {
                    lastRenderNs = nowNs
                    statRendered++
                } else {
                    statDropped++
                }
                val dtMs = (nowNs - statSinceNs) / 1_000_000L
                if (dtMs >= 4_000) {
                    val fps = statRendered * 1000.0 / dtMs
                    val aheadMs = (lastVideoUs - clock.nowUs()) / 1000L
                    DebugLog.info("cloud", "Cloud render: $statRendered rendered, $statDropped dropped in $dtMs ms (${"%.1f".format(fps)} fps, ahead ${aheadMs} ms)")
                    statSinceNs = nowNs
                    statRendered = 0
                    statDropped = 0
                }
            }
        }

        // MARK: audio

        /** Hand an Opus packet to the dedicated audio-input thread without ever
         *  blocking `cloud-feed`. Hardware video decoders can have 12+ frames
         *  (~400 ms) of output delay, whereas the Opus decoder only buffers
         *  ~100–160 ms; feeding audio synchronously on `cloud-feed` starves
         *  the video decoder's lookahead and causes late-frame drops. */
        private fun enqueueAudio(packet: ByteArray, tUs: Long) {
            if (noAudio) return
            if (audioIn == null) {
                audioIn = Thread({ feedAudio() }, "cloud-audio-in").apply { start() }
            }
            if (!audioQueue.offer(packet to tUs)) {
                audioQueue.poll()
                audioQueue.offer(packet to tUs)
            }
        }

        private fun feedAudio() {
            while (!cancelled && !noAudio) {
                val item = try {
                    audioQueue.poll(30, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    return
                } ?: continue
                if (rate > 2.0) continue
                queueAudio(item.first, item.second)
            }
        }

        private fun queueAudio(packet: ByteArray, tUs: Long) {
            if (noAudio) return
            if (audio == null) {
                audio = try {
                    MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).apply {
                        val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48_000, 1)
                        f.setByteBuffer("csd-0", ByteBuffer.wrap(opusHead()))
                        f.setByteBuffer("csd-1", nanos(0))
                        f.setByteBuffer("csd-2", nanos(80_000_000))
                        configure(f, null, null, 0)
                        start()
                    }
                } catch (e: Exception) {
                    // Keep going without sound.
                    Log.w(TAG, "cloud: audio decoder: $e")
                    noAudio = true
                    return
                }
                audioOut = Thread({ drainAudio(audio!!) }, "cloud-audio").apply { start() }
            }
            queue(audio, packet, tUs, 0)
        }

        private fun drainAudio(c: MediaCodec) {
            val info = MediaCodec.BufferInfo()
            var pcm = ByteArray(0)
            while (!cancelled) {
                val i = try {
                    c.dequeueOutputBuffer(info, 10_000)
                } catch (_: IllegalStateException) {
                    return
                }
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    runCatching { makeTrack(c.outputFormat) }
                    continue
                }
                if (i < 0) continue
                val t = track ?: runCatching { makeTrack(c.outputFormat) }.getOrNull()
                val pts = info.presentationTimeUs
                // Keep ~80 ms queued in AudioTrack so scheduling jitter doesn't underrun.
                while (!cancelled && pts - clock.nowUs() > 80_000) Thread.sleep(5)
                val late = clock.nowUs() - pts > 300_000
                if (!cancelled && t != null && !late && rate <= 2.0 && !paused && info.size > 0) {
                    val buf = c.getOutputBuffer(i)
                    if (buf != null) {
                        if (pcm.size < info.size) pcm = ByteArray(info.size)
                        buf.position(info.offset)
                        buf.get(pcm, 0, info.size)
                        runCatching { c.releaseOutputBuffer(i, false) }
                        runCatching { t.write(pcm, 0, info.size, AudioTrack.WRITE_BLOCKING) }
                        continue
                    }
                }
                runCatching { c.releaseOutputBuffer(i, false) }
            }
        }

        private fun makeTrack(f: MediaFormat): AudioTrack {
            track?.let { return it }
            val sampleRate = if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) f.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 48_000
            val channels = if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1
            val mask = if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val min = AudioTrack.getMinBufferSize(sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
            val t = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(min, sampleRate * channels * 2 / 5))
                .build()
            t.setVolume(if (muted) 0f else 1f)
            if (rate != 1.0 && rate <= 2.0) runCatching { t.playbackParams = PlaybackParams().setSpeed(rate.toFloat()) }
            if (!paused) t.play()
            track = t
            return t
        }
    }

    /** One segment downloading on its own thread: its frames can be read while
     *  the rest arrives, and a dropped connection picks up where it stopped. */
    private class Download(private val client: CloudClient, private val seg: CloudSegmentMeta, fromMs: Long) {
        private val lock = Object()
        private val frames = ArrayList<DecryptedFrame?>()
        private var header: WbrecHeader? = null
        private var complete = false
        @Volatile private var cancelled = false
        @Volatile private var stream: WbrecStream? = null
        @Volatile private var activeConn: HttpURLConnection? = null

        @Volatile var basePtsUs: Long? = null
            private set
        @Volatile var startKeyPtsUs: Long? = null
            private set
        @Volatile var error: Exception? = null
            private set

        /** Every frame is in (or the download failed). */
        @Volatile var isComplete = false
            private set

        init {
            Thread({ run(fromMs) }, "cloud-download").apply { isDaemon = true }.start()
        }

        private fun run(fromMs: Long) {
            var retries = 0
            val trackConn: (HttpURLConnection) -> Unit = { conn ->
                activeConn = conn
                if (cancelled) runCatching { conn.disconnect() }
            }
            try {
                var s = client.openSegment(seg, fromMs, trackConn)
                stream = s
                if (cancelled) {
                    runCatching { s.close() }
                    return
                }
                basePtsUs = s.basePtsUs
                startKeyPtsUs = s.startKeyPtsUs
                synchronized(lock) {
                    header = s.header
                    lock.notifyAll()
                }
                while (!cancelled) {
                    val f = try {
                        s.next()
                    } catch (e: IOException) {
                        // Dropped partway (mobile data): carry on from the last whole record.
                        if (cancelled || ++retries > 3) throw e
                        DebugLog.warn("cloud", "Segment ${seg.segKey} cut off at ${s.offset}: $e; resuming")
                        s.close()
                        Thread.sleep(400L * retries)
                        s = client.resumeSegment(seg, s, trackConn) ?: break
                        stream = s
                        continue
                    } ?: break
                    synchronized(lock) {
                        frames.add(f)
                        lock.notifyAll()
                    }
                }
            } catch (e: Exception) {
                if (!cancelled) error = e
            } finally {
                runCatching { stream?.close() }
                activeConn = null
                synchronized(lock) {
                    complete = true
                    isComplete = true
                    lock.notifyAll()
                }
            }
        }

        /** The file header, waiting up to `waitMs` for it. */
        fun header(waitMs: Long): WbrecHeader? = synchronized(lock) {
            if (header == null && !complete) lock.wait(waitMs)
            header
        }

        /** Frame `i`, waiting up to `waitMs` for it; null if it isn't here yet (or never will be: [ended]). */
        fun frame(i: Int, waitMs: Long): DecryptedFrame? = synchronized(lock) {
            if (i >= frames.size && !complete) lock.wait(waitMs)
            frames.getOrNull(i)
        }

        /** No frame `i` is coming. */
        fun ended(i: Int): Boolean = synchronized(lock) { complete && i >= frames.size }

        /** How far past frame `i` the download has got, in pts. */
        fun aheadUs(i: Int): Long = synchronized(lock) {
            val at = frames.getOrNull(i)?.ptsUs ?: return 0
            (frames.lastOrNull()?.ptsUs ?: at) - at
        }

        /** Frame `i` has been played: let its memory go (it is never read again). */
        fun release(i: Int) = synchronized(lock) {
            if (i < frames.size) frames[i] = null
        }

        fun cancel() {
            cancelled = true
            // Closing the active connection unblocks a connect/read in progress immediately.
            val c = activeConn
            val s = stream
            Thread {
                runCatching { c?.disconnect() }
                runCatching { s?.close() }
            }.start()
        }
    }

    private companion object {
        val START = byteArrayOf(0, 0, 0, 1)

        /** Annex-B access unit → NAL units (start codes removed). */
        fun splitAnnexB(data: ByteArray): List<ByteArray> {
            val out = ArrayList<ByteArray>()
            var i = 0
            var start = -1
            val n = data.size
            while (i < n) {
                val sc = when {
                    i + 3 < n && data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() -> 4
                    i + 2 < n && data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte() -> 3
                    else -> 0
                }
                if (sc == 0) {
                    i++
                    continue
                }
                if (start in 0 until i) out.add(data.copyOfRange(start, i))
                i += sc
                start = i
            }
            if (start in 0 until n) out.add(data.copyOfRange(start, n))
            return out
        }

        /** RFC 7845 identification header: mono, 48 kHz, no pre-skip or gain. */
        fun opusHead(): ByteArray = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusHead".toByteArray())
            put(1)
            put(1)
            putShort(0)
            putInt(48_000)
            putShort(0)
            put(0)
        }.array()

        fun nanos(ns: Long): ByteBuffer = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(ns).apply { flip() }
    }
}

/** The cloud player's picture, fitted or filling (cropped) like the live view. */
@Composable
fun CloudVideoView(player: CloudPlayer, fill: Boolean, modifier: Modifier = Modifier) {
    DisposableEffect(player) {
        onDispose {
            player.attach(null)
            player.snapshot = { null }
        }
    }
    BoxWithConstraints(modifier.clipToBounds(), contentAlignment = Alignment.Center) {
        val size = player.videoSize ?: IntSize(16, 9)
        val ratio = size.width.toFloat() / size.height
        val wider = maxWidth / maxHeight > ratio
        val (w, h) = if (wider != fill) (maxHeight * ratio) to maxHeight else maxWidth to (maxWidth / ratio)
        Box(Modifier.requiredSize(w, h)) {
            AndroidView(
                factory = { ctx ->
                    TextureView(ctx).apply {
                        val view = this
                        player.snapshot = { if (view.isAvailable) view.bitmap else null }
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            private var s: Surface? = null

                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                                s = Surface(st).also(player::attach)
                            }

                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {}

                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                player.attach(null)
                                s?.release()
                                s = null
                                return true
                            }

                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                        }
                    }
                },
                modifier = Modifier.requiredSize(w, h),
            )
        }
    }
}
