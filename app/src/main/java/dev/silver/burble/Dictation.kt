package dev.silver.burble

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.Locale
import java.util.Properties

/**
 * The one dictation in progress, shared by every trigger (bubble, accessibility button,
 * Quick Settings tile). Triggers call [toggle] or [cancel]; overlays and the tile render [state].
 */
object Dictation {

    sealed interface State {
        data object Idle : State
        data object Listening : State
        /** Audio ended; waiting for the server's final text. */
        data object Finishing : State
        /** [output] says where the text went: the field, or only the clipboard. */
        data class Done(val text: String, val output: Output) : State
        data class Error(
            val kind: ErrorKind,
            val detail: String? = null,
            /**
             * The audio is kept and [retry] sends it again. The error then waits for the user,
             * who taps to retry or drags to ✕ to drop the audio, however long that takes: a quota
             * or a rejection may pass, and its words are kept. Its label still goes after 4 s.
             */
            val canRetry: Boolean = false,
        ) : State
    }

    /** [UNSENT]: audio a stopped process left behind ([recover]). */
    enum class ErrorKind { NO_MIC, NOTHING_HEARD, QUOTA, REJECTED, NETWORK, OTHER, UNSENT }

    private val main = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    /**
     * The voice against the room ([VoiceLevel]), 0..1, every 32 ms while listening.
     * Drives the wave, which treats anything under 0.5 as silence.
     */
    private val _level = MutableStateFlow(0f)
    val level: StateFlow<Float> = _level.asStateFlow()

    private var session: DictationSession? = null
    /** The field the dictation started in; the text goes back there even if it lost focus. */
    private var target: InsertionService.Target? = null
    private var debug = false
    private var app: Context? = null
    @Volatile private var levelOverride: Float? = null

    fun toggle(context: Context) {
        when (_state.value) {
            State.Listening -> stop()
            // The session is no longer active while finishing; starting here would run two.
            State.Finishing -> Unit
            else -> if (!retry()) start(context)
        }
    }

    /** [mic] replaces the microphone; for the debug build's test hooks, as [DebugAudio] does. */
    fun start(context: Context, mic: (() -> PcmSource)? = null) {
        val app = context.applicationContext
        if (session?.isActive == true) return
        Latency.start("tap")
        if (app.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
            _state.value = State.Error(ErrorKind.NO_MIC)
            return
        }
        this.app = app
        // A failed dictation never gets here: a tap retries it.
        session?.cancel()
        _state.value = State.Listening
        InsertionService.instance?.forgetTapped()
        target = InsertionService.instance?.captureTarget()
        Log.d(TAG, "started; start field in ${target?.packageName ?: "none"}")
        levelOverride = null
        debug = app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        val settings = Prefs.settings.value
        // Read now, before the keyboard hides: the one the user is typing with says the language.
        val languages = if (settings.languagesFromKeyboard) KeyboardLanguages.read(app) else settings.languages
        val request = S3Request(
            language = languages.firstOrNull() ?: Locale.getDefault().toLanguageTag(),
            extraLanguages = languages.drop(1),
            // The field's app, never Burble's own: Gboard sends the app being typed into.
            triggerApp = target?.packageName?.takeIf { it != app.packageName },
        )
        val dir = File(pendingDir(app), System.currentTimeMillis().toString())
        saveRequest(dir, request)
        lateinit var s: DictationSession
        s = DictationSession(
            dir = dir,
            newRecognizer = { onDone -> DebugAudio.recognizer(app, onDone) ?: S3Stream(request, onDone) },
            onLevel = { heard ->
                val l = levelOverride ?: heard
                _level.value = l
                if (debug) Log.d(TAG, "level %.2f".format(l))
            },
            onResult = { r -> main.post { finish(app, s, r) } },
            // A stop after silence: the bubble shows it's getting the text, not still listening.
            onAudioEnd = {
                main.post {
                    if (session === s && _state.value == State.Listening) {
                        _level.value = 0f
                        _state.value = State.Finishing
                    }
                }
            },
            newMic = mic ?: DebugAudio.mic(app) ?: { Microphone() },
        )
        session = s
        // Before the microphone opens: the music stops before it can be heard.
        AudioFocus.hold(app)
        MicService.start(app)
        s.start()
    }

    /** Ends the audio and waits for the final text. */
    fun stop() {
        val s = session ?: return
        if (!s.isActive) return
        Latency.mark("stop tap")
        s.stop()
        _level.value = 0f
        _state.value = State.Finishing
    }

    /**
     * Sends the kept audio of a failed dictation again; the bubble calls it when tapped in the
     * error state. False when there is nothing to send.
     */
    fun retry(): Boolean {
        val st = _state.value as? State.Error ?: return false
        val s = session ?: return false
        if (!st.canRetry || !s.retry()) return false
        InsertionService.instance?.forgetTapped()
        _state.value = State.Finishing
        return true
    }

