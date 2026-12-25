package sh.whitebox.kit

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class WbrecStreamTest {
    private val epoch = 3
    private val epochKey = ByteArray(32) { (it * 7).toByte() }
    private val fileId = ByteArray(12) { (40 + it).toByte() }

    private class Rec(val audio: Boolean, val key: Boolean, val pts: Long, val data: ByteArray)

    private val recs = listOf(
        Rec(false, true, 1_000_000, ByteArray(900) { 1 }),
        Rec(true, false, 1_010_000, ByteArray(60) { 2 }),
        Rec(false, false, 1_066_000, ByteArray(300) { 3 }),
        Rec(false, true, 3_000_000, ByteArray(800) { 4 }),
    )

    /** A sealed v2 `.wbrec` as the camera writes it (wb-media container.rs). */
    private fun sealedFile(): ByteArray {
        val out = ByteArrayOutputStream()
        val hdr = ByteArray(36)
        "WBR1".toByteArray().copyInto(hdr)
        hdr[4] = 2
        hdr[5] = 1
        hdr[6] = 2
        hdr[7] = 1
        le(hdr, 8, 1920, 2)
        le(hdr, 10, 1080, 2)
        le(hdr, 12, 1_766_000_000_000, 8)
        fileId.copyInto(hdr, 20)
        le(hdr, 32, epoch.toLong(), 4)
        out.write(hdr)
        val key = CloudCrypto.fileKey(epochKey, fileId, isThumb = false)
        for (r in recs) {
            val offset = out.size().toLong()
            val rec = ByteArray(14)
            rec[0] = if (r.audio) 1 else 0
            rec[1] = if (r.key) 1 else 0
            le(rec, 2, r.pts, 8)
            le(rec, 10, r.data.size + 16L, 4)
            val nonce = ByteArray(12).also { le(it, 0, offset, 8) }
            val c = Cipher.getInstance("ChaCha20-Poly1305")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce))
            c.updateAAD(rec)
            out.write(rec)
            out.write(c.doFinal(r.data))
        }
        return out.toByteArray()
    }

    private fun le(b: ByteArray, off: Int, v: Long, n: Int) {
        for (i in 0 until n) b[off + i] = ((v ushr (8 * i)) and 0xff).toByte()
    }

    private fun drain(s: WbrecStream): List<DecryptedFrame> = generateSequence { s.next() }.toList()

    @Test
    fun streamsWhatTheWholeFileReaderReads() {
        val file = sealedFile()
        val keys = mapOf(epoch to epochKey)
        val input = ByteArrayInputStream(file)
        val hdr = WbrecStream.readHeader(input)
        assertEquals(36, hdr.headerLen)
        val streamed = drain(WbrecStream(hdr, null, null, input, 36, keys))
        val whole = WbrecReader.decryptRecords(hdr, file.copyOfRange(36, file.size), 36, keys)
        assertEquals(recs.size, streamed.size)
        for ((a, b) in streamed.zip(whole)) {
            assertEquals(b.ptsUs, a.ptsUs)
            assertEquals(b.isAudio, a.isAudio)
            assertEquals(b.keyframe, a.keyframe)
            assertArrayEquals(b.data, a.data)
        }
        for ((a, r) in streamed.zip(recs)) assertArrayEquals(r.data, a.data)
    }

    /** A Range read from a keyframe's offset decrypts (the nonce is the file offset). */
    @Test
    fun startsPartwayFromAnOffset() {
        val file = sealedFile()
        val hdr = WbrecReader.parseHeader(file.copyOfRange(0, 36))
        val kf2 = 36L + recs.take(3).sumOf { 14 + it.data.size + 16 }
        val s = WbrecStream(hdr, 1_000_000, 3_000_000, ByteArrayInputStream(file, kf2.toInt(), file.size), kf2, mapOf(epoch to epochKey))
        val f = s.next()!!
        assertEquals(3_000_000, f.ptsUs)
        assertArrayEquals(recs[3].data, f.data)
        assertNull(s.next())
        assertEquals(file.size.toLong(), s.offset)
    }

    /** Cut off mid-record: an error (to resume from [WbrecStream.offset]), not a quiet end. */
    @Test
    fun aCutOffRecordThrowsAndKeepsItsOffset() {
        val file = sealedFile()
        val cut = file.copyOfRange(0, file.size - 100)
        val input = ByteArrayInputStream(cut)
        val s = WbrecStream(WbrecStream.readHeader(input), null, null, input, 36, mapOf(epoch to epochKey))
        repeat(3) { s.next()!! }
        val before = s.offset
        assertThrows(EOFException::class.java) { s.next() }
        assertEquals(before, s.offset)
        val rest = WbrecStream(WbrecReader.parseHeader(file), null, null, ByteArrayInputStream(file, before.toInt(), file.size), before, mapOf(epoch to epochKey))
        assertArrayEquals(recs[3].data, rest.next()!!.data)
    }
}
