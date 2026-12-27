package ai.muse.gadgeteverywhere

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer

/** Card and avatar pictures: one bounded fetch and one decode. Worker thread. */
object Images {
    /** Settings key: animate GIF/WebP pictures. Off by default; some devices crash animating (F-02K). */
    const val ANIMATE = "animate_pictures"

    fun animate(context: Context): Boolean = AppSettings.read(context).optBoolean(ANIMATE, false)

    /**
     * The bytes at [source] (an HTTP(S) URL or a workspace file), at most [maxBytes]. Redirects are followed
     * by hand, at most five, never from HTTPS down to HTTP, and every hop passes the same check as the first.
     */
    fun fetch(context: Context, source: String, maxBytes: Int): ByteArray {
        val uri = DeviceBridge.resourceUri(context, source)
        if (uri.scheme == "file") return java.io.File(requireNotNull(uri.path)).inputStream().use { bounded(it, maxBytes) }
        var url = URL(source)
        repeat(5) {
            val connection = url.openConnection() as HttpURLConnection
            connection.connectTimeout = 8000
            connection.readTimeout = 8000
            connection.instanceFollowRedirects = false
            try {
                if (connection.responseCode in 300..399) {
                    val redirected = URL(url, connection.getHeaderField("Location") ?: error("missing redirect"))
                    DeviceBridge.resourceUri(context, redirected.toString())
                    require(url.protocol != "https" || redirected.protocol == "https") { "HTTPS downgrade" }
                    url = redirected
                } else {
                    require(connection.responseCode in 200..299) { "image HTTP failure" }
                    return connection.inputStream.use { bounded(it, maxBytes) }
                }
            } finally { connection.disconnect() }
        }
        error("too many image redirects")
    }

    private fun bounded(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            check(!Thread.currentThread().isInterrupted)
            val n = input.read(buffer)
            if (n < 0) break
            require(out.size() + n <= maxBytes) { "image exceeds ${maxBytes / (1024 * 1024)} MiB" }
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    /** Width and height, refusing anything that is not a picture of a sane size. */
    fun bounds(data: ByteArray): Pair<Int, Int> {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, options)
        require(options.outWidth in 1..16000 && options.outHeight in 1..16000) { "not an image" }
        return options.outWidth to options.outHeight
    }

    private fun sample(width: Int, height: Int, maxDim: Int): Int {
        var sample = 1
        while (width / sample > maxDim || height / sample > maxDim) sample *= 2
        return sample
    }

    /**
     * [data] as a drawable no larger than [maxDim] on a side. Animated GIF/WebP animates only when the
     * user turned [ANIMATE] on (Android 9+): AnimatedImageDrawable crashed natively on the F-02K standby
     * screen even with software frames and guards (58fef0d), so the default is the still first frame.
     */
    fun decode(context: Context, data: ByteArray, maxDim: Int): Drawable {
        if (Build.VERSION.SDK_INT >= 28 && animate(context)) {
            val (width, height) = bounds(data)
            try {
                val source = ImageDecoder.createSource(ByteBuffer.wrap(data))
                return ImageDecoder.decodeDrawable(source) { decoder, _, _ ->
                    decoder.setTargetSampleSize(sample(width, height, maxDim))
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            } catch (_: Throwable) {
                // Fall through to the still first frame.
            }
        }
        return decodeStill(context, data, maxDim)
    }

    /** The still first frame of [data], animated or not. */
    fun decodeStill(context: Context, data: ByteArray, maxDim: Int): Drawable {
        val (width, height) = bounds(data)
        val options = BitmapFactory.Options().apply { inSampleSize = sample(width, height, maxDim) }
        val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size, options) ?: error("image decode failed")
        return BitmapDrawable(context.resources, bitmap)
    }

    /** Starts [drawable] if it is an animation; false if starting failed. Stills are left alone. */
    fun start(drawable: Drawable?): Boolean = try {
        if (Build.VERSION.SDK_INT >= 28) (drawable as? AnimatedImageDrawable)?.start()
        true
    } catch (_: Throwable) { false }

    fun stop(drawable: Drawable?) {
        try {
            if (Build.VERSION.SDK_INT >= 28) (drawable as? AnimatedImageDrawable)?.stop()
        } catch (_: Throwable) { /* stopping must never crash the screen going away */ }
    }

    /** Whether [data] is an animated GIF or WebP, by header/chunk walk only — nothing is decoded. */
    fun animated(data: ByteArray): Boolean = gifAnimated(data) || webpAnimated(data)

    private fun gifAnimated(data: ByteArray): Boolean {
        if (data.size < 13 || !data.copyOfRange(0, 4).contentEquals("GIF8".toByteArray())) return false
        var i = 13
        if (data[10].toInt() and 0x80 != 0) i += 3 * (1 shl ((data[10].toInt() and 0x07) + 1))  // global colour table
        var frames = 0
        while (i < data.size) {
            when (data[i].toInt() and 0xFF) {
                0x3B -> return frames > 1                                    // trailer
                0x21 -> { i += 2; i = skipBlocks(data, i) ?: return frames > 1 }  // extension
                0x2C -> {                                                    // image descriptor
                    if (++frames > 1) return true
                    if (i + 10 > data.size) return false
                    val packed = data[i + 9].toInt()
                    i += 10
                    if (packed and 0x80 != 0) i += 3 * (1 shl ((packed and 0x07) + 1))  // local colour table
                    i++                                                      // LZW minimum code size
                    i = skipBlocks(data, i) ?: return false
                }
                else -> return frames > 1
            }
        }
        return frames > 1
    }

    /** Index just past a GIF sub-block chain starting at [start], or null if it runs off the end. */
    private fun skipBlocks(data: ByteArray, start: Int): Int? {
        var i = start
        while (i < data.size) {
            val n = data[i].toInt() and 0xFF
            i++
            if (n == 0) return i
            i += n
        }
        return null
    }

    private fun webpAnimated(data: ByteArray): Boolean {
        if (data.size < 21 || !data.copyOfRange(0, 4).contentEquals("RIFF".toByteArray()) ||
            !data.copyOfRange(8, 12).contentEquals("WEBP".toByteArray())) return false
        var i = 12
        while (i + 8 <= data.size) {
            val size = (data[i + 4].toInt() and 0xFF) or ((data[i + 5].toInt() and 0xFF) shl 8) or
                ((data[i + 6].toInt() and 0xFF) shl 16) or ((data[i + 7].toInt() and 0xFF) shl 24)
            if (data.copyOfRange(i, i + 4).contentEquals("ANIM".toByteArray())) return true
            if (data.copyOfRange(i, i + 4).contentEquals("VP8X".toByteArray()) && i + 9 <= data.size &&
                data[i + 8].toInt() and 0x02 != 0) return true               // VP8X animation flag
            i += 8 + size + (size and 1)
        }
        return false
    }
}
