package ai.muse.gadgeteverywhere

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Muse's picture on the standby screen, kept apart from the latest card so a notification card's picture
 * does not replace it. The bytes live in app-private storage, so it survives restarts and the source URL
 * expiring. Set and cleared by Muse (`standby.avatar.set` / `.clear`) or cleared in Settings.
 */
object StandbyAvatar {
    private const val MAX_BYTES = 4 * 1024 * 1024

    /** Changes whenever the stored picture does, so a showing standby screen reloads it. */
    @Volatile var version = 0L
        private set
    private var cached: ByteArray? = null
    private var cachedVersion = -1L

    private fun file(context: Context) = File(context.filesDir, "standby-avatar")

    fun present(context: Context): Boolean = file(context).let { it.isFile && it.length() > 0 }

    /** The stored bytes, or null. Cached in memory; the file is read again after a change or a restart. */
    @Synchronized
    fun bytes(context: Context): ByteArray? {
        if (cachedVersion != version) {
            cached = try { file(context).takeIf { it.isFile && it.length() in 1..MAX_BYTES }?.readBytes() } catch (_: Exception) { null }
            cachedVersion = version
        }
        return cached
    }

    /** Downloads [source] (HTTPS only), checks it is a picture, and keeps it. Worker thread: it does network I/O. */
    fun set(context: Context, source: String): JSONObject {
        require(source.startsWith("https://")) { "avatar image must be an HTTPS URL" }
        val data = Images.fetch(context, source, MAX_BYTES)
        require(data.isNotEmpty()) { "avatar image is empty" }
        val (width, height) = Images.bounds(data)
        Images.decode(context, data, 512)   // proves the first frame decodes
        val animated = Images.animated(data)   // header only; animates only if the user enabled it (see Images.decode)
        val target = file(context)
        val staging = File(context.filesDir, "standby-avatar.new")
        staging.writeBytes(data)
        check(staging.renameTo(target) || run { target.delete(); staging.renameTo(target) }) { "could not save avatar" }
        synchronized(this) { version++; cached = data; cachedVersion = version }
        return JSONObject().put("avatar", true).put("bytes", data.size)
            .put("width", width).put("height", height).put("animated", animated)
    }

    fun clear(context: Context): JSONObject {
        val had = present(context)
        file(context).delete()
        synchronized(this) { version++; cached = null; cachedVersion = version }
        return JSONObject().put("avatar", false).put("cleared", had)
    }

    fun described(context: Context): JSONObject =
        JSONObject().put("avatar", present(context)).put("bytes", file(context).length())
}
