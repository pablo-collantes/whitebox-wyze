// End-to-end encrypted Cloudflare R2 cloud storage client & decryptor.
// Byte-for-byte compatible with crates/wb-trust/src/cloud.rs,
// crates/wb-media/src/{container,thumbs}.rs, and iOS WhiteboxKit/Cloud.swift.
package sh.whitebox.kit

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class CloudKeyringEntry(val device: String, val enc: String, val ct: String)

data class CloudKeyring(
    val v: Int,
    val camera: String,
    val updatedMs: Long,
    val currentEpoch: Int,
    val entries: List<CloudKeyringEntry>,
    val sig: String,
) {
    companion object {
        fun from(o: JsonObject): CloudKeyring = CloudKeyring(
            v = o["v"]!!.jsonPrimitive.int,
            camera = o["camera"]!!.jsonPrimitive.content,
            updatedMs = o["updated_ms"]!!.jsonPrimitive.long,
            currentEpoch = o["current_epoch"]!!.jsonPrimitive.int,
            entries = o["entries"]!!.jsonArray.map {
                val e = it.jsonObject
                CloudKeyringEntry(
                    e["device"]!!.jsonPrimitive.content,
                    e["enc"]!!.jsonPrimitive.content,
                    e["ct"]!!.jsonPrimitive.content,
                )
            },
            sig = o["sig"]!!.jsonPrimitive.content,
        )
    }
}

data class CloudSegmentMeta(
    val startMs: Long,
    val endMs: Long,
    val bytes: Long,
    val idxBytes: Long,
    val thmBytes: Long,
    val epoch: Int,
    val segmentClass: String,
    val segKey: String,
    val idxKey: String?,
    val thmKey: String?,
    /** Inline keyframe seek table `[[pts_us, file_offset], ...]` (saves the `.wbidx` GET). */
    val kf: List<List<Long>>? = null,
) {
    companion object {
        fun from(o: JsonObject) = CloudSegmentMeta(
            startMs = o["start_ms"]!!.jsonPrimitive.long,
            endMs = o["end_ms"]!!.jsonPrimitive.long,
            bytes = o["bytes"]!!.jsonPrimitive.long,
            idxBytes = o["idx_bytes"]?.jsonPrimitive?.long ?: 0L,
            thmBytes = o["thm_bytes"]?.jsonPrimitive?.long ?: 0L,
            epoch = o["epoch"]!!.jsonPrimitive.int,
            segmentClass = o["class"]!!.jsonPrimitive.content,
            segKey = o["seg_key"]!!.jsonPrimitive.content,
            idxKey = o["idx_key"]?.takeIf { it.jsonPrimitive.isString }?.jsonPrimitive?.content,
            thmKey = o["thm_key"]?.takeIf { it.jsonPrimitive.isString }?.jsonPrimitive?.content,
            kf = (o["kf"] as? JsonArray)?.map { pair -> pair.jsonArray.map { it.jsonPrimitive.long } },
        )
    }
}

data class CloudMotionMeta(val startMs: Long, val endMs: Long, val peak: Long, val labels: List<String>) {
    companion object {
        fun from(o: JsonObject) = CloudMotionMeta(
            startMs = o["start_ms"]!!.jsonPrimitive.long,
            endMs = o["end_ms"]!!.jsonPrimitive.long,
            peak = o["peak"]!!.jsonPrimitive.long,
            labels = (o["labels"] as? JsonArray)?.map { it.jsonPrimitive.content } ?: emptyList(),
        )
    }
}

data class CloudManifest(
    val bucket: Long,
    val updatedMs: Long,
    val segments: List<CloudSegmentMeta>,
    val motion: List<CloudMotionMeta>,
) {
    companion object {
        fun from(o: JsonObject) = CloudManifest(
            bucket = o["bucket"]!!.jsonPrimitive.long,
            updatedMs = o["updated_ms"]!!.jsonPrimitive.long,
            segments = o["segments"]!!.jsonArray.map { CloudSegmentMeta.from(it.jsonObject) },
            motion = (o["motion"] as? JsonArray)?.map { CloudMotionMeta.from(it.jsonObject) } ?: emptyList(),
        )
    }
}

data class CloudManifestEnvelope(
    val v: Int,
    val camera: String,
    val bucket: Long,
    val epoch: Int,
    val updatedMs: Long,
    val blob: String,
    val sig: String,
) {
    companion object {
        fun from(o: JsonObject) = CloudManifestEnvelope(
            v = o["v"]!!.jsonPrimitive.int,
            camera = o["camera"]!!.jsonPrimitive.content,
            bucket = o["bucket"]!!.jsonPrimitive.long,
            epoch = o["epoch"]!!.jsonPrimitive.int,
            updatedMs = o["updated_ms"]!!.jsonPrimitive.long,
            blob = o["blob"]!!.jsonPrimitive.content,
            sig = o["sig"]!!.jsonPrimitive.content,
        )
    }
}

/** Something a paired analyser (a computer running a larger detector over the
 *  backups: web/selfhost/analyzer) found. `labels` are [DetectClass] wire names.
 *  `status` is `"confirmed"` (default), `"unsure"`, `"kept"`, or `"discarded"`. */
