package ai.muse.gadgeteverywhere

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.SpeechRecognizer
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Native capability adapter. Python calls on workers; Android objects live on main. */
class DeviceBridge(context: Context) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val tv = TvControl(app)
    private val events = ConcurrentLinkedQueue<JSONObject>()
    val media = NativeMedia(app, { type, data -> emit(type, data) }) { job -> mediaEnded(job) }
    private val sensors = SensorHub(app) { type, data -> emit(type, data) }
    @Volatile var connection = JSONObject().put("state", "starting")
        private set
    var screen = JSONObject().put("state", "hidden")
    var museScreen: java.lang.ref.WeakReference<MuseScreen> = java.lang.ref.WeakReference(null)
    @Volatile private var closed = false

    /** A card that came while something rang. It waits, because on a TV covering the alarm's or the call's screen counts as an answer to it. */
    private var heldCard: JSONObject? = null
    private var heldUntil = 0L
    /** The card on the screen now, dispatched but not yet gone. A new card queues behind it instead of replacing it. */
    private var currentCard: JSONObject? = null
    /** Cards waiting their turn, oldest first. At most [QUEUE_MAX]; overflow drops the oldest waiting card. */
    private val cardQueue = ArrayDeque<QueuedCard>()
    private class QueuedCard(val request: JSONObject, val until: Long)
    /** The last card's sound, kept while it plays so it is not cut off; a new card replaces it. */
    private var cardRingtone: Ringtone? = null
    /** Closing the player screen after playback ended, unless something takes its place first. */
    private var mediaClose: Runnable? = null
    private val ringChanged: () -> Unit = { showHeld() }

    init { current = this; Alarms.tellMissed(app) }

    companion object {
        /** Settings key: cards sound by default, unless a card says otherwise. Off until the user turns it on. */
        const val CARD_SOUND_DEFAULT = "card_sound_default"
        /** Settings keys: silent hours for the default card sound, as "HH:MM" local times. Explicit sound on a card still plays. */
        const val CARD_SOUND_SILENT = "card_sound_silent_enabled"
        const val CARD_SOUND_SILENT_START = "card_sound_silent_start"
        const val CARD_SOUND_SILENT_END = "card_sound_silent_end"
        private const val QUEUE_MAX = 10
        /** A beat at the end of playback before the player screen gives way to standby. */
        private const val MEDIA_CLOSE_MS = 1000L
        private const val RINGING = "An alarm or a call is ringing on this device. Try again when that is over."
        private val COMPONENT = Regex("([A-Za-z0-9_.]{1,256})/(\\.?[A-Za-z0-9_.$]{1,256})")
        // The bridge holds only application context and is cleared on service stop.
        @android.annotation.SuppressLint("StaticFieldLeak")
        @Volatile var current: DeviceBridge? = null
            private set

        fun workspaceFile(context: Context, value: String): File {
            require(value.isNotBlank() && !value.contains('\u0000')) { "workspace path is required" }
            val root = File(context.filesDir, "workspace").canonicalFile.apply { mkdirs() }
            val source = File(value).let { if (it.isAbsolute) it else File(root, value) }
            val result = source.canonicalFile
            require(result.path.startsWith(root.path + File.separator)) { "path is outside the workspace" }
            require(result.relativeTo(root).invariantSeparatorsPath.split('/').none { it.startsWith('.') }) { "reserved workspace path" }
            return result
        }

        fun resourceUri(context: Context, value: String): Uri {
            if (value.startsWith("http://") || value.startsWith("https://")) {
                val uri = Uri.parse(value)
                require(!uri.host.isNullOrEmpty() && uri.userInfo == null && value.length <= 4096) { "invalid media URL" }
                return uri
            }
            require(!value.contains("://")) { "only HTTP(S) or workspace files are supported" }
            val file = workspaceFile(context, value)
            require(file.isFile) { "workspace file does not exist" }
            return Uri.fromFile(file)
        }
    }

    fun settings(): String = AppSettings.read(app).toString()
    fun deviceModel(): TvResult = tv.deviceModel()
    fun uptimeSeconds(): TvResult = tv.uptimeSeconds()
    fun deviceIp(): TvResult = tv.deviceIp()
    fun launch(target: String): TvResult = onMain { if (ringing()) TvResult(false, RINGING) else tv.launch(target) }

    fun updateState(json: String) {
        if (closed) return
        connection = JSONObject(json)
        main.post { GadgetService.connectionChanged(connection.optString("state", "starting")) }
    }

    fun emit(type: String, data: JSONObject, notify: Boolean = false) {
        if (!closed && events.size < 100) events.add(JSONObject().put("type", type).put("data", data).apply { if (notify) put("notify", true) })
    }
    fun drainEvents(): String {
        val result = JSONArray()
        while (true) result.put(events.poll() ?: break)
        return result.toString()
    }

    private fun <T> onMain(action: () -> T): T {
        check(!closed) { "native runtime stopped" }
        if (Looper.myLooper() == Looper.getMainLooper()) return action()
        val task = FutureTask { check(!closed) { "native runtime stopped" }; action() }
        main.post(task)
        return try { task.get(8, TimeUnit.SECONDS) } catch (e: Exception) {
            task.cancel(false)
            throw e
        }
    }

    private fun ringing() = Ringer.ringing.isNotEmpty() || IncomingCall.ringing != null
    private fun quiet() = check(!ringing()) { RINGING }

    private fun hold(card: JSONObject?) {
        heldCard = card
        heldUntil = card?.let { expiryOf(it) } ?: 0L
        Ringer.unobserve(ringChanged); IncomingCall.unobserve(ringChanged); CallSession.unobserve(ringChanged)
        if (card == null) return
        Ringer.observe(ringChanged); IncomingCall.observe(ringChanged); CallSession.observe(ringChanged)
    }

    /** When a waiting card stops being worth showing: its ttl from arrival, or never. */
    private fun expiryOf(request: JSONObject): Long =
        if (request.has("ttl_s")) android.os.SystemClock.elapsedRealtime() + request.optLong("ttl_s") * 1000 else Long.MAX_VALUE

    private fun expired(until: Long) = android.os.SystemClock.elapsedRealtime() >= until

    /** Cards still to come, for the standby screen: the queue, and one held for the ringing. */
    fun waitingCount(): Int = cardQueue.size + if (heldCard != null) 1 else 0

    private fun enqueue(request: JSONObject) {
        cardQueue.removeAll { expired(it.until) }
        while (cardQueue.size >= QUEUE_MAX) cardQueue.removeFirst()
        cardQueue.addLast(QueuedCard(request, expiryOf(request)))
    }

    /** Puts a card on the screen now: the call screen on a TV, else a screen of its own. Its sound and its standby copy start here, not when it queued. */
    private fun displayCard(request: JSONObject) {
        currentCard = request
        try {
            if (!CallActivity.offerCard(request)) open(DisplayActivity::class.java, request)
        } catch (e: IllegalArgumentException) {
            currentCard = null
            throw e
        }
        LastCard.keep(request)
        if (cardSound(request)) playCardSound()
    }

    /** Shows the next waiting card, if the screen is free. While something rings it waits as the held card instead. */
    private fun advanceQueue() {
        if (closed || currentCard != null) return
        if (heldCard != null) { showHeld(); return }   // a held card is ahead of the queue
        cardQueue.removeAll { expired(it.until) }
        val next = cardQueue.firstOrNull() ?: return
        if (ringing()) {
            if (heldCard == null) { cardQueue.removeFirst(); hold(next.request) }
            return
        }
        cardQueue.removeFirst()
        try { displayCard(next.request) } catch (_: IllegalArgumentException) {
            // Nowhere to show it (overlay taken away): keep it at the front for the next chance.
            cardQueue.addFirst(next)
            screen = JSONObject().put("state", "hidden")
        }
    }

    /** A card panel is on the screen (also a rebuilt screen showing the same card again). */
    fun cardShown(request: JSONObject) { currentCard = request }

    /** The card on the screen went away: dismissed, closed, acknowledged, or out of time. The next one takes its place. */
    fun cardGone(jobId: String) {
        if (currentCard?.optString("job_id") != jobId) return
        currentCard = null
        main.post { advanceQueue() }
    }

    /** The player that replaced a card went away, so waiting cards may come now. */
    fun mediaGone() { main.post { advanceQueue() } }

    /** Playback ended by itself: the player screen closes back to standby, so a readout leaves nothing up. */
    private fun mediaEnded(jobId: String) = closeMediaSoon(jobId)

    /** The player screen appeared (or was rebuilt) after playback had already ended: same close. */
    fun mediaShown(jobId: String) { if (media.ended(jobId)) closeMediaSoon(jobId) }

    /**
     * Closes the player screen a beat after the end, re-reading everything then: pausing or seeking back in
     * that beat, a new play, or a card taking the screen all keep it up. Closing runs through [mediaGone],
     * so waiting cards still come next.
     */
    private fun closeMediaSoon(jobId: String) {
        mediaClose?.let { main.removeCallbacks(it) }
        val close = Runnable {
            mediaClose = null
            if (!closed && media.ended(jobId) &&
                screen.optString("mode") == "media" && screen.optString("job_id") == jobId)
                museScreen.get()?.closeMuseScreen()
        }
        mediaClose = close
        main.postDelayed(close, MEDIA_CLOSE_MS)
    }

    /** After the ringing, or after the call if that is how it ended: only a TV's call screen shows a card itself. */
    private fun showHeld() {
        val card = heldCard ?: return
        if (ringing()) return
        if (expired(heldUntil)) { hold(null); advanceQueue(); return }
        if (currentCard != null) return   // a card is up; this one keeps waiting behind it
        val shown = CallActivity.offerCard(card)
        if (!shown && CallSession.isActive()) return
        hold(null)
        currentCard = card
        if (!shown) try { open(DisplayActivity::class.java, card) } catch (_: IllegalArgumentException) {
            currentCard = null
            screen = JSONObject().put("state", "hidden"); return
        }
        LastCard.keep(card)
        if (cardSound(card)) playCardSound()
    }

    /** Whether a card sounds: its own sound (true, or the word for what it plays) wins, even in silent hours; without one, the setting decides, unless silent hours apply. Anything else is refused. */
    private fun cardSound(request: JSONObject): Boolean {
        if (!request.has("sound") || request.isNull("sound")) {
            val settings = AppSettings.read(app)
            return settings.optBoolean(CARD_SOUND_DEFAULT, false) && !inSilentHours(settings)
        }
        return when (val sound = request.get("sound")) {
            is Boolean -> sound
            "notification" -> true
            else -> throw IllegalArgumentException("sound must be true or \"notification\"")
        }
    }

    /** Minutes since midnight for an "HH:MM" setting, or null when it is not one. */
    private fun minutesOf(value: String): Int? {
        val match = Regex("(\\d{1,2}):(\\d{2})").matchEntire(value.trim()) ?: return null
        val (hour, minute) = match.destructured
        return if (hour.toInt() in 0..23 && minute.toInt() in 0..59) hour.toInt() * 60 + minute.toInt() else null
    }

    /** Silent hours wrap midnight when the start is after the end; equal times mean no silent period. */
    private fun inSilentHours(settings: JSONObject): Boolean {
        if (!settings.optBoolean(CARD_SOUND_SILENT, false)) return false
        val start = minutesOf(settings.optString(CARD_SOUND_SILENT_START, "23:00")) ?: return false
        val end = minutesOf(settings.optString(CARD_SOUND_SILENT_END, "07:00")) ?: return false
        if (start == end) return false
        val now = java.util.Calendar.getInstance().let { it.get(java.util.Calendar.HOUR_OF_DAY) * 60 + it.get(java.util.Calendar.MINUTE) }
        return if (start < end) now in start until end else now >= start || now < end
    }

    /** The device's own notification sound, once, as the card appears. Never over a ringing alarm or call, or a call itself. Main thread. */
    private fun playCardSound() {
        if (ringing() || CallSession.isActive()) return
        val uri = RingtoneManager.getActualDefaultRingtoneUri(app, RingtoneManager.TYPE_NOTIFICATION)
            ?: RingtoneManager.getActualDefaultRingtoneUri(app, RingtoneManager.TYPE_ALARM) ?: return
        try {
            cardRingtone?.stop()
            cardRingtone = RingtoneManager.getRingtone(app, uri)?.apply {
                audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
                play()
            }
        } catch (_: Exception) { /* A card without its sound is still a card. */ }
    }

    fun canPresent(): Boolean = GadgetApplication.visibleActivity.get() != null || Settings.canDrawOverlays(app)

    private fun open(activity: Class<out Activity>, request: JSONObject? = null) {
        require(canPresent()) { "Open the app or grant overlay access to show this screen" }
        app.startActivity(Intent(app, activity).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .apply { request?.let { putExtra("request", it.toString()) } })
    }

    fun invoke(command: String, paramsJson: String): String = try {
        val params = JSONObject(paramsJson)
        val payload = when (command) {
            "cast.discover" -> CastDiscovery.discover(app)
            // On the caller's worker: it downloads the picture before keeping it.
            "standby.avatar.set" -> StandbyAvatar.set(app, params.getString("image"),
                if (params.isNull("status")) StandbyAvatar.IDLE else params.getString("status"))
            "vision.analyze" -> vision(params)
            // On the caller's worker: the Hey Muse row loads a library the first time.
            "call.request" -> {
                val video = params.optBoolean("video")
                if (video) CallSession.videoStatus.check()   // on the caller's worker too
                onMain { IncomingCall.request(app, params.getString("reason"), video) }
            }
            "doctor.android" -> JSONObject().put("checks", Doctor.androidChecks(app))
            "sensors.read" -> {
                onMain { sensors.sample() }
                Thread.sleep(350)
                onMain { sensors.snapshot() }
            }
            else -> onMain { dispatch(command, params) }
        }
        JSONObject().put("ok", true).put("payload", payload).toString()
    } catch (exc: Exception) {
        val cause = exc.cause ?: exc
        val detail = if (cause is IllegalArgumentException || cause is IllegalStateException) cause.message else cause.javaClass.simpleName
        JSONObject().put("ok", false).put("error", detail ?: "native command failed").toString()
    }

    private fun dispatch(command: String, params: JSONObject): JSONObject = when (command) {
        "device.capabilities" -> {
            val pm = app.packageManager
            JSONObject().put("platform", "android").put("sdk", Build.VERSION.SDK_INT)
                .put("model", Build.MODEL).put("screen", true).put("can_present", canPresent())
                .put("native_media", true).put("speech", media.speechStatus())
                .put("microphone", Hardware.micAvailable(app))
                .put("microphone_permission", app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                .put("speech_recognizer", Hardware.recognizerAvailable(app))
                .put("on_device_speech", Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(app))
                .put("camera", pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY))
                .put("camera_permission", app.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
                .put("offline_ocr", true).put("offline_barcodes", true).put("sensors", sensors.available())
        }
        "apps.list" -> {
            val entries = linkedMapOf<String, JSONObject>()
            for (category in listOf(Intent.CATEGORY_LAUNCHER, Intent.CATEGORY_LEANBACK_LAUNCHER)) {
                @Suppress("DEPRECATION")
                val results = app.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(category), 0)
                for (result in results) entries[result.activityInfo.packageName] = JSONObject()
                    .put("package", result.activityInfo.packageName).put("name", result.loadLabel(app.packageManager).toString())
            }
            JSONObject().put("apps", JSONArray(entries.values.sortedBy { it.optString("name") }))
        }
        "screen.show" -> {
            val request = JSONObject(params.toString()).put("job_id", UUID.randomUUID().toString()).put("mode", "card")
            require(request.optString("text").length <= 20000 && request.optString("title").length <= 300) { "card text is too long" }
            val buttons = request.optJSONArray("buttons") ?: JSONArray()
            require(buttons.length() <= 6) { "maximum 6 buttons" }
            val ids = mutableSetOf<String>()
            for (i in 0 until buttons.length()) {
                val button = buttons.getJSONObject(i)
                require(button.getString("id").matches(Regex("[A-Za-z0-9_-]{1,64}")) && ids.add(button.getString("id"))) { "button IDs must be unique" }
                require(button.getString("label").length in 1..100) { "invalid button label" }
            }
            if (request.has("ttl_s")) require(request.getInt("ttl_s") in 1..86400) { "ttl_s must be 1..86400" }
            if (request.has("image")) resourceUri(app, request.getString("image"))
            cardSound(request)   // refused here if malformed; decided again when the card is shown
            val waits = ringing()
            val state = when {
                waits && heldCard == null && currentCard == null && cardQueue.isEmpty() -> {
                    require(canPresent()) { "Open the app or grant overlay access to show this screen" }
                    hold(request)   // its sound plays when it is shown, in showHeld
                    screen = JSONObject().put("state", "waiting").put("job_id", request.getString("job_id"))
                    "waiting"
                }
                // A card is up (or others wait): this one queues behind them instead of replacing anything.
                currentCard != null || heldCard != null || cardQueue.isNotEmpty() -> {
                    enqueue(request)
                    if (!waits) advanceQueue()   // the screen may have freed since the queue stalled
                    "queued"
                }
                else -> { displayCard(request); "requested" }
            }
            JSONObject().put("state", state).put("job_id", request.getString("job_id")).put("queue", cardQueue.size)
        }
        "chat.destination.add" -> ChatDestinations.add(app, params.getString("name"), params.getString("session_id"))
        "chat.destination.list" -> ChatDestinations.described(app)
        "chat.destination.select" -> ChatDestinations.select(app, if (params.isNull("session_id")) null else params.optString("session_id"))
        "screen.clear" -> {
            LastCard.clear(); hold(null); cardQueue.clear(); currentCard = null
            museScreen.get()?.closeMuseScreen(); screen = JSONObject().put("state", "hidden"); screen
        }
        "screen.status" -> JSONObject(screen.toString()).put("queue", cardQueue.size).put("waiting", heldCard != null)
        "standby.avatar.clear" -> StandbyAvatar.clear(app, if (params.isNull("status")) null else params.getString("status"))
        "standby.status.set" -> StandbyAvatar.setStatus(app, params.getString("status"))
        "standby.status.get" -> StandbyAvatar.described(app)
        "standby.info.set" -> StandbyInfo.set(app, params.getString("text"))
        "standby.info.get" -> StandbyInfo.described(app)
        "media.play" -> {
            quiet()
            require(canPresent()) { "Open the app or grant overlay access to show the player" }
            val result = media.play(params)
            currentCard = null   // the player takes the card's place; waiting cards come when it goes
            open(DisplayActivity::class.java, JSONObject().put("mode", "media").put("job_id", result.getString("job_id")))
            result
        }
        "media.control" -> media.control(params)
        "media.status" -> media.status()
        "speech.say" -> media.speak(params)
        "speech.status" -> media.speechStatus()
        "speech.stop" -> media.stopSpeech()
        "voice.listen" -> {
            quiet()
            require(Hardware.callMicAvailable(app)) { "No microphone on this device" }
            require(Hardware.recognizerAvailable(app)) { "No speech recognizer on this device. Install or enable one, for example the Google app." }
            open(VoiceActivity::class.java)
            JSONObject().put("state", "awaiting_user")
        }
        "camera.capture" -> {
            quiet()
            require(app.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) { "No camera on this device" }
            open(CameraActivity::class.java)
            JSONObject().put("state", "awaiting_user")
        }
        "alarm.set" -> alarmSet(Alarms.setAlarm(app, params.getString("time"), strings(params.optJSONArray("days")), params.optString("label")))
        "timer.set" -> alarmSet(Alarms.setTimer(app, params.getInt("seconds"), params.optString("label")))
        "alarm.list" -> {
            val now = Alarms.now()
            JSONObject().put("alarms", JSONArray(Alarms.all(app).map { it.described(now) })).put("timezone", java.util.TimeZone.getDefault().id)
                .put("ringing", JSONArray(Ringer.ringing.map { it.described(now) }))
        }
        "alarm.delete" -> JSONObject().put("deleted", Alarms.delete(app, params.getString("id")))
        "alarm.stop" -> JSONObject().put("stopped", Ringer.stop())
        "intent.send" -> sendIntent(params)
        else -> error("unsupported native command")
    }

    private fun strings(array: JSONArray?): List<String> = (0 until (array?.length() ?: 0)).map {
        requireNotNull(array!!.get(it) as? String) { "days must be mon, tue, wed, thu, fri, sat or sun" }
    }

    /** What Muse may promise: when it rings, and what will be missing then. */
    private fun alarmSet(alarm: Alarm): JSONObject = alarm.described(Alarms.now()).put("timezone", java.util.TimeZone.getDefault().id)
        .put("exact", Alarms.exact(app)).put("screen", if (Hardware.isTv(app)) Settings.canDrawOverlays(app) else GadgetService.notificationsVisible(app, RingerService.CHANNEL) || Settings.canDrawOverlays(app))

    /** Developer mode only, and only on behalf of an Android custom command. Never logs data or extras. */
    private fun sendIntent(params: JSONObject): JSONObject {
        check(AppSettings.read(app).optBoolean("developer", false)) { "intent.send needs trusted developer mode" }
        val action = params.getString("action")
        require(action.isNotBlank() && action.length <= 256) { "invalid intent action" }
        val target = if (params.has("target")) params.getString("target") else "activity"
        require(target == "activity" || target == "broadcast" || target == "service") { "intent target must be activity, broadcast or service" }
        if (target == "activity") quiet()
        val intent = Intent(action)
        if (target == "activity") intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (params.has("component")) intent.component = componentOf(params.get("component"))
        require(target != "service" || intent.component != null) { "intent service needs a component" }
        if (params.has("data")) {
            val data = params.getString("data")
            require(data.isNotEmpty() && data.length <= 4096) { "invalid intent data" }
            intent.data = Uri.parse(data)
        }
        if (params.has("package")) intent.setPackage(params.getString("package").also {
            require(it.length in 1..256) { "invalid package" }
            require(it != app.packageName) { "intent can't target this app" }
        })
        params.optJSONObject("extras")?.let { extras ->
            require(extras.length() <= 50) { "at most 50 extras" }
            for (key in extras.keys()) {
                val value = extras.get(key)
                require(key.length in 1..128 && value is String && value.length <= 8192) { "extras must be text" }
                intent.putExtra(key, value)
            }
        }
        when (target) {
            "broadcast" -> try {
                app.sendBroadcast(intent)
            } catch (_: SecurityException) {
                error("not allowed")
            }
            "service" -> {
                val started = try {
                    app.startService(intent)
                } catch (_: IllegalStateException) {
                    error("this service can't be started from the background")
                } catch (_: SecurityException) {
                    error("not allowed")
                }
                if (started == null) error("no app can handle this intent")
            }
            else -> try {
                app.startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                error("no app can handle this intent")
            } catch (_: SecurityException) {
                error("no app can handle this intent")
            }
        }
        return JSONObject().put("state", "dispatched").put("target", target)
    }

    /** "<package>/<class>"; a class starting with "." is under the package, as in `am`. Rejects anything else with a fixed error. */
    private fun componentOf(value: Any): ComponentName {
        val text = value as? String
        val match = text?.let { COMPONENT.matchEntire(it) }
        require(match != null && match.groupValues[2].trimStart('.').isNotEmpty()) { "intent component must be <package>/<class>" }
        val (pkg, cls) = match.destructured.let { it.component1() to it.component2() }
        // This app's own private components must not be reachable from a custom command.
        require(pkg != app.packageName) { "intent can't target this app" }
        return ComponentName(pkg, if (cls.startsWith(".")) pkg + cls else cls)
    }

    private fun vision(params: JSONObject): JSONObject {
        val path = workspaceFile(app, params.getString("path"))
        require(path.isFile && path.length() <= 16 * 1024 * 1024) { "image missing or exceeds 16 MiB" }
        val mode = params.optString("mode", "both")
        require(mode in listOf("text", "barcode", "both")) { "mode must be text, barcode or both" }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path.path, bounds)
        require(bounds.outWidth in 1..16000 && bounds.outHeight in 1..16000) { "unsupported image dimensions" }
        val options = BitmapFactory.Options().apply { inSampleSize = 1 }
        while (bounds.outWidth / options.inSampleSize > 2048 || bounds.outHeight / options.inSampleSize > 2048) options.inSampleSize *= 2
        val bitmap = BitmapFactory.decodeFile(path.path, options) ?: error("cannot decode image")
        try {
            val rotation = try {
                when (androidx.exifinterface.media.ExifInterface(path.path).getAttributeInt(androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION, 1)) {
                    androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
            } catch (_: Exception) { 0 }
            val image = InputImage.fromBitmap(bitmap, rotation)
            val result = JSONObject().put("processing", "on_device").put("path", params.getString("path"))
            if (mode != "barcode") {
                val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                try { result.put("text", Tasks.await(recognizer.process(image), 20, TimeUnit.SECONDS).text.take(20000)) }
                finally { recognizer.close() }
            }
            if (mode != "text") {
                val scanner = BarcodeScanning.getClient()
                try {
                    val codes = Tasks.await(scanner.process(image), 15, TimeUnit.SECONDS)
                    result.put("barcodes", JSONArray(codes.take(50).map { JSONObject().put("value", it.rawValue?.take(4096)).put("format", it.format) }))
                } finally { scanner.close() }
            }
            return result
        } finally { bitmap.recycle() }
    }

    fun close() {
        closed = true
        mediaClose?.let { main.removeCallbacks(it) }; mediaClose = null
        hold(null); cardQueue.clear(); currentCard = null
        museScreen.get()?.closeMuseScreen()
        media.close()
        sensors.close()
        if (current === this) current = null
    }
}