    /** Drops the dictation without delivering anything. */
    fun cancel() {
        session?.cancel()
        session = null
        target = null
        _level.value = 0f
        _state.value = State.Idle
        app?.let(::recover)
    }

    /**
     * Brings back a dictation whose process stopped before its text was delivered: its audio
     * waits as an [ErrorKind.UNSENT] error, which a tap sends and ✕ drops. The app calls it at
     * start; dropping one brings back the next.
     */
    fun recover(context: Context) {
        val app = context.applicationContext
        this.app = app
        if (session != null || _state.value != State.Idle) return
        val dirs = pendingDir(app).listFiles().orEmpty().filter { it.isDirectory }.sortedBy { it.name }
        for (dir in dirs) {
            val request = loadRequest(dir)
            lateinit var s: DictationSession
            val found = DictationSession.recover(dir,
                newRecognizer = { onDone -> DebugAudio.recognizer(app, onDone) ?: S3Stream(request, onDone) },
                onResult = { r -> main.post { finish(app, s, r) } })
            if (found == null) {
                dir.deleteRecursively() // stopped before any audio
                continue
            }
            s = found
            session = s
            target = null
            Log.i(TAG, "recovered an unsent dictation")
            _state.value = State.Error(ErrorKind.UNSENT, canRetry = true)
            return
        }
    }

    /**
     * Returns to [State.Idle] once an overlay has shown a [State.Done] or an [State.Error] that
     * doesn't wait; one that [State.Error.canRetry] keeps its audio for the user (P5).
     */
    fun acknowledge() {
        val st = _state.value
        if (st is State.Done || (st is State.Error && !st.canRetry)) _state.value = State.Idle
    }

    private fun dropSession() {
        session?.discard()
        session = null
        target = null
    }


