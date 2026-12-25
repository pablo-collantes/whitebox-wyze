// Push keys and presence (docs/security.md, "Push alerts"). The phone makes a
// 32-byte key per camera and gives it to the camera sealed. iOS receives
// alerts through APNs sealed with it; Android has no APNs token, so its alerts
// come from the app's own hub connection instead (see the app's AlertService),
// as `alert` sealed boxes. The key still seals presence reports and opens push
// notes, and both are checked here against wb-trust's vectors. Alert pictures
// are fetched from the relay and opened the same way on both.
package sh.whitebox.kit

import okhttp3.Request
import java.io.IOException

object PushBox {
    private fun aad(camera: String) = "whitebox.v2 push\u0000$camera".utf8()

    /** Open a note the camera with key id `camera` sealed with `key`. */
    fun open(key: ByteArray, camera: String, payload: String): PushNote {
        val b = payload.fromB64u()
        if (key.size != 32 || b == null) throw TrustError.Open()
        val pt = AesGcm.openBox(key, b, aad(camera))
        val note = PushNote.from(Wire.parse(pt.toString(Charsets.UTF_8)))
        if (note.camera != camera) throw TrustError.Rejected("push note names another camera")
        return note
    }

    /** A presence report for the camera with this push key: whether this
     *  phone (`device`, its key id) is home, at `ts` (ms). Sent with
     *  `POST /api/presence`. */
    fun sealPresence(key: ByteArray, device: String, home: Boolean, ts: Long, nonce: ByteArray = randomBytes(12)): String {
        val presenceKey = Hkdf.derive(key, "whitebox.v2 presence", 32)
        val body = """{"home":$home,"ts":$ts}""".utf8()
        return (nonce + AesGcm.seal(presenceKey, nonce, "whitebox.v2 presence\u0000$device".utf8(), body)).b64u()
    }

    /** Seal `note` (the camera's side; for tests). */
    fun seal(key: ByteArray, camera: String, note: ByteArray, nonce: ByteArray = randomBytes(12)): String =
        (nonce + AesGcm.seal(key, nonce, aad(camera), note)).b64u()
}

/** An alert's picture: the relay keeps it sealed with a key only the alerted
 *  phones' notes carry, and the AAD ties it to that one alert. */
object AlertImage {
    const val PADDED = 40 * 1024
    const val BLOB_SIZE = 12 + PADDED + 16

    private fun aad(camera: String, id: String, atMs: Long) = "whitebox.v2 alert-image\u0000$camera\u0000$id\u0000$atMs".utf8()

    /** The sealed picture the relay keeps for 10 minutes. No signature (an
     *  iPhone's notification extension can't sign), so anyone could fetch
     *  it; only the alerted phones hold the key. Blocking. */
    fun fetch(server: String, hubId: String, ref: AlertImageRef): ByteArray {
        val url = Http.url(server, "api/alert-image").addQueryParameter("camera", hubId).addQueryParameter("id", ref.id).build()
        Http.client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("alert picture: HTTP ${resp.code}")
            val src = resp.body?.source() ?: throw IOException("alert picture: no body")
            // Every blob is exactly BLOB_SIZE: don't read more than that.
            if (src.request(BLOB_SIZE + 1L)) throw IOException("alert picture: too large")
            return src.buffer.readByteArray()
        }
    }

    /** The JPEG in `blob`, if it is the picture of the alert from `camera` at `atMs`. */
    fun open(ref: AlertImageRef, camera: String, atMs: Long, blob: ByteArray): ByteArray {
        val key = ref.key.fromB64u()
        if (blob.size != BLOB_SIZE || key == null || key.size != 32) throw TrustError.Open()
        val b = AesGcm.openBox(key, blob, aad(camera, ref.id, atMs))
        val len = (b[0].toInt() and 0xff) or ((b[1].toInt() and 0xff) shl 8) or ((b[2].toInt() and 0xff) shl 16) or ((b[3].toInt() and 0xff) shl 24)
        if (len < 0 || len > b.size - 4) throw TrustError.Open()
        return b.copyOfRange(4, 4 + len)
    }
}
