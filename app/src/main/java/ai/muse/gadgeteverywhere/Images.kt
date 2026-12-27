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

/** Card and avatar pictures: one bounded fetch and one decode, animated where Android can. Worker thread. */
object Images {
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
     * [data] as a drawable no larger than [maxDim] on a side. An animated GIF or WebP stays animated on
     * Android 9 and later; before that, and for still pictures, it is a plain bitmap.
     */
    fun decode(context: Context, data: ByteArray, maxDim: Int): Drawable {
        val (width, height) = bounds(data)
        val sample = sample(width, height, maxDim)
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                val source = ImageDecoder.createSource(ByteBuffer.wrap(data))
                return ImageDecoder.decodeDrawable(source) { decoder, _, _ ->
                    decoder.setTargetSampleSize(sample)
                    // Software frames: some older vendor GPUs crash drawing hardware-bitmap
                    // animated frames (seen on F-02K with a 512px GIF on the standby screen).
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            } catch (_: Throwable) {
                // Fall through to the still first frame: a picture that will not animate
                // must never take the app down with it.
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

    /** Starts [drawable] if it is an animation; false if starting it failed. A still picture is left alone. */
    fun start(drawable: Drawable?): Boolean = try {
        if (Build.VERSION.SDK_INT >= 28) (drawable as? AnimatedImageDrawable)?.start()
        true
    } catch (_: Throwable) { false }

    fun stop(drawable: Drawable?) {
        try {
            if (Build.VERSION.SDK_INT >= 28) (drawable as? AnimatedImageDrawable)?.stop()
        } catch (_: Throwable) { /* stopping must never crash the screen that is going away */ }
    }

    fun animated(drawable: Drawable?): Boolean =
        Build.VERSION.SDK_INT >= 28 && drawable is AnimatedImageDrawable
}
