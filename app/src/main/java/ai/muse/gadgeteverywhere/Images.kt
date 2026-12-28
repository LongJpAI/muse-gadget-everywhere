package ai.muse.gadgeteverywhere

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.WeakHashMap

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
        return checked(options)
    }

    private fun bounds(file: File): Pair<Int, Int> {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        return checked(options)
    }

    private fun checked(options: BitmapFactory.Options): Pair<Int, Int> {
        require(options.outWidth in 1..16000 && options.outHeight in 1..16000) { "not an image" }
        return options.outWidth to options.outHeight
    }

    private fun sample(width: Int, height: Int, maxDim: Int): Int {
        var sample = 1
        while (width / sample > maxDim || height / sample > maxDim) sample *= 2
        return sample
    }

    /**
     * Where an animated drawable reads its frames from. AnimatedImageDrawable keeps reading the source
     * while it plays, so the file must outlive the drawable: a temp file is deleted by [release] (or
     * swept once its drawable is gone), and [start] refuses a file that has been replaced or removed.
     */
    private class Source(val file: File, val temp: Boolean) {
        val length = file.length()
        val modified = file.lastModified()
        fun intact() = file.isFile && file.length() == length && file.lastModified() == modified
    }

    private val sources: MutableMap<Drawable, Source> = Collections.synchronizedMap(WeakHashMap())

    /**
     * [data] as a drawable no larger than [maxDim] on a side. Animated GIF/WebP animates only when the
     * user turned [ANIMATE] on (Android 9+), so the default is the still first frame: animating crashed
     * natively on the F-02K standby screen even with software frames and guards (58fef0d). The decode
     * goes through a file, never a ByteBuffer — on Android 9–10 the buffer source takes a JNI path that
     * crashes on some devices, while a file source is read natively. Call [release] when the drawable
     * is discarded for good, so its temp file goes with it.
     */
    fun decode(context: Context, data: ByteArray, maxDim: Int): Drawable {
        if (Build.VERSION.SDK_INT >= 28 && animate(context)) {
            val (width, height) = bounds(data)
            // Serialised, so one decode's sweep cannot delete another's temp file before it is registered.
            synchronized(sources) {
                var temp: File? = null
                try {
                    temp = File.createTempFile("picture-", ".tmp", context.cacheDir)
                    temp.writeBytes(data)
                    val drawable = decodeAnimated(temp, width, height, maxDim)
                    sources[drawable] = Source(temp, temp = true)
                    sweep(context)
                    return drawable
                } catch (_: Throwable) {
                    temp?.delete()
                    // Fall through to the still first frame.
                }
            }
        }
        return decodeStill(context, data, maxDim)
    }

    /**
     * The picture already stored in [file] (the standby avatar), animated under the same rules as
     * [decode] but read from the file itself, so no temp copy is made and nothing is deleted on
     * [release]. Whoever replaces or deletes [file] stops its animations first with [stopFile].
     */
    fun decodeFile(context: Context, file: File, maxDim: Int): Drawable {
        val (width, height) = bounds(file)
        if (Build.VERSION.SDK_INT >= 28 && animate(context)) {
            try {
                val drawable = decodeAnimated(file, width, height, maxDim)
                sources[drawable] = Source(file, temp = false)
                return drawable
            } catch (_: Throwable) {
                // Fall through to the still first frame.
            }
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sample(width, height, maxDim) }
        val bitmap = BitmapFactory.decodeFile(file.path, options) ?: error("image decode failed")
        return BitmapDrawable(context.resources, bitmap)
    }

    @RequiresApi(28)
    private fun decodeAnimated(file: File, width: Int, height: Int, maxDim: Int): Drawable =
        ImageDecoder.decodeDrawable(ImageDecoder.createSource(file)) { decoder, _, _ ->
            decoder.setTargetSampleSize(sample(width, height, maxDim))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }

    /** Temp files whose drawable has been garbage-collected without a [release]. */
    private fun sweep(context: Context) {
        val live = synchronized(sources) { sources.values.map { it.file }.toSet() }
        context.cacheDir.listFiles { f -> f.name.startsWith("picture-") && f.name.endsWith(".tmp") }
            ?.forEach { if (it !in live) it.delete() }
    }

    /** The still first frame of [data], animated or not. */
    fun decodeStill(context: Context, data: ByteArray, maxDim: Int): Drawable {
        val (width, height) = bounds(data)
        val options = BitmapFactory.Options().apply { inSampleSize = sample(width, height, maxDim) }
        val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size, options) ?: error("image decode failed")
        return BitmapDrawable(context.resources, bitmap)
    }

    /**
     * Starts [drawable] if it is an animation; false if starting failed, or if the file it reads frames
     * from has been replaced or removed since it was decoded. Stills are left alone.
     */
    fun start(drawable: Drawable?): Boolean = try {
        if (drawable != null && sources[drawable]?.intact() == false) false
        else {
            if (Build.VERSION.SDK_INT >= 28) startAnimated(drawable)
            true
        }
    } catch (_: Throwable) { false }

    fun stop(drawable: Drawable?) {
        try {
            if (Build.VERSION.SDK_INT >= 28) stopAnimated(drawable)
        } catch (_: Throwable) { /* stopping must never crash the screen going away */ }
    }

    @RequiresApi(28)
    private fun startAnimated(drawable: Drawable?) { (drawable as? AnimatedImageDrawable)?.start() }

    @RequiresApi(28)
    private fun stopAnimated(drawable: Drawable?) { (drawable as? AnimatedImageDrawable)?.stop() }

    /** Stops every animation reading from [file], before the file is replaced or deleted. */
    fun stopFile(file: File) {
        val playing = synchronized(sources) { sources.entries.filter { it.value.file == file }.map { it.key } }
        playing.forEach { stop(it) }
    }

    /** [drawable] is discarded for good: stop it and delete its temp file, if it has one. */
    fun release(drawable: Drawable?) {
        if (drawable == null) return
        stop(drawable)
        val source = sources.remove(drawable)
        if (source?.temp == true) source.file.delete()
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