    fun copy(context: Context, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("dictation", text))
    }

    /** Replaces the mic level until the dictation ends; for the debug build's test hook. */
    internal fun fakeLevel(level: Float) {
        levelOverride = level
        // No session to report it: show it straight away.
        if (session == null) _level.value = level
    }

    /**
     * Keeps listening without a real session, so a silent microphone can't end it; for the debug
     * build's test hook, before [fakeResult] or [fakeError].
     */
    internal fun fakeListening() {
        session?.cancel()
        session = null
        _state.value = State.Listening
    }

    /** Ends the dictation with [kind], as if it had failed; for the debug build's test hook. */
    internal fun fakeError(kind: ErrorKind, afterMs: Long = 0) {
        session?.cancel()
        session = null
        target = null
        _level.value = 0f
        if (afterMs > 0) _state.value = State.Finishing
        main.postDelayed({ _state.value = State.Error(kind) }, afterMs)
    }

    /** Delivers [text] as if the server had sent it; for the debug build's test hook. */
    internal fun fakeResult(context: Context, text: String, afterMs: Long = 0) {
        if (_state.value != State.Listening) target = InsertionService.instance?.captureTarget()
        session?.cancel()
        session = null
        _level.value = 0f
        _state.value = State.Finishing
        main.postDelayed({ finish(context.applicationContext, null, Result.success(text)) }, afterMs)
    }

    private fun finish(context: Context, from: DictationSession?, r: Result<String>) {
        if (_state.value == State.Idle || from !== session) return // cancelled or replaced
        Latency.mark("result on the main thread")
        _level.value = 0f
        // A failed dictation keeps its session, and with it the audio and the field, for retry.
        val retryable = r.isFailure && kindOf(r.exceptionOrNull()!!) != ErrorKind.NO_MIC
        val into = target
        val text = r.getOrNull()
        if (text != null && text.isNotBlank()) {
            // The audio goes once the words are in a field or on the clipboard. Cancelled or
            // replaced while the field is read back, the dictation delivers nothing more.
            val current = { _state.value != State.Idle && from === session }
            deliver(context, text, into, current) { done ->
                dropSession()
                _state.value = done
            }
            return
        }
        val next = r.fold(
            onSuccess = { State.Error(ErrorKind.NOTHING_HEARD) },
            onFailure = { e ->
                android.util.Log.e(TAG, "dictation failed: ${kindOf(e)}, ${describe(e)}")
                State.Error(kindOf(e), e.message?.take(120), canRetry = retryable)
            },
        )
        // A failure keeps the audio.
        if (!retryable) dropSession()
        _state.value = next
    }

    /**
     * Into the last text field the user tapped while dictating, else the field the dictation
     * started in; when neither takes them, onto the clipboard, where Android's own preview
     * offers paste and edit. Every result goes the same way, whatever Rambler's intent: a
     * command brings the user's own words ([S3Stream]). [done] gets the result: at once, or
     * once the field read back shows the words, up to [CHECK_MS] later. A field that took the
     * action but not the words gets them on the clipboard, since the audio goes after (P5).
     * Once [current] is false, nothing more happens: no read, no copy, no [done].
     */
    private fun deliver(context: Context, text: String, into: InsertionService.Target?, current: () -> Boolean,
                        done: (State) -> Unit) {
        val service = InsertionService.instance
        val tapped = service?.tappedTarget()
        if (service == null) {
            if (current()) done(toClipboard(context, text))
            return
        }
        var insertion: InsertionService.Insertion? = null
        val insert = { t: InsertionService.Target, took: (Boolean) -> Unit ->
            service.insert(t, text, current) { insertion = it; took(it != null) }
        }
        pickTarget(tapped, into, insert) { picked ->
            if (!current()) return@pickTarget
            if (picked == null) {
                if (tapped == null && into == null) Log.d(TAG, "insert fell back: no field tapped or focused at the start")
                val copied = toClipboard(context, text)
                service.showKeyboard()
                return@pickTarget done(copied)
            }
            val ins = insertion!!
            Latency.mark("inserted")
            service.showKeyboard(ins.field)
            confirm(service, ins, 0, current) { landed ->
                if (landed) {
                    Log.d(TAG, "delivered: inserted")
                    done(State.Done(text, Output.INSERT))
                } else {
                    Log.d(TAG, "insert fell back: ${ins.field.className} took the text but doesn't show it " +
                        "${CHECK_MS.sum()} ms later")
                    done(toClipboard(context, text))
                }
            }
        }
    }

    /** Reads [ins]'s field back now, then after each of [CHECK_MS], until its words show. */
    private fun confirm(service: InsertionService, ins: InsertionService.Insertion, step: Int, current: () -> Boolean,
                        then: (Boolean) -> Unit) {
        if (!current()) return
        if (service.landed(ins)) return then(true)
        if (step == CHECK_MS.size) return then(false)
        main.postDelayed({ confirm(service, ins, step + 1, current, then) }, CHECK_MS[step])
    }

    private fun toClipboard(context: Context, text: String): State {
        copy(context, text)
        Latency.mark("copied")
        Log.d(TAG, "delivered: clipboard")
        return State.Done(text, Output.CLIPBOARD)
    }

    internal fun kindOf(e: Throwable): ErrorKind = when (e) {
        is Unsent -> ErrorKind.UNSENT
        is MicException, is SecurityException -> ErrorKind.NO_MIC
        is S3Exception -> when (e.grpcStatus) {
            8 -> ErrorKind.QUOTA // RESOURCE_EXHAUSTED
            // PERMISSION_DENIED, UNAUTHENTICATED: the key or client is refused. UNIMPLEMENTED:
            // the method is gone. Each needs a new app version, not a retry.
            7, 16, 12 -> ErrorKind.REJECTED
            4, 14 -> ErrorKind.NETWORK // DEADLINE_EXCEEDED, UNAVAILABLE
            else -> ErrorKind.OTHER
        }
        is java.io.IOException -> ErrorKind.NETWORK
        else -> ErrorKind.OTHER
    }

    /** Each dictation's audio and request, in a folder named for its start time. */
    private fun pendingDir(context: Context) = File(context.noBackupFilesDir, "pending")

    /** What [recover] needs to send the audio again as it was first sent. */
    private fun saveRequest(dir: File, r: S3Request) {
        dir.mkdirs()
        val p = Properties()
        p["language"] = r.language
        p["extraLanguages"] = r.extraLanguages.joinToString(",")
        r.triggerApp?.let { p["triggerApp"] = it }
        runCatching { File(dir, REQUEST).outputStream().use { p.store(it, null) } }
            .onFailure { Log.w(TAG, "couldn't save the request", it) }
    }

    private fun loadRequest(dir: File): S3Request {
        val p = Properties()
        runCatching { File(dir, REQUEST).inputStream().use(p::load) }
        val language = p.getProperty("language") ?: return S3Request(language = Locale.getDefault().toLanguageTag())
        return S3Request(
            language = language,
            extraLanguages = p.getProperty("extraLanguages").orEmpty().split(',').filter { it.isNotBlank() },
            triggerApp = p.getProperty("triggerApp"),
        )
    }

    private const val REQUEST = "request.properties"
    /**
     * The waits between reads of a field after an insertion: 0.7 s in all. An EditText shows
     * the words at the first read; a Compose field a frame or more later.
     */
    private val CHECK_MS = longArrayOf(100, 150, 200, 250)
    private const val TAG = "Dictation"
}
