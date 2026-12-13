package com.samaliyan.portwatch

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * Server lists as a short link: portwatch://import?d=<compressed JSON>. Used for QR codes; a camera
 * app that opens the link starts PortWatch with the list. Pure, unit tested.
 */
object Share {
    const val PREFIX = "portwatch://import?d="

    /** Largest link that still fits in one QR code (version 40, low error correction, byte mode). */
    const val MAX_LENGTH = 2900

    /** A link or QR code holds at most this many servers; a file import has no such limit. */
    const val MAX_SERVERS = 300

    fun encode(servers: List<Server>): String {
        // Mute state is personal; groups and checks travel. Request headers may hold passwords or API keys:
        // a QR code is easily seen or forwarded, so they stay on this phone (an exported file keeps them).
        val json = ServerJson.encode(
            servers.map { s -> s.copy(mutedUntil = 0, checks = s.checks.map { it.copy(header = "") }) }
        ).toByteArray(Charsets.UTF_8)
        val d = Deflater(Deflater.BEST_COMPRESSION, true)
        d.setInput(json)
        d.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (!d.finished()) out.write(buf, 0, d.deflate(buf))
        d.end()
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(out.toByteArray())
    }

    /** Servers in a link (or in plain exported JSON). Null if it is not a PortWatch list. */
    fun decode(text: String): List<Server>? {
        val s = text.trim()
        val json = if (s.startsWith(PREFIX, ignoreCase = true)) {
            val data = s.substring(PREFIX.length).substringBefore('&')
            if (data.length > 200_000) return null
            try {
                inflate(Base64.getUrlDecoder().decode(data))
            } catch (_: Exception) {
                return null
            }
        } else if (s.startsWith("[")) s else return null
        val list = ServerJson.decode(json)
        if (list.broken) return null
        return list.servers.filter { sane(it) }.take(MAX_SERVERS).takeIf { it.isNotEmpty() }
    }

    /** What a hand-made link could hold but the editor would never save. */
    fun sane(s: Server): Boolean =
        Input.host(s.host) is Input.Parsed.Ok && s.name.length <= 200 && s.group.length <= 40 &&
            s.checks.all { p -> Input.headers(p.header) is Input.Parsed.Ok && p.arg.length <= 2000 && p.keyword.length <= 200 }
    }

    private fun inflate(bytes: ByteArray): String {
        val inf = Inflater(true)
        inf.setInput(bytes)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        try {
            while (!inf.finished()) {
                val n = inf.inflate(buf)
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
                out.write(buf, 0, n)
                // A link is small; refuse anything that unpacks to something huge.
                if (out.size() > 1_000_000) throw IllegalArgumentException("too large")
            }
        } finally {
            inf.end()
        }
        return out.toString(Charsets.UTF_8.name())
    }

    /** Text of the plain file export. */
    fun fileJson(servers: List<Server>): String =
        org.json.JSONObject().put("app", "PortWatch").put("format", 1).put("servers", JSONArray(ServerJson.encode(servers))).toString(2)
}

/** QR codes: drawing one, and reading one from a photo. */
object Qr {
    fun bitmap(text: String, size: Int = 720): Bitmap {
        val hints = mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L, EncodeHintType.MARGIN to 2)
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
        val px = IntArray(m.width * m.height)
        for (y in 0 until m.height) for (x in 0 until m.width) px[y * m.width + x] = if (m[x, y]) Color.BLACK else Color.WHITE
        return Bitmap.createBitmap(px, m.width, m.height, Bitmap.Config.ARGB_8888)
    }

    /** Reads a QR code from an image file; tries a few sizes, since photos are large and noisy. */
    fun read(file: File): String? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        return read(bounds.outWidth, bounds.outHeight) { sample ->
            BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
        }
    }

    fun read(bytes: ByteArray): String? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        return read(bounds.outWidth, bounds.outHeight) { sample ->
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }
    }

    /** Sample sizes to try: first about 1600 px on the long side (enough for a QR code), then sharper, then smaller. */
    fun samples(width: Int, height: Int): List<Int> {
        var s = 1
        while (maxOf(width, height) / (s * 2) >= 1600) s *= 2
        return listOf(s, s / 2, s * 2).filter { it >= 1 && maxOf(width, height) / it <= 4000 }.distinct()
    }

    private fun read(width: Int, height: Int, load: (Int) -> Bitmap?): String? {
        if (width <= 0 || height <= 0) return null
        for (sample in samples(width, height)) {
            try {
                val bmp = load(sample) ?: continue
                try {
                    decode(bmp)?.let { return it }
                } finally {
                    bmp.recycle()
                }
            } catch (_: OutOfMemoryError) {
                // Too big for this phone at this size: try the next one.
            }
        }
        return null
    }

    private fun decode(bmp: Bitmap): String? {
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        val hints = mapOf(DecodeHintType.TRY_HARDER to true, DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE))
        val src = RGBLuminanceSource(bmp.width, bmp.height, px)
        for (bitmap in listOf(BinaryBitmap(HybridBinarizer(src)), BinaryBitmap(HybridBinarizer(src.invert())))) {
            try {
                return QRCodeReader().decode(bitmap, hints).text
            } catch (_: Exception) {
            }
        }
        return null
    }
}
