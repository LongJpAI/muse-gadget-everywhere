package ai.muse.gadgeteverywhere

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.service.dreams.DreamService
import android.text.TextUtils
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.util.TypedValue
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.os.Handler
import android.os.Looper
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView
import ai.muse.gadgeteverywhere.Ui.dp
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors

/** Muse's latest card, for the standby screen. Only in memory: it may be private, and after a restart it is old news. Main thread. */
object LastCard {
    /** In the settings: cards are not kept. */
    const val OFF = "standby_no_card"
    private const val KEEP_MS = 12 * 3_600_000L
    @Volatile internal var now: () -> Long = { SystemClock.elapsedRealtime() }

    class Card internal constructor(val title: String, val text: String, val image: String, internal val until: Long) {
        /** The decoded picture, once loaded. Only in memory, like the rest of the card. */
        @Volatile var drawable: android.graphics.drawable.Drawable? = null
        @Volatile var loading = false
    }
    private var card: Card? = null

    fun keep(request: JSONObject) {
        val title = request.optString("title").trim(); val text = request.optString("text").trim()
        val image = request.optString("image").trim()
        val forMs = if (request.has("ttl_s")) minOf(KEEP_MS, request.optLong("ttl_s") * 1000) else KEEP_MS
        // A picture alone is kept too, so an avatar card stays on the standby screen.
        card = if (title.isEmpty() && text.isEmpty() && image.isEmpty()) null else Card(title, text, image, now() + forMs)
    }

    fun clear() { card = null }

    fun current(context: Context): Card? {
        if (card?.let { now() >= it.until } == true || AppSettings.read(context).optBoolean(OFF)) card = null
        return card
    }
}

/** Clock, date, next alarm, connection and Muse's latest card on black. It wanders a little every minute, so that nothing burns into the display. */
class StandbyView(context: Context) : FrameLayout(context) {
    private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val clock = TextClock(context).apply { tag = "standby_clock"; setTextColor(context.getColor(R.color.ink)); includeFontPadding = false }
    private fun line(name: String, size: Float, color: Int, lines: Int) = TextView(context).apply {
        tag = name; textSize = size; setTextColor(context.getColor(color)); maxLines = lines; ellipsize = TextUtils.TruncateAt.END; setPadding(0, context.dp(4), 0, 0)
    }
    private val alarm = line("standby_alarm", 18f, R.color.ink_dim, 1)
    private val connection = line("standby_connection", 14f, R.color.ink_dim, 1)
    /** This hides the notification, and a screen saver also the sign that a TV shows while Hey Muse listens, so an open microphone is told here. */
    private val microphone = line("standby_microphone", 16f, R.color.accent, 1)
    /** Where chat and calls go, when it is not the main chat: a wrong destination must be visible. */
    private val destination = line("standby_destination", 16f, R.color.accent, 1)
    /** Text Muse keeps here (standby.info.set), e.g. its next scheduled tasks, one per line. */
    private val info = line("standby_info", 16f, R.color.ink_dim, 4)
    private val picture = ImageView(context).apply {
        tag = "standby_picture"; adjustViewBounds = true; visibility = View.GONE
        layoutParams = LinearLayout.LayoutParams(context.dp(120), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL; marginStart = context.dp(16)
        }
    }
    private val title = line("standby_title", 20f, R.color.ink, 1)
    /** Cards waiting behind the one shown, so a queue is not invisible from the standby screen. */
    private val queue = line("standby_queue", 16f, R.color.accent, 1)
    private val body = line("standby_text", 18f, R.color.ink, 4)
    /** Which picture is up (avatar version or card), so a refresh does not restart its animation. */
    private var pictureKey: String? = null
    private var pictureLoading: String? = null
    private var pictureFailed: String? = null
    private var avatarDrawable: android.graphics.drawable.Drawable? = null
    private var avatarDrawableKey: String? = null
    private val observer: () -> Unit = { refresh() }
    private val clockPaint = android.text.TextPaint()
    private val tick = object : Runnable { override fun run() { refresh(); postDelayed(this, 5000) } }

