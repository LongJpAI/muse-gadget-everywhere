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

    /** The stored picture itself; the standby screen decodes animations straight from it (see Images.decodeFile). */
    fun file(context: Context) = File(context.filesDir, "standby-avatar")

    fun present(context: Context): Boolean = file(context).let { it.isFile && it.length() > 0 }

    /** Downloads [source] (HTTPS only), checks it is a picture, and keeps it. Worker thread: it does network I/O. */
    fun set(context: Context, source: String): JSONObject {
        require(source.startsWith("https://")) { "avatar image must be an HTTPS URL" }
        val data = Images.fetch(context, source, MAX_BYTES)
        require(data.isNotEmpty()) { "avatar image is empty" }
        val (width, height) = Images.bounds(data)
        Images.decodeStill(context, data, 512)   // proves the first frame decodes, without animating it here
        val animated = Images.animated(data)   // header only; animates only if the user enabled it (see Images.decodeFile)
        val target = file(context)
        val staging = File(context.filesDir, "standby-avatar.new")
        staging.writeBytes(data)
        Images.stopFile(target)   // a showing animation is reading the old file; stop it before replacing it
        check(staging.renameTo(target) || run { target.delete(); staging.renameTo(target) }) { "could not save avatar" }
        version++
        return JSONObject().put("avatar", true).put("bytes", data.size)
            .put("width", width).put("height", height).put("animated", animated)
    }

    fun clear(context: Context): JSONObject {
        val had = present(context)
        Images.stopFile(file(context))   // a showing animation is reading the file; stop it before deleting it
        file(context).delete()
        version++
        return JSONObject().put("avatar", false).put("cleared", had)
    }

    fun described(context: Context): JSONObject =
        JSONObject().put("avatar", present(context)).put("bytes", file(context).length())
}
