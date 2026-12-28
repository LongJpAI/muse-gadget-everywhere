package ai.muse.gadgeteverywhere

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** A screen of this app that shows what Muse asked for. screen.clear and the end of the service close that, which need not be the screen. */
interface MuseScreen { fun closeMuseScreen() }

/**
 * Muse's card: title, text, picture, buttons and Close. Main thread. It is only a view: the window, the
 * Back key and the screen staying on belong to whoever shows it, and [onClose] ends it.
 */
class CardPanel(
    private val activity: Activity,
    val request: JSONObject,
    private val owner: MuseScreen,
    /** A card of the app's own, not Muse's: there is nobody to tell about it. */
    local: Boolean = false,
    private val onClose: () -> Unit,
) {
    private val bridge = if (local) null else checkNotNull(DeviceBridge.current)
    private val handler = Handler(Looper.getMainLooper())
    private val job = request.optString("job_id")
    private val title = request.optString("title", activity.getString(R.string.app_name))
    private val imageSource = request.optString("image")
    private var worker: java.util.concurrent.ExecutorService? = null
    private var download: Future<*>? = null
    private var imageDrawable: android.graphics.drawable.Drawable? = null
    private var picture: ImageView? = null
    private val timeLimit = Runnable { onClose() }
    private var released = false

    val root: View = build()

    private fun build(): View {
        val (scroll, content) = Ui.screenFrame(activity)
        content.addView(Ui.twoToneTitle(activity, title, "", 30f))
        content.addView(Ui.bodyText(activity, 23f).apply { text = request.optString("text") })
        if (imageSource.isNotBlank()) {
            picture = ImageView(activity).apply {
                adjustViewBounds = true
                contentDescription = title
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            }
            content.addView(picture)
        }
        val buttons = request.optJSONArray("buttons") ?: JSONArray()
        for (i in 0 until buttons.length()) {
            val button = buttons.getJSONObject(i)
            content.addView(Ui.primaryButton(activity, button.getString("label")).apply {
                setOnClickListener {
                    bridge?.emit("screen.action", JSONObject().put("job_id", job).put("id", button.getString("id")))
                    onClose()   // a press acknowledges the card; the next waiting card takes its place
                }
            })
        }
        content.addView(Ui.secondaryButton(activity, activity.getString(R.string.close_screen)).apply {
            setOnClickListener { onClose() }
            post { requestFocus() }
        })
        return scroll
    }

    /** Once, when [root] is on the screen: says so to Muse, and starts the picture and the time limit. */
    fun open() {
        val bridge = bridge ?: return
        bridge.cardShown(request)
        bridge.museScreen = java.lang.ref.WeakReference(owner)
        bridge.screen = JSONObject().put("state", "rendered").put("mode", "card").put("job_id", job)
            .put("title", title).put("text", request.optString("text"))
            .put("image_state", if (imageSource.isBlank()) "none" else "loading")
        picture?.let { loadPicture(it) }
        bridge.emit("screen.shown", JSONObject().put("job_id", job))
        if (request.has("ttl_s")) handler.postDelayed(timeLimit, request.getLong("ttl_s") * 1000)
    }

    /** Stops both. The screen's state becomes "hidden" only if no other Muse screen has taken over. */
    fun release() {
        released = true
        handler.removeCallbacks(timeLimit)
        download?.cancel(true)
        worker?.shutdownNow()
        if (bridge != null && bridge.museScreen.get() === owner) {
            bridge.museScreen.clear()
            bridge.screen = JSONObject().put("state", "hidden").put("job_id", job)
            bridge.cardGone(job)
        }
        // Stops the animation and deletes its temp file. The view can still be drawn until its window
        // is detached, but a stopped animation only draws its current frame from memory.
        Images.release(imageDrawable)
        imageDrawable = null
    }

    private fun loadPicture(view: ImageView) {
        val executor = Executors.newSingleThreadExecutor().also { worker = it }
        download = executor.submit {
            try {
                val drawable = Images.decode(activity, Images.fetch(activity, imageSource, 8 * 1024 * 1024), 2048)
                handler.post {
                    if (released) Images.release(drawable)   // the card went away while the picture loaded
                    else {
                        try {
                            view.setImageDrawable(drawable)
                            imageDrawable = drawable
                            if (!Images.start(drawable)) throw IllegalStateException("animation would not start")
                            bridge?.screen?.put("image_state", "rendered")
                        } catch (_: Throwable) {
                            Images.release(drawable); view.setImageDrawable(null); imageDrawable = null
                            bridge?.screen?.put("image_state", "error")
                        }
                    }
                }
            } catch (_: Throwable) {
                handler.post {
                    if (!released) {
                        bridge?.screen?.put("image_state", "error")
                        bridge?.emit("screen.error", JSONObject().put("job_id", job).put("error", "image unavailable"))
                    }
                }
            }
        }
    }
}