    init {
        setBackgroundColor(android.graphics.Color.BLACK)
        val date = TextClock(context).apply {
            val pattern = DateFormat.getBestDateTimePattern(Locale.getDefault(), "EEEEMMMMd")
            format12Hour = pattern; format24Hour = pattern
            textSize = 20f; setTextColor(context.getColor(R.color.ink_dim))
        }
        // The picture (Muse's avatar) sits to the right of the clock.
        val clockRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        clockRow.addView(clock); clockRow.addView(picture)
        // The latest card above; Muse's kept info (e.g. its next tasks) last, at the very bottom.
        for (view in listOf(clockRow, date, alarm, microphone, destination, title, body, queue, connection, info)) column.addView(view)
        title.setPadding(0, context.dp(20), 0, 0)
        addView(column, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    /** At most three quarters of the width, so that it has somewhere to go, and as many lines of the card as the height allows. */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec); val h = MeasureSpec.getSize(heightMeasureSpec)
        // The time stays on one line, smaller where it would not fit: in Chinese 上午 comes before it.
        clockPaint.set(clock.paint); clockPaint.textSize = minOf(w, h) * 0.2f
        val wide = clockPaint.measureText(clock.text.toString()); val room = w * 3 / 4f
        val side = if (wide > room) clockPaint.textSize * room / wide * 0.98f else clockPaint.textSize
        if (clock.textSize != side) clock.setTextSize(TypedValue.COMPLEX_UNIT_PX, side)
        for (lines in 4 downTo 1) {
            if (body.maxLines != lines) body.maxLines = lines
            column.measure(MeasureSpec.makeMeasureSpec(w * 3 / 4, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            if (column.measuredHeight <= h - 2 * context.dp(EDGE_DP)) break
        }
        setMeasuredDimension(w, h)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        place()
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); WakeWord.observe(observer); CallSession.observe(observer); if (picture.visibility == View.VISIBLE) Images.start(picture.drawable); tick.run() }
    override fun onDetachedFromWindow() { removeCallbacks(tick); Images.stop(picture.drawable); WakeWord.unobserve(observer); CallSession.unobserve(observer); super.onDetachedFromWindow() }

    internal fun refresh() {
        fun set(view: TextView, text: String?) {
            if (view.text.toString() != text.orEmpty()) view.text = text.orEmpty()
            view.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
        }
        val locked = Hardware.isLocked(context)   // as a screen saver it also shows then, to anybody
        set(alarm, Alarms.next(context)?.let {
            val time = DateUtils.formatDateTime(context, it.at, DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_WEEKDAY)
            context.getString(R.string.standby_next, listOf(time, if (locked) "" else it.label).filter { part -> part.isNotEmpty() }.joinToString(" · "))
        })
        val state = DeviceBridge.current?.connection?.optString("state") ?: GadgetService.lastState
        set(connection, context.getString(GadgetService.stateLabel(state)))
        set(microphone, when {
            CallSession.isLive() -> context.getString(R.string.standby_call)
            WakeWord.sign() == WakeWord.Sign.LISTENING -> context.getString(R.string.wake_listening)
            else -> null
        })
        set(destination, if (locked) null else ChatDestinations.current(context)?.let { context.getString(R.string.standby_destination, it.name) })
        set(info, if (locked) null else StandbyInfo.text(context))
        val card = if (locked) null else LastCard.current(context)
        set(title, card?.title); set(body, card?.text)
        val waiting = if (locked) 0 else DeviceBridge.current?.waitingCount() ?: 0
        set(queue, if (waiting > 0) context.getString(R.string.standby_queue, waiting) else null)
        showPicture(card, state == "connected")
        place()
    }

    /**
     * The saved avatar if there is one, else the latest card's picture. The avatar is Muse's own picture,
     * not private card content, so it stays up on a locked device where the card itself is hidden. It is
     * hidden while Muse is not connected, so its absence says so at a glance; a card picture still shows.
     * Hiding goes through the key change below, which stops (and releases) the avatar animation.
     */
    private fun showPicture(card: LastCard.Card?, connected: Boolean) {
        val avatarStatus = if (connected) StandbyAvatar.showingStatus(context) else null   // current status, else idle, else none
        val avatar = avatarStatus != null
        val key = when {
            avatar -> "avatar:$avatarStatus:${StandbyAvatar.version}"
            card != null && card.image.isNotEmpty() -> "card:${System.identityHashCode(card)}"
            else -> null
        }
        if (avatarDrawableKey != null && avatarDrawableKey != key) {   // replaced or cleared: the old one is done
            Images.release(avatarDrawable); avatarDrawable = null; avatarDrawableKey = null
        }
        if (key == null) {
            if (pictureKey != null) { Images.stop(picture.drawable); picture.setImageDrawable(null); pictureKey = null }
            picture.visibility = View.GONE
            return
        }
        if (key == pictureKey) { picture.visibility = View.VISIBLE; return }
        picture.visibility = View.GONE
        if (pictureFailed == key) return   // not retried until a different picture belongs there
        val ready = if (avatar) avatarDrawable.takeIf { avatarDrawableKey == key } else card?.drawable
        if (ready != null) { putPicture(key, ready); return }
        if (pictureLoading == key) return
        pictureLoading = key
        Executors.newSingleThreadExecutor().execute {
            val loaded = try {
                // The avatar animates straight from its stored file; a card picture through a temp file.
                if (avatar) Images.decodeFile(context, StandbyAvatar.file(context, avatarStatus!!), 384)   // shown at 120dp; smaller frames, less to crash
                else Images.decode(context, Images.fetch(context, card!!.image, 8 * 1024 * 1024), 512)
            } catch (_: Throwable) { null }   // a bad picture is a missing picture, never a crash
            Handler(Looper.getMainLooper()).post {
                if (pictureLoading == key) pictureLoading = null
                if (loaded != null) {
                    if (avatar) { avatarDrawable = loaded; avatarDrawableKey = key } else card?.drawable = loaded
                    refresh()   // puts it up if it is still the picture that belongs there
                } else pictureFailed = key   // not retried until a different picture belongs there
            }
        }
    }

    private fun putPicture(key: String, drawable: android.graphics.drawable.Drawable) {
        try {
            Images.stop(picture.drawable)
            picture.setImageDrawable(drawable)
            pictureKey = key
            picture.visibility = View.VISIBLE
            // Only animate while on screen; onAttachedToWindow restarts it after a detach.
            if (isAttachedToWindow && !Images.start(drawable)) throw IllegalStateException("animation would not start")
        } catch (_: Throwable) {
            Images.release(drawable)   // failed for this key; its temp file, if any, goes too
            picture.setImageDrawable(null)
            picture.visibility = View.GONE
            pictureKey = null
            pictureFailed = key   // not retried until a different picture belongs there
            if (avatarDrawableKey == key) { avatarDrawable = null; avatarDrawableKey = null }
        }
    }

    private fun place(minute: Long = System.currentTimeMillis() / 60_000) {
        val edge = context.dp(EDGE_DP)
        column.translationX = (edge + wander(minute, 7, width - column.width - 2 * edge)).toFloat()
        column.translationY = (edge + wander(minute, 11, height - column.height - 2 * edge)).toFloat()
    }

    companion object {
        private const val EDGE_DP = 24

        /** Where it is at [minute] within [room]: to the far end in [steps] minutes, and back. */
        internal fun wander(minute: Long, steps: Int, room: Int): Int {
            val at = (minute % (2 * steps)).toInt()
            return maxOf(0, room) * (if (at <= steps) at else 2 * steps - at) / steps
        }
    }
}

/** The standby screen from the home page. Any press ends it. */
class StandbyActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(StandbyView(this))
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideBars()
    }

    private fun hideBars() {
        if (Build.VERSION.SDK_INT >= 30) window.insetsController?.hide(android.view.WindowInsets.Type.systemBars())
        else @Suppress("DEPRECATION") run {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        }
    }

    /** On the release, so that it does not reach the screen below. The volume stays the volume. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode in listOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE)) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_UP) finish()
        return true
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_UP) finish()
        return true
    }
}

/** The same as Android's screen saver. */
class StandbyDream : DreamService() {
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isInteractive = false
        isFullscreen = true
        setContentView(StandbyView(this))
    }
}