data class CloudAnalysisEvent(
    val startMs: Long,
    val endMs: Long,
    val labels: List<String>,
    val objects: List<String>,
    val score: Double,
    val eventId: String? = null,
    val status: String = "confirmed",
    val avgScore: Double? = null,
    val bbox: List<Double>? = null,
) {
    val isUnsure: Boolean get() = status == "unsure"
    val isKept: Boolean get() = status == "kept"
    val isDiscarded: Boolean get() = status == "discarded"

    companion object {
        fun from(o: JsonObject) = CloudAnalysisEvent(
            startMs = o["start_ms"]!!.jsonPrimitive.long,
            endMs = o["end_ms"]!!.jsonPrimitive.long,
            labels = (o["labels"] as? JsonArray)?.map { it.jsonPrimitive.content } ?: emptyList(),
            objects = (o["objects"] as? JsonArray)?.map { it.jsonPrimitive.content } ?: emptyList(),
            score = o["score"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0,
            eventId = o["event_id"]?.takeIf { it.jsonPrimitive.isString }?.jsonPrimitive?.content,
            status = o["status"]?.takeIf { it.jsonPrimitive.isString }?.jsonPrimitive?.content ?: "confirmed",
            avgScore = o["avg_score"]?.jsonPrimitive?.content?.toDoubleOrNull(),
            bbox = (o["bbox"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.content.toDoubleOrNull() }?.takeIf { it.size == 4 },
        )
    }
}

/** One hour bucket's analysis: inside `analyzed`, `events` is everything the
 *  analyser found, so the camera's motion there without one was noise.
 *  `prunedStarts` lists segment `startMs` values pruned from cloud storage. */
data class CloudAnalysis(
    val bucket: Long,
    val updatedMs: Long,
    val model: String,
    val analyzed: List<Pair<Long, Long>>,
    val events: List<CloudAnalysisEvent>,
    val prunedStarts: List<Long> = emptyList(),
) {
    companion object {
        fun from(o: JsonObject) = CloudAnalysis(
            bucket = o["bucket"]!!.jsonPrimitive.long,
            updatedMs = o["updated_ms"]!!.jsonPrimitive.long,
            model = o["model"]?.jsonPrimitive?.content ?: "",
            analyzed = (o["analyzed"] as? JsonArray)?.mapNotNull { r ->
                val a = r.jsonArray
                if (a.size >= 2) a[0].jsonPrimitive.long to a[1].jsonPrimitive.long else null
            } ?: emptyList(),
            events = (o["events"] as? JsonArray)?.map { CloudAnalysisEvent.from(it.jsonObject) } ?: emptyList(),
            prunedStarts = (o["pruned_starts"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.content.toLongOrNull() } ?: emptyList(),
        )
    }
}

/** A user Keep/Discard review decision stored on the self-hosted cloud server. */
data class ClipFeedbackItem(
    val eventId: String,
    val bucket: Long,
    val startMs: Long,
    val endMs: Long,
    val decision: String,
    val labels: List<String> = emptyList(),
    val objects: List<String> = emptyList(),
    val score: Double = 0.0,
    val bbox: List<Double>? = null,
    val updatedMs: Long = 0L,
) {
    companion object {
        fun from(o: JsonObject) = ClipFeedbackItem(
            eventId = o["event_id"]!!.jsonPrimitive.content,
            bucket = o["bucket"]!!.jsonPrimitive.long,
            startMs = o["start_ms"]!!.jsonPrimitive.long,
            endMs = o["end_ms"]!!.jsonPrimitive.long,
            decision = o["decision"]!!.jsonPrimitive.content,
            labels = (o["labels"] as? JsonArray)?.map { it.jsonPrimitive.content } ?: emptyList(),
            objects = (o["objects"] as? JsonArray)?.map { it.jsonPrimitive.content } ?: emptyList(),
            score = o["score"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0,
            bbox = (o["bbox"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.content.toDoubleOrNull() }?.takeIf { it.size == 4 },
            updatedMs = o["updated_ms"]?.jsonPrimitive?.long ?: 0L,
        )
    }
}

data class CloudAnalysisEnvelope(
    val v: Int,
    val camera: String,
    val bucket: Long,
    val epoch: Int,
    val updatedMs: Long,
    val by: String,
    val blob: String,
) {
    companion object {
        fun from(o: JsonObject) = CloudAnalysisEnvelope(
            v = o["v"]!!.jsonPrimitive.int,
            camera = o["camera"]!!.jsonPrimitive.content,
            bucket = o["bucket"]!!.jsonPrimitive.long,
            epoch = o["epoch"]!!.jsonPrimitive.int,
            updatedMs = o["updated_ms"]!!.jsonPrimitive.long,
            by = o["by"]!!.jsonPrimitive.content,
            blob = o["blob"]!!.jsonPrimitive.content,
        )
    }
}

data class CloudCameraUsage(
    val camera: String,
    val usedBytes: Long,
    val quotaBytes: Long,
    val objectCount: Long,
    val segmentCount: Long,
    val oldestMs: Long?,
    val newestMs: Long?,
) {
    companion object {
        fun from(o: JsonObject) = CloudCameraUsage(
            camera = o["camera"]!!.jsonPrimitive.content,
            usedBytes = o["used_bytes"]!!.jsonPrimitive.long,
            quotaBytes = o["quota_bytes"]!!.jsonPrimitive.long,
            objectCount = o["object_count"]!!.jsonPrimitive.long,
            segmentCount = o["segment_count"]!!.jsonPrimitive.long,
            oldestMs = o["oldest_ms"]?.takeIf { it.jsonPrimitive.content != "null" }?.jsonPrimitive?.long,
            newestMs = o["newest_ms"]?.takeIf { it.jsonPrimitive.content != "null" }?.jsonPrimitive?.long,
        )
    }
}

data class CloudUsageResponse(
    val totalUsedBytes: Long,
    val totalQuotaBytes: Long,
    val cameras: List<CloudCameraUsage>,
) {
    companion object {
        fun from(o: JsonObject) = CloudUsageResponse(
            totalUsedBytes = o["total_used_bytes"]!!.jsonPrimitive.long,
            totalQuotaBytes = o["total_quota_bytes"]!!.jsonPrimitive.long,
            cameras = o["cameras"]!!.jsonArray.map { CloudCameraUsage.from(it.jsonObject) },
        )
    }
}

object CloudCrypto {
    private val keyringSigContext = "whitebox.v2 cloud-keyring\u0000".utf8()
    private val manifestKeyInfo = "whitebox.v2 cloud-manifest"
    private val manifestAadPrefix = "whitebox.v2 cloud-manifest\u0000".utf8()
    private val manifestSigContext = "whitebox.v2 cloud-manifest-sig\u0000".utf8()
    private val analysisKeyInfo = "whitebox.v2 cloud-analysis"
    private val analysisAadPrefix = "whitebox.v2 cloud-analysis\u0000".utf8()
    private val recInfo = "whitebox.v1 recording".utf8()
    private val thumbInfo = "whitebox.v1 thumbnail".utf8()

    private fun keyringSigningBytes(kr: CloudKeyring): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        for (e in kr.entries.sortedBy { it.device }) {
            digest.update(e.device.utf8())
            digest.update(byteArrayOf(0))
            digest.update(e.enc.utf8())
            digest.update(byteArrayOf(0))
            digest.update(e.ct.utf8())
            digest.update(byteArrayOf(0x0a))
        }
        val out = ByteArrayOutputStream()
        out.write(keyringSigContext)
        out.write(kr.camera.utf8()); out.write(0)
        out.write(kr.updatedMs.toString().utf8()); out.write(0)
        out.write(kr.currentEpoch.toString().utf8()); out.write(0)
        out.write(digest.digest())
        return out.toByteArray()
    }

    fun openKeyring(kr: CloudKeyring, keys: DeviceKeys, cameraSigPub: ByteArray): Map<Int, ByteArray> {
        if (kr.v != 1) throw TrustError.Rejected("unsupported cloud keyring version")
        val camId = Trust.keyID(cameraSigPub)
        if (kr.camera != camId) throw TrustError.Rejected("keyring is for another camera")
        val sig = kr.sig.fromB64u() ?: throw TrustError.Encoding("keyring sig")
        if (!P256.verify(cameraSigPub, keyringSigningBytes(kr), sig)) throw TrustError.BadSignature()

        val myId = keys.id
        val entry = kr.entries.firstOrNull { it.device == myId }
            ?: throw TrustError.Rejected("this device is not in the cloud keyring")
        val enc = entry.enc.fromB64u() ?: throw TrustError.Encoding("keyring enc")
        val ct = entry.ct.fromB64u() ?: throw TrustError.Encoding("keyring ct")
        val (innerSig, body) = Trust.open(enc, ct, keys)
        if (!P256.verify(cameraSigPub, Trust.signedBytes(enc, body), innerSig)) throw TrustError.BadSignature()

        val payload = Json.parseToJsonElement(body.decodeToString()).jsonObject
        if (payload["camera"]?.jsonPrimitive?.content != camId || payload["device"]?.jsonPrimitive?.content != myId) {
            throw TrustError.Rejected("keyring identity mismatch")
        }
        val map = LinkedHashMap<Int, ByteArray>()
        for (item in payload["epochs"]!!.jsonArray) {
            val eo = item.jsonObject
            val ep = eo["epoch"]!!.jsonPrimitive.int
            val raw = eo["key"]!!.jsonPrimitive.content.fromB64u() ?: throw TrustError.Encoding("epoch key")
            if (raw.size != 32) throw TrustError.Encoding("epoch key length")
            map[ep] = raw
        }
        return map
    }

    fun openManifest(env: CloudManifestEnvelope, cameraSigPub: ByteArray, epochKey: ByteArray): CloudManifest {
        if (env.v != 1) throw TrustError.Rejected("unsupported manifest version")
        val camId = Trust.keyID(cameraSigPub)
        if (env.camera != camId) throw TrustError.Rejected("manifest is for another camera")
        val sigMsg = ByteArrayOutputStream().apply {
            write(manifestSigContext)
            write(env.camera.utf8()); write(0)
            write(env.bucket.toString().utf8()); write(0)
            write(env.epoch.toString().utf8()); write(0)
            write(env.updatedMs.toString().utf8()); write(0)
            write(env.blob.utf8())
        }.toByteArray()
        val sig = env.sig.fromB64u() ?: throw TrustError.Encoding("manifest sig")
        if (!P256.verify(cameraSigPub, sigMsg, sig)) throw TrustError.BadSignature()

        val raw = env.blob.fromB64u() ?: throw TrustError.Open()
        val derived = Hkdf.derive(epochKey, manifestKeyInfo, 32)
        val aad = ByteArrayOutputStream().apply {
            write(manifestAadPrefix)
            write(env.camera.utf8()); write(0)
            write(env.bucket.toString().utf8()); write(0)
            write(env.epoch.toString().utf8())
        }.toByteArray()
        val pt = AesGcm.openBox(derived, raw, aad)
        val manifest = CloudManifest.from(Json.parseToJsonElement(pt.decodeToString()).jsonObject)
        if (manifest.bucket != env.bucket) throw TrustError.Rejected("manifest bucket mismatch")
        return manifest
    }

    /** An analyser's findings (wb-trust `open_analysis`): AES-256-GCM under the
     *  bucket's epoch key, bound to the camera, bucket, epoch and analyser. */
    fun openAnalysis(env: CloudAnalysisEnvelope, cameraId: String, epochKey: ByteArray): CloudAnalysis {
        if (env.v != 1) throw TrustError.Rejected("unsupported analysis version")
        if (env.camera != cameraId) throw TrustError.Rejected("analysis is for another camera")
        val raw = env.blob.fromB64u() ?: throw TrustError.Open()
        val aad = ByteArrayOutputStream().apply {
            write(analysisAadPrefix)
            write(env.camera.utf8()); write(0)
            write(env.bucket.toString().utf8()); write(0)
            write(env.epoch.toString().utf8()); write(0)
            write(env.by.utf8())
        }.toByteArray()
        val pt = AesGcm.openBox(Hkdf.derive(epochKey, analysisKeyInfo, 32), raw, aad)
        val a = CloudAnalysis.from(Json.parseToJsonElement(pt.decodeToString()).jsonObject)
        if (a.bucket != env.bucket) throw TrustError.Rejected("analysis bucket mismatch")
        return a
    }

    /** Per-file ChaCha20-Poly1305 key: `HKDF-SHA256(epochKey, salt = fileId, info)`. */
    fun fileKey(epochKey: ByteArray, fileId: ByteArray, isThumb: Boolean): ByteArray =
        Hkdf.expand(Hkdf.extract(fileId, epochKey), if (isThumb) thumbInfo else recInfo, 32)

    /** One sealed record: nonce = its file offset (LE u64, zero-padded), AAD = its header. */
    fun openRecord(fileKey: ByteArray, offset: Long, recHeader: ByteArray, sealedBody: ByteArray): ByteArray {
        val nonce = ByteArray(12)
        for (i in 0 until 8) nonce[i] = ((offset ushr (8 * i)) and 0xff).toByte()
        return try {
            val cipher = chacha()
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(fileKey, "ChaCha20"), IvParameterSpec(nonce))
            cipher.updateAAD(recHeader)
            cipher.doFinal(sealedBody)
        } catch (_: Exception) {
            throw TrustError.Open()
        }
    }

    fun openChaChaRecord(epochKey: ByteArray, fileId: ByteArray, isThumb: Boolean, offset: Long, recHeader: ByteArray, sealedBody: ByteArray): ByteArray =
        openRecord(fileKey(epochKey, fileId, isThumb), offset, recHeader, sealedBody)

    /** Android's Conscrypt names it "ChaCha20/Poly1305/NoPadding"; the JDK, "ChaCha20-Poly1305". */
    private fun chacha(): Cipher =
        runCatching { Cipher.getInstance("ChaCha20/Poly1305/NoPadding") }.getOrNull() ?: Cipher.getInstance("ChaCha20-Poly1305")
}

// MARK: - Sealed .wbrec / .wbthm readers (wb-media container.rs, thumbs.rs)

class DecryptedFrame(val isAudio: Boolean, val keyframe: Boolean, val ptsUs: Long, val data: ByteArray)

class WbrecHeader(
    val h265: Boolean,
    val width: Int,
    val height: Int,
    val startWallMs: Long,
    val sealed: Boolean,
    val keyEpoch: Int,
    val fileId: ByteArray,
    val headerLen: Int,
)

object WbrecReader {
    fun parseHeader(data: ByteArray): WbrecHeader {
        if (data.size < 32 || !data.startsWith("WBR1")) throw TrustError.Encoding("not a .wbrec file")
        val (headerLen, epoch) = when (data[4].toInt()) {
            1 -> 32 to 0
            2 -> {
                if (data.size < 36) throw TrustError.Encoding("short v2 header")
                36 to le32(data, 32).toInt()
            }
            else -> throw TrustError.Encoding("unsupported .wbrec version")
        }
        return WbrecHeader(
            h265 = data[6].toInt() == 2,
            width = le16(data, 8),
            height = le16(data, 10),
            startWallMs = le64(data, 12),
            sealed = (data[5].toInt() and 3) != 0,
            keyEpoch = epoch,
            fileId = data.copyOfRange(20, 32),
            headerLen = headerLen,
        )
    }

    /** Decrypt every complete record in `slice`, which starts at `baseOffset` in the file. */
    fun decryptRecords(header: WbrecHeader, slice: ByteArray, baseOffset: Long, epochKeys: Map<Int, ByteArray>): List<DecryptedFrame> {
        val key = if (header.sealed) {
            val raw = epochKeys[header.keyEpoch] ?: throw TrustError.Open()
            CloudCrypto.fileKey(raw, header.fileId, isThumb = false)
        } else null
        val out = ArrayList<DecryptedFrame>()
        var pos = 0
        while (pos + 14 <= slice.size) {
            val recHdr = slice.copyOfRange(pos, pos + 14)
            val len = le32(recHdr, 10).toInt()
            if (len < 0 || pos + 14 + len > slice.size) break
            val body = slice.copyOfRange(pos + 14, pos + 14 + len)
            val plain = if (key != null) {
                if (body.size < 16) throw TrustError.Open()
                CloudCrypto.openRecord(key, baseOffset + pos, recHdr, body)
            } else body
            out.add(DecryptedFrame(recHdr[0].toInt() != 0, (recHdr[1].toInt() and 1) != 0, le64(recHdr, 2), plain))
            pos += 14 + len
        }
        return out
    }

    /** A `.wbidx` keyframe index as `(ptsUs, fileOffset)` pairs. */
    fun parseIndex(data: ByteArray): List<Pair<Long, Long>> {
        if (data.size < 8 || !data.startsWith("WBI1")) return emptyList()
        val n = le32(data, 4).toInt()
        if (n < 0 || data.size != 8 + n * 16) return emptyList()
        return List(n) { i -> le64(data, 8 + i * 16) to le64(data, 16 + i * 16) }
    }
}

/** A `.wbrec` read as it arrives, one record per [next], so playback can start
 *  on the first keyframe instead of after the whole segment has downloaded. */
class WbrecStream(
    val header: WbrecHeader,
    /** pts of the segment's first keyframe (its index), when this starts partway
     *  into the file; null: the first frame read is the segment's first. */
    val basePtsUs: Long?,
    /** Start at the video keyframe with this pts (the index's pick for the asked time), when known. */
    val startKeyPtsUs: Long?,
    input: InputStream,
    /** File offset of the first record in `input`. */
    startOffset: Long,
    epochKeys: Map<Int, ByteArray>,
    private val onClose: () -> Unit = {},
) : Closeable {
    private val input = if (input is BufferedInputStream) input else BufferedInputStream(input, 64 * 1024)
    private val key = if (header.sealed) {
        CloudCrypto.fileKey(epochKeys[header.keyEpoch] ?: throw TrustError.Open(), header.fileId, isThumb = false)
    } else null

    /** File offset of the next record: where to pick up if the connection drops. */
    var offset = startOffset
        private set

    /** True once the underlying stream reached clean EOF (so HTTP keep-alive can reuse the socket). */
    var eofReached = false
        private set

    /** The next frame; null at the end of the file. A record cut off partway throws [EOFException]. */
    fun next(): DecryptedFrame? {
        val rec = ByteArray(REC_HEADER)
        when (readFully(rec)) {
            0 -> {
                eofReached = true
                return null
            }
            REC_HEADER -> {}
            else -> throw EOFException("record header cut off at $offset")
        }
        val len = le32(rec, 10)
        if (len < 0 || len > MAX_RECORD) throw TrustError.Encoding("record length $len")
        val body = ByteArray(len.toInt())
        if (readFully(body) != body.size) throw EOFException("record cut off at $offset")
        val plain = if (key != null) {
            if (body.size < 16) throw TrustError.Open()
            CloudCrypto.openRecord(key, offset, rec, body)
        } else body
        offset += REC_HEADER + len
        return DecryptedFrame(rec[0].toInt() != 0, (rec[1].toInt() and 1) != 0, le64(rec, 2), plain)
    }

    private fun readFully(buf: ByteArray): Int {
        var n = 0
        while (n < buf.size) {
            val r = input.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        return n
    }

    override fun close() {
        runCatching { input.close() }
        onClose()
    }

    companion object {
        private const val REC_HEADER = 14
        private const val MAX_RECORD = 16L shl 20

        /** The file header off the front of a whole-file stream. */
        fun readHeader(input: InputStream): WbrecHeader {
            val head = ByteArray(36)
            var n = 0
            while (n < 32) {
                val r = input.read(head, n, 32 - n)
                if (r < 0) throw TrustError.Encoding("short .wbrec header")
                n += r
            }
            if (head[4].toInt() == 2) {
                while (n < 36) {
                    val r = input.read(head, n, 36 - n)
                    if (r < 0) throw TrustError.Encoding("short v2 header")
                    n += r
                }
            }
            return WbrecReader.parseHeader(head.copyOf(n))
        }
    }
}

object WbthmReader {
    class Entry(val wallMs: Long, val motion: Boolean, val jpeg: ByteArray)

    /** Decrypt every picture in a `.wbthm` file. */
    fun decryptAll(data: ByteArray, epochKeys: Map<Int, ByteArray>): List<Entry> {
        if (data.size < 32 || !data.startsWith("WBT1")) throw TrustError.Encoding("not a .wbthm file")
        val key = if ((data[5].toInt() and 2) != 0) {
            val raw = epochKeys[le32(data, 6).toInt()] ?: throw TrustError.Open()
            CloudCrypto.fileKey(raw, data.copyOfRange(20, 32), isThumb = true)
        } else null
        val out = ArrayList<Entry>()
        var pos = 32
        while (pos + 14 <= data.size) {
            val recHdr = data.copyOfRange(pos, pos + 14)
            val len = le32(recHdr, 10).toInt()
            if (len < 0 || pos + 14 + len > data.size) break
            val body = data.copyOfRange(pos + 14, pos + 14 + len)
            val jpeg = if (key != null) {
                if (body.size < 16) throw TrustError.Open()
                CloudCrypto.openRecord(key, pos.toLong(), recHdr, body)
            } else body
            out.add(Entry(le64(recHdr, 2), (recHdr[0].toInt() and 1) != 0, jpeg))
            pos += 14 + len
        }
        return out
    }
}

private fun ByteArray.startsWith(magic: String): Boolean = magic.utf8().let { m -> size >= m.size && m.indices.all { this[it] == m[it] } }
private fun le16(d: ByteArray, off: Int): Int = (d[off].toInt() and 0xff) or ((d[off + 1].toInt() and 0xff) shl 8)
private fun le32(d: ByteArray, off: Int): Long = (0 until 4).fold(0L) { v, i -> v or ((d[off + i].toLong() and 0xff) shl (8 * i)) }
private fun le64(d: ByteArray, off: Int): Long = (0 until 8).fold(0L) { v, i -> v or ((d[off + i].toLong() and 0xff) shl (8 * i)) }

/** HTTP client for Cloudflare R2 E2E cloud storage endpoints. */
class CloudClient(
    private val server: String,
    private val cameraHubId: String,
    private val cameraSigPub: ByteArray,
    private val keys: DeviceKeys,
) {
    private val base = server.trimEnd('/')
    @Volatile
    private var epochKeys: Map<Int, ByteArray> = emptyMap()

    private fun connect(path: String, range: String?, onConn: ((HttpURLConnection) -> Unit)? = null): HttpURLConnection {
        val conn = (URL("$base$path").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("Authorization", HubAuth.header(keys, cameraHubId, HubAuth.Purpose.CLOUD))
            if (range != null) setRequestProperty("Range", range)
        }
        onConn?.invoke(conn)
        val code = try {
            conn.responseCode
        } catch (e: Exception) {
            conn.disconnect()
            throw e
        }
        if (code !in 200..206) {
            conn.disconnect()
            throw TrustError.Rejected("cloud HTTP $code")
        }
        return conn
    }

    private fun get(path: String, range: String? = null): ByteArray =
        connect(path, range).inputStream.use { it.readBytes() }

    private fun postJson(path: String, body: String): ByteArray {
        val bytes = body.utf8()
        val conn = (URL("$base$path").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("Authorization", HubAuth.header(keys, cameraHubId, HubAuth.Purpose.CLOUD))
            setRequestProperty("Content-Type", "application/json")
            setFixedLengthStreamingMode(bytes.size)
        }
        try {
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            if (code !in 200..299) {
                throw TrustError.Rejected("cloud HTTP $code")
            }
            return conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    /** Cached decrypted manifests keyed by object key -> (updatedMs, manifest) so
     *  multi-day refreshes don't re-download unchanged historical hour buckets. */
    private val manifestCache = HashMap<String, Pair<Long, CloudManifest>>()

    fun refreshKeyring(): Map<Int, ByteArray> {
        val cam = URLEncoder.encode(cameraHubId, "UTF-8")
        val raw = get("/api/cloud/keyring?camera=$cam")
        val kr = CloudKeyring.from(Json.parseToJsonElement(raw.decodeToString()).jsonObject)
        val unwrapped = CloudCrypto.openKeyring(kr, keys, cameraSigPub)
        epochKeys = unwrapped
        return unwrapped
    }

    fun fetchUsage(): CloudUsageResponse {
        val cam = URLEncoder.encode(cameraHubId, "UTF-8")
        val raw = get("/api/cloud/usage?camera=$cam")
        return CloudUsageResponse.from(Json.parseToJsonElement(raw.decodeToString()).jsonObject)
    }

    fun loadTimeline(sinceMs: Long): Pair<List<CloudSegmentMeta>, List<CloudMotionMeta>> {
        if (epochKeys.isEmpty()) refreshKeyring()
        val cam = URLEncoder.encode(cameraHubId, "UTF-8")
        val listRaw = get("/api/cloud/list?camera=$cam&prefix=manifests/&limit=5000")
        val objs = Json.parseToJsonElement(listRaw.decodeToString()).jsonObject["objects"]!!.jsonArray
        val minBucket = if (sinceMs > 0) sinceMs / 3_600_000L else 0L
        val segs = ArrayList<CloudSegmentMeta>()
        val motion = ArrayList<CloudMotionMeta>()
        val toFetch = ArrayList<Pair<String, Long>>()
        for (el in objs) {
            val o = el.jsonObject
            if (o["kind"]?.jsonPrimitive?.content != "manifest") continue
            if (sinceMs > 0 && (o["end_ms"]?.jsonPrimitive?.long ?: 0L) < sinceMs) continue
            val key = o["key"]!!.jsonPrimitive.content
            val updated = o["updated_ms"]?.jsonPrimitive?.long ?: 0L
            val cached = synchronized(manifestCache) { manifestCache[key]?.takeIf { it.first == updated }?.second }
            if (cached != null) {
                if (cached.bucket >= minBucket) {
                    segs.addAll(cached.segments)
                    motion.addAll(cached.motion)
                }
            } else {
                toFetch.add(key to updated)
            }
        }
        if (toFetch.isNotEmpty()) {
            val pool = Executors.newFixedThreadPool(minOf(6, toFetch.size))
            try {
                val futures = toFetch.map { (key, updated) ->
                    pool.submit(Callable<CloudManifest?> {
                        runCatching {
                            val raw = get("/api/cloud/object?camera=$cam&key=${URLEncoder.encode(key, "UTF-8")}")
                            val env = CloudManifestEnvelope.from(Json.parseToJsonElement(raw.decodeToString()).jsonObject)
                            if (env.bucket < minBucket) return@runCatching null
                            if (!epochKeys.containsKey(env.epoch)) refreshKeyring()
                            val ek = epochKeys[env.epoch] ?: return@runCatching null
                            CloudCrypto.openManifest(env, cameraSigPub, ek).also { m ->
                                synchronized(manifestCache) { manifestCache[key] = updated to m }
                            }
                        }.getOrNull()
                    })
                }
                for (f in futures) {
                    runCatching { f.get() }.getOrNull()?.let { m ->
                        segs.addAll(m.segments)
                        motion.addAll(m.motion)
                    }
                }
            } finally {
                pool.shutdown()
            }
        }
        segs.sortBy { it.startMs }
        motion.sortBy { it.startMs }
        return segs to motion
    }

    /** Submit user Keep/Discard feedback for an Unsure (or detected) clip so the
     *  self-hosted analyzer updates retention and calibrates future certainty. */
    fun submitFeedback(item: ClipFeedbackItem) {
        val body = buildJsonObject {
            put("camera", JsonPrimitive(cameraHubId))
            put("event_id", JsonPrimitive(item.eventId))
            put("bucket", JsonPrimitive(item.bucket))
            put("start_ms", JsonPrimitive(item.startMs))
            put("end_ms", JsonPrimitive(item.endMs))
            put("decision", JsonPrimitive(item.decision))
            put("labels", buildJsonArray { item.labels.forEach { add(JsonPrimitive(it)) } })
            put("objects", buildJsonArray { item.objects.forEach { add(JsonPrimitive(it)) } })
            put("score", JsonPrimitive(item.score))
            item.bbox?.takeIf { it.size == 4 }?.let { box ->
                put("bbox", buildJsonArray { box.forEach { add(JsonPrimitive(it)) } })
            }
        }.toString()
        postJson("/api/cloud/feedback", body)
    }

    /** Fetch user Keep/Discard feedback stored on the self-hosted server. */
    fun loadFeedback(sinceMs: Long = 0L): List<ClipFeedbackItem> {
        val cam = URLEncoder.encode(cameraHubId, "UTF-8")
        val raw = try {
            get("/api/cloud/feedback?camera=$cam&since=$sinceMs")
        } catch (e: TrustError.Rejected) {
            if (e.message == "cloud HTTP 404") return emptyList()
            throw e
        }
        val items = Json.parseToJsonElement(raw.decodeToString()).jsonObject["items"] as? JsonArray ?: return emptyList()
        return items.mapNotNull { runCatching { ClipFeedbackItem.from(it.jsonObject) }.getOrNull() }
    }

    /** What a paired analyser found from `sinceMs` on, decrypted. Empty from a
     *  server without one (the relay answers 404). */
    fun loadAnalysis(sinceMs: Long): List<CloudAnalysis> {
        if (epochKeys.isEmpty()) refreshKeyring()
        val cam = URLEncoder.encode(cameraHubId, "UTF-8")
        val raw = try {
            get("/api/cloud/analysis?camera=$cam&since=$sinceMs")
        } catch (e: TrustError.Rejected) {
            if (e.message == "cloud HTTP 404") return emptyList()
            throw e
        }
        val camId = Trust.keyID(cameraSigPub)
        val items = Json.parseToJsonElement(raw.decodeToString()).jsonObject["items"] as? JsonArray ?: return emptyList()
        var failed: Throwable? = null
        val out = items.mapNotNull { el ->
            runCatching {
                val env = CloudAnalysisEnvelope.from(el.jsonObject)
                if (!epochKeys.containsKey(env.epoch)) refreshKeyring()
                val key = epochKeys[env.epoch] ?: throw TrustError.Rejected("no key for epoch ${env.epoch}")
                CloudCrypto.openAnalysis(env, camId, key)
            }.onFailure { failed = failed ?: it }.getOrNull()
        }
        // One bad hour is skipped; every hour failing is a bug worth seeing.
        if (out.isEmpty()) failed?.let { throw it }
        return out
    }

    fun fetchObject(key: String, range: String? = null): ByteArray {
        val cam = URLEncoder.encode(cameraHubId, "UTF-8")
        return get("/api/cloud/object?camera=$cam&key=${URLEncoder.encode(key, "UTF-8")}", range)
    }

    /** Every picture in a cloud `.wbthm`, decrypted. */
    fun fetchThumbnails(thmKey: String): List<WbthmReader.Entry> {
        if (epochKeys.isEmpty()) refreshKeyring()
        return WbthmReader.decryptAll(fetchObject(thmKey), epochKeys)
    }

    /** Segment file headers already fetched: a seek into one costs no header GET. */
    private val headerCache = object : LinkedHashMap<String, WbrecHeader>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, WbrecHeader>?) = size > 64
    }

    /** Single-entry RAM cache of the last cleanly downloaded sealed `.wbrec`
     *  slice (≤ 25 MB, never written to disk) so seeking/skipping inside the
     *  active 60 s segment is instantaneous with zero network traffic. */
    private class CachedSegment(val segKey: String, val startOffset: Long, val header: WbrecHeader, val bytes: ByteArray)

    @Volatile
    private var lastSegment: CachedSegment? = null

    fun clearSegmentCache() {
        lastSegment = null
    }

    private fun remember(segKey: String, h: WbrecHeader) = synchronized(headerCache) { headerCache[segKey] = h }

    /** Tees bytes as they stream in and stores them in [lastSegment] upon clean
     *  EOF (capped at 25 MB so memory stays bounded). */
    private inner class CachingInputStream(
        private val inner: InputStream,
        private val segKey: String,
        private val startOffset: Long,
        private val header: WbrecHeader,
        private val maxBytes: Int = 25 shl 20,
    ) : InputStream() {
        private var buf: ByteArrayOutputStream? = ByteArrayOutputStream(minOf(maxBytes, 512 * 1024))
        private var committed = false

        override fun read(): Int {
            val b = inner.read()
            if (b < 0) commit() else buf?.let { if (it.size() < maxBytes) it.write(b) else buf = null }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = inner.read(b, off, len)
            if (n < 0) {
                commit()
            } else if (n > 0) {
                buf?.let { if (it.size() + n <= maxBytes) it.write(b, off, n) else buf = null }
            }
            return n
        }

        private fun commit() {
            if (committed) return
            committed = true
            val out = buf ?: return
            buf = null
            if (out.size() > 0) lastSegment = CachedSegment(segKey, startOffset, header, out.toByteArray())
        }

        override fun close() {
            buf = null
            inner.close()
        }
    }

    private fun objectPath(key: String): String {
        val cam = URLEncoder.encode(cameraHubId, "UTF-8")
        return "/api/cloud/object?camera=$cam&key=${URLEncoder.encode(key, "UTF-8")}"
    }

    /** `(pts_us, file offset)` of a segment's keyframes: the manifest's inline table, else its `.wbidx`. */
    private fun keyframes(seg: CloudSegmentMeta): List<Pair<Long, Long>> =
        seg.kf?.takeIf { it.isNotEmpty() }?.mapNotNull { if (it.size >= 2) it[0] to it[1] else null }
            ?: seg.idxKey?.let { k -> runCatching { WbrecReader.parseIndex(fetchObject(k)) }.getOrNull() }
            ?: emptyList()

    /** A cloud `.wbrec` from about `fromMs`, decrypted as it downloads. Past the
     *  segment's start it begins at the last keyframe at or before the asked time
     *  (+0.5 s), Range-seeking there when that is more than 256 KB into the file. */
    fun openSegment(seg: CloudSegmentMeta, fromMs: Long, onConn: ((HttpURLConnection) -> Unit)? = null): WbrecStream {
        if (!epochKeys.containsKey(seg.epoch)) refreshKeyring()
        val kf = if (fromMs > seg.startMs) keyframes(seg) else emptyList()
        val base = kf.firstOrNull()?.first
        val pick = base?.let { b ->
            val target = b + (fromMs - seg.startMs) * 1000 + 500_000
            kf.lastOrNull { it.first <= target } ?: kf.first()
        }
        // Serve directly from RAM cache when seeking within the already-downloaded segment.
        val cached = lastSegment
        if (cached != null && cached.segKey == seg.segKey) {
            val wantOff = pick?.second ?: cached.header.headerLen.toLong()
            if (wantOff >= cached.startOffset && wantOff < cached.startOffset + cached.bytes.size) {
                val rel = (wantOff - cached.startOffset).toInt()
                val input = java.io.ByteArrayInputStream(cached.bytes, rel, cached.bytes.size - rel)
                return WbrecStream(cached.header, if (wantOff > cached.header.headerLen) base else null, pick?.first, input, wantOff, epochKeys)
            }
        }
        if (pick != null && pick.second > 256_000) return openAt(seg, pick.second, base, pick.first, null, onConn)
        val conn = connect(objectPath(seg.segKey), null, onConn)
        return try {
            val buffered = BufferedInputStream(conn.inputStream, 128 * 1024)
            val hdr = WbrecStream.readHeader(buffered)
            remember(seg.segKey, hdr)
            val caching = CachingInputStream(buffered, seg.segKey, hdr.headerLen.toLong(), hdr)
            lateinit var stream: WbrecStream
            stream = WbrecStream(hdr, null, pick?.first, caching, hdr.headerLen.toLong(), epochKeys) {
                if (!stream.eofReached) conn.disconnect()
            }
            stream
        } catch (e: Exception) {
            conn.disconnect()
            throw e
        }
    }

    /** The rest of `s`'s segment from where it stopped (a dropped connection); null if it had reached the end. */
    fun resumeSegment(seg: CloudSegmentMeta, s: WbrecStream, onConn: ((HttpURLConnection) -> Unit)? = null): WbrecStream? {
        if (seg.bytes > 0 && s.offset >= seg.bytes) return null
        return openAt(seg, s.offset, s.basePtsUs, null, s.header, onConn)
    }

    private fun openAt(
        seg: CloudSegmentMeta,
        offset: Long,
        base: Long?,
        startKey: Long?,
        header: WbrecHeader?,
        onConn: ((HttpURLConnection) -> Unit)? = null,
    ): WbrecStream {
        val known = header ?: synchronized(headerCache) { headerCache[seg.segKey] }
        // The file header alongside the body, so a seek costs one round trip.
        val headerTask = if (known == null) {
            FutureTask { WbrecReader.parseHeader(fetchObject(seg.segKey, "bytes=0-35")).also { remember(seg.segKey, it) } }
                .also { Thread(it, "wbrec-header").start() }
        } else null
        val conn = try {
            connect(objectPath(seg.segKey), "bytes=$offset-", onConn)
        } catch (e: Exception) {
            headerTask?.cancel(true)
            throw e
        }
        return try {
            val hdr = known ?: try {
                headerTask!!.get()
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
            val buffered = BufferedInputStream(conn.inputStream, 128 * 1024)
            // A server that ignores Range sends the whole file.
            if (conn.responseCode == 200) skipFully(buffered, offset)
            val caching = CachingInputStream(buffered, seg.segKey, offset, hdr)
            lateinit var stream: WbrecStream
            stream = WbrecStream(hdr, base, startKey, caching, offset, epochKeys) {
                if (!stream.eofReached) conn.disconnect()
            }
            stream
        } catch (e: Exception) {
            conn.disconnect()
            throw e
        }
    }

    private fun skipFully(input: InputStream, n: Long) {
        var left = n
        val buf = ByteArray(64 * 1024)
        while (left > 0) {
            val r = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (r < 0) throw EOFException("segment shorter than $n bytes")
            left -= r
        }
    }
}
