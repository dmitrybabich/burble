package dev.silver.burble

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import dev.silver.burble.overlay.Key
import dev.silver.burble.overlay.Overlay
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The accessibility service: hosts the bubble, remembers the field a dictation started in and
 * the last one the user taps during it, types the text into one of them while it's on screen,
 * and hides the keyboard while dictating. In "In text fields", it shows the bubble while a field has
 * input focus and the keyboard is up.
 */
class InsertionService : AccessibilityService() {

    private val scope = MainScope()
    private val main = Handler(Looper.getMainLooper())
    private var overlay: Overlay? = null

    /**
     * Set while a dictation holds the keyboard down, with what bringing it back needs; null while
     * Android shows it as usual.
     */
    private var keyboardHeld: Held? = null
    private val keyboardHidden get() = keyboardHeld != null

    /** Whether the keyboard was up when the dictation hid it, and the focused field's window then. */
    private class Held(val wasUp: Boolean, val window: Int?)

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = updateLock()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _connected.value = true
        registerReceiver(screen, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }, RECEIVER_NOT_EXPORTED)
        scope.launch {
            Prefs.settings.map { it.bubbleOn }.distinctUntilChanged().collect { on ->
                // Switched off mid-dictation: the words so far still land. Text waiting for a
                // field stays on the clipboard, and the keyboard comes back.
                if (!on && Dictation.state.value == Dictation.State.Listening) Dictation.stop()
            }
        }
        // The bubble stays until a dictation ends, so the microphone never runs without it.
        scope.launch {
            combine(Prefs.settings.map { it.bubbleOn }, Dictation.state.map { it.recording }) { on, recording -> on || recording }
                .distinctUntilChanged().collect(::setOverlay)
        }
        scope.launch { Dictation.state.collect(::followDictation) }
        scope.launch {
            Prefs.settings.map { it.bubbleShow }.distinctUntilChanged().collect { updateAway() }
        }
        updateLock()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        stopListening()
        // Unbound, this service's window token is dead: nothing may show the bubble any more,
        // and a new connection starts its own watchers.
        scope.coroutineContext.cancelChildren()
        setOverlay(false)
        _connected.value = false
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    /** The bubble is going: end the recording there, and deliver what it heard. */
    private fun stopListening() {
        if (Dictation.state.value == Dictation.State.Listening) Dictation.stop()
    }

    override fun onDestroy() {
        stopListening()
        _connected.value = false
        if (instance === this) instance = null
        scope.cancel()
        main.removeCallbacksAndMessages(null)
        showKeyboard()
        setOverlay(false)
        runCatching { unregisterReceiver(screen) }
        super.onDestroy()
    }

    // ---- bubble ----

    /**
     * Hosts the bubble as TYPE_ACCESSIBILITY_OVERLAY: no draw-over-apps permission, its
     * touches are trusted (Android 12 blocks touches passing through other apps' overlays),
     * apps that hide overlays (setHideOverlayWindows) don't hide it, and the windows under
     * it stay visible to [rootInActiveWindow], which insertion needs.
     */
    private fun setOverlay(on: Boolean) {
        if (on && overlay == null) {
            visibility.wake()
            // Starts hidden when it should, rather than showing until the delayed hide.
            main.removeCallbacks(goAway)
            main.removeCallbacks(keyboardWent)
            away = !shouldShow()
            // This service's own WindowManager: the accessibility overlay type is only granted
            // to its token.
            overlay = Overlay(this, getSystemService(WindowManager::class.java),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, onSnooze = ::snooze).also {
                it.locked = locked
                it.away = away
            }.takeIf { it.show() }?.also { it.handoffMode(handsOff) }
        } else if (!on) {
            overlay?.hide()
            overlay = null
        }
    }

    private var locked = false
        set(value) { field = value; overlay?.locked = value }

    private fun updateLock() {
        val was = locked
        locked = getSystemService(KeyguardManager::class.java).isKeyguardLocked
        if (was == locked) return
        if (locked) {
            // The lock screen's password may need the keyboard: never keep it hidden there.
            showKeyboard()
            Dictation.dismissResult()
        } else {
            visibility.wake()
            followDictation(Dictation.state.value)
        }
    }

    // ---- snooze ----

    private val visibility = Visibility<FieldKey>()

    /**
     * A field, as compared across nodes: AccessibilityNodeInfo.equals is identity before
     * Android 13, so two nodes for one field never match there.
     */
    private data class FieldKey(val window: Int, val id: String?, val bounds: Rect)

    private fun AccessibilityNodeInfo.key() = FieldKey(windowId, viewIdResourceName, Rect().also(::getBoundsInScreen))

    private fun snooze() {
        visibility.snooze(focusedField()?.key())
        main.removeCallbacks(goAway)
        away = true
    }

    private var away = false
        set(value) { field = value; overlay?.away = value }

    /**
     * The keyboard has gone: the bubble goes in one frame, not with a fade. Android drops the
     * keyboard's window from the list only after it has slid away, so a fade would trail it.
     */
    private fun goWithKeyboard() {
        away = true
        overlay?.goAtOnce()
    }

    /**
     * Keyed on input focus and the keyboard. A dictation and its result keep the bubble up, so the
     * keyboard a dictation hides doesn't count. It goes [AWAY_MS] after focus leaves, so moving
     * between fields doesn't flicker it. It goes with the keyboard ([goWithKeyboard]), whether
     * Back kept focus in the field or not: at once when [keyboardLeft], else [KEYBOARD_GONE_MS]
     * later, as it does when the keyboard has only just come up, since its window drops out of the
     * list for a moment as it shows, or when Burble's wait for the keyboard it asked back is over.
     */
    private fun updateAway(keyboardLeft: Boolean = false) {
        main.removeCallbacks(goAway)
        main.removeCallbacks(keyboardWent)
        main.removeCallbacks(cardFocusLost)
        val field = focusedField()
        if (field == null) main.postDelayed(cardFocusLost, 350L)
        val mode = Prefs.settings.value.bubbleShow
        visibility.focus(field?.key(), mode)
        val handsOff = keyboardHandsOff()
        when {
            shouldShow(field, handsOff) -> away = false
            // The keyboard's mic key takes over as it comes up: no fade lagging behind it.
            handsOff -> away = true
            away -> Unit
            keyboardLeft && SystemClock.uptimeMillis() - keyboardCameAt >= KEYBOARD_SETTLE_MS -> goWithKeyboard()
            field == null -> main.postDelayed(goAway, AWAY_MS)
            else -> main.postDelayed(keyboardWent, KEYBOARD_GONE_MS)
        }
    }

    private fun shouldShow(field: AccessibilityNodeInfo? = focusedField(), handsOff: Boolean = keyboardHandsOff()): Boolean {
        val dictating = when (Dictation.state.value) {
            Dictation.State.Listening, Dictation.State.Finishing, is Dictation.State.Done -> true
            is Dictation.State.Error -> field != null || Prefs.settings.value.bubbleShow == BubbleShow.ALWAYS
            Dictation.State.Idle -> false
        }
        return visibility.shows(dictating, Prefs.settings.value.bubbleShow, field != null && keyboardUpFor(field), handsOff)
    }

    /**
     * The keyboard is up, or Burble keeps it down or is bringing it back. On Burble's own screens
     * a field is enough: Try it keeps the keyboard down on purpose.
     */
    private fun keyboardUpFor(field: AccessibilityNodeInfo) =
        keyboardHidden || keyboardShown() || field.packageName == packageName ||
            SystemClock.uptimeMillis() - keyboardAskedAt < KEYBOARD_WAIT_MS + BLIP_TIMEOUT_MS

    /** When Burble last asked for the keyboard back, in uptimeMillis. */
    private var keyboardAskedAt = Long.MIN_VALUE / 2

    private val keyboardWaitOver = Runnable { updateAway() }

    // ---- handoff ----

    /** A keyboard that hands off to Burble (it said hello, and is the default one) is up. */
    private fun keyboardHandsOff() = Handoff.activeFor(this) && keyboardShown()

    private var handsOff = false

    /**
     * Hides the bubble as a keyboard that hands off comes up, shows it again once it's gone: gone
     * for [KEYBOARD_GONE_MS], since its window drops out of the list for a moment as it shows.
     */
    fun followKeyboard() {
        val now = keyboardHandsOff()
        main.removeCallbacks(keyboardGone)
        if (now == handsOff) return
        if (!now) {
            main.postDelayed(keyboardGone, KEYBOARD_GONE_MS)
            return
        }
        setHandsOff(true)
    }

    private val keyboardGone = Runnable { if (!keyboardHandsOff()) setHandsOff(false) }

    private fun setHandsOff(on: Boolean) {
        handsOff = on
        overlay?.handoffMode(on)
        updateAway()
    }

    /**
     * The keyboard's mic key started a dictation ([HandoffProvider]): the bubble comes out of
     * [key] and waits just above [keyboardTop], where the keyboard's top edge was. [onDrawn] once
     * its first frame is on screen.
     */
    internal fun emergeFrom(key: Key, keyboardTop: Float, onDrawn: () -> Unit) {
        overlay?.emergeFrom(key, keyboardTop, onDrawn) ?: onDrawn()
    }

    /**
     * The keyboard that started the dictation is coming back, its mic key at [key]: the bubble
     * flies back into it. When, in uptimeMillis, the keyboard should show its key again.
     */
    internal fun keyboardBack(key: Key?): Long {
        key?.let { overlay?.keySeen(it) }
        return overlay?.keyboardBack(key) ?: 0L
    }

    /** The keyboard learns its tap started a dictation: the bubble leaves the key. */
    internal fun releaseFlight() {
        overlay?.release()
    }

    /** The dictation [emergeFrom] was for didn't start. */
    internal fun abortFlight() {
        overlay?.abortFlight()
    }

    private val goAway = Runnable { away = true }
    private val cardFocusLost = Runnable {
        if (focusedField() == null) Dictation.onInputLostFocus()
    }
    private val cardFocusCheck = Runnable {
        if (Dictation.resultCard.value != null) {
            if (focusedField() == null) {
                main.removeCallbacks(cardFocusLost)
                main.postDelayed(cardFocusLost, 350L)
            } else {
                main.removeCallbacks(cardFocusLost)
            }
        }
    }

    private val keyboardWent = Runnable { goWithKeyboard() }

    /** Whether the keyboard's window was there at the last window change. */
    private var keyboardWasShown = false

    /** When the keyboard's window last came, in uptimeMillis. */
    private var keyboardCameAt = Long.MIN_VALUE / 2

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Not every unlock sends ACTION_USER_PRESENT, but a window always changes when the lock
        // screen goes.
        if (locked) updateLock()
        // Switched off, Burble doesn't follow focus at all.
        if (!Prefs.settings.value.bubbleOn) return
        if (event?.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED) {
            event.source?.takeIf(::isField)?.let { appFocused = it }
        }
        if (event != null && Dictation.state.value.recording && tappedField(event)) noteTap(event)
        if (Dictation.resultCard.value != null && event?.eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            main.removeCallbacks(cardFocusCheck)
            main.postDelayed(cardFocusCheck, 120)
        }
        // The keyboard came or went: with a keyboard that hands off, the bubble steps aside; with
        // "In text fields", it comes and goes with the keyboard.
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            followKeyboard()
            val shown = keyboardShown()
            val keyboardMoved = shown != keyboardWasShown
            if (shown && !keyboardWasShown) keyboardCameAt = SystemClock.uptimeMillis()
            keyboardWasShown = shown
            if (Prefs.settings.value.bubbleShow == BubbleShow.TYPING) {
                main.removeCallbacks(focusCheck)
                // The keyboard came or went: follow it now, not after the focus burst settles.
                if (keyboardMoved) updateAway(keyboardLeft = !shown) else main.postDelayed(focusCheck, 120)
            }
            return
        }
        // A scroll in another app: the user has moved on, the idle bubble rests now. Not a focus
        // change, so nothing more to look at.
        if (event?.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            if (event.packageName != packageName) overlay?.elsewhere()
            return
        }
        if (Prefs.settings.value.bubbleShow == BubbleShow.ALWAYS && !visibility.snoozed) return
        // Focus moves in bursts (a window opens, then a field takes focus): look once it settles.
        main.removeCallbacks(focusCheck)
        main.postDelayed(focusCheck, 120)
    }

    private val focusCheck = Runnable { updateAway() }

    // ---- the field tapped while dictating ----

    /**
     * The last text field the user tapped while dictating: where they want the words. A tap, not
     * a focus change an app makes on its own; never a password field. The bubble has no text
     * field, so it never counts.
     */
    private var tapped: Target? = null

    /**
     * A tap on a field that hasn't focus only focuses it: Android sends no click. So a focus
     * change counts when a finger went down outside the bubble just before; a click always does.
     */
    private fun tappedField(event: AccessibilityEvent) = when (event.eventType) {
        AccessibilityEvent.TYPE_VIEW_CLICKED -> true
        AccessibilityEvent.TYPE_VIEW_FOCUSED ->
            SystemClock.uptimeMillis() - (overlay?.touchedOutsideAt ?: 0L) < TAP_MS
        else -> false
    }

    private fun noteTap(event: AccessibilityEvent) {
        val node = event.source ?: return
        if (!node.isEditable || node.isPassword) return
        tapped = targetOf(node, event.packageName?.toString())
    }

    fun tappedTarget(): Target? = tapped

    fun forgetTapped() {
        tapped = null
    }

    /** The text field with input focus. Never a password field: no words go there, spoken aloud. */
    /**
     * The text field with input focus, wherever it is on screen, tapped or focused by its app;
     * never a password field. Some apps' focus doesn't sit in the active window, or sits on a
     * container around the field: those are looked for too.
     */
    private fun focusedField(): AccessibilityNodeInfo? {
        restoring?.let { return it.takeIf(::isField) }
        val active = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        return startField(sequence {
            yield(active)
            val any = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            yield(any)
            yield(any?.let(::focusedFieldIn) ?: active?.let(::focusedFieldIn))
            yield(appFocused?.takeIf { it.refresh() && it.isFocused && it.isVisibleToUser })
        }, ::isField)
    }

    private fun isField(n: AccessibilityNodeInfo) = n.isEditable && !n.isPassword

    /**
     * A focused text field under [container], a few levels down. At most [FIELD_SEARCH_NODES]
     * nodes: each is a call into the app, and focus can rest on a whole web page.
     */
    private fun focusedFieldIn(container: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var budget = FIELD_SEARCH_NODES
        fun walk(n: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
            if (depth > 0 && n.isFocused && isField(n)) return n
            if (depth >= 8) return null
            for (i in 0 until n.childCount) {
                if (--budget < 0) return null
                n.getChild(i)?.let { walk(it, depth + 1) }?.let { return it }
            }
            return null
        }
        return walk(container, 0)
    }

    /** The last text field that took focus, by a tap or its app's own doing. */
    private var appFocused: AccessibilityNodeInfo? = null

    /** The field whose window [blipFocus] took focus from: it still counts as focused. */
    private var restoring: AccessibilityNodeInfo? = null

    override fun onInterrupt() = Unit

    // ---- keyboard ----

    // Hidden while listening and finishing only: back the moment the words land, or go to the
    // clipboard, or fail.
    private fun followDictation(state: Dictation.State) {
        if (state.recording) {
            if (Prefs.settings.value.hideKeyboard) hideKeyboard()
        } else {
            showKeyboard()
        }
        updateAway()
    }

    private fun hideKeyboard() {
        if (keyboardHidden) return
        val h = Held(wasUp = keyboardShown(), window = focusedField()?.windowId)
        if (softKeyboardController.setShowMode(SHOW_MODE_HIDDEN)) keyboardHeld = h
    }

    /**
     * The show mode alone doesn't bring the keyboard back: Android waits for the app to ask for
     * it again. A click on [field], the one the words went into, else the field with focus, asks
     * again; never a password field, never one off screen. A field that asked while the
     * keyboard was hidden (tapped during the dictation, or its app came back to the front) is
     * worse: its app takes the keyboard for shown and drops every new request. Taking the
     * window's focus for a frame makes Android tell the app it's hidden, and then the click
     * works. [Dictation] calls this the moment the words land, a few frames before its state
     * changes.
     */
    fun showKeyboard(field: AccessibilityNodeInfo? = null) {
        val h = keyboardHeld ?: return
        keyboardHeld = null
        val node = (field ?: focusedField())?.takeIf(::canTakeKeyboard)
        if (node == null) {
            Log.d(TAG, "keyboard: no field on screen to bring it back to")
            softKeyboardController.setShowMode(SHOW_MODE_AUTO)
            // A bubble waiting to fly back into the keyboard's key goes home instead.
            overlay?.noKeyboard()
            return
        }
        val show = {
            if (!keyboardHidden) {
                softKeyboardController.setShowMode(SHOW_MODE_AUTO)
                keyboardAskedAt = SystemClock.uptimeMillis()
                // Looked at again once the wait is over: Back may have closed it meanwhile.
                main.removeCallbacks(keyboardWaitOver)
                main.postDelayed(keyboardWaitOver, KEYBOARD_WAIT_MS + BLIP_TIMEOUT_MS)
                askForKeyboard(node)
                // Asked again once if no keyboard comes: that's how long it may take.
                overlay?.keyboardAsked(retryInMs = KEYBOARD_WAIT_MS + BLIP_TIMEOUT_MS)
                watchKeyboard(node)
            }
        }
        val askedWhileHidden = !h.wasUp || tapped != null || node.windowId != h.window
        if (askedWhileHidden) blipFocus(node, show) else show()
    }

    /**
     * No keyboard [KEYBOARD_WAIT_MS] after the click (none came, or one came and went): takes
     * focus for a frame, once, and clicks again.
     */
    private fun watchKeyboard(node: AccessibilityNodeInfo) {
        val asked = SystemClock.uptimeMillis()
        main.postDelayed({
            if (keyboardHidden || keyboardShown() || !canTakeKeyboard(node)) return@postDelayed
            // A keyboard that hands off said hello since: it's on its way, slowly; taking focus
            // now would restart it.
            if (Handoff.helloAt >= asked) return@postDelayed
            Log.d(TAG, "keyboard didn't come back from a click: taking focus for a frame")
            blipFocus(node) {
                if (!keyboardHidden) {
                    askForKeyboard(node)
                    overlay?.keyboardAsked()
                }
            }
        }, KEYBOARD_WAIT_MS)
    }

    /**
     * A click on [node]: its app asks for the keyboard. A web page (Chrome, a WebView) ignores a
     * click on the field it has focused, so its field loses focus and takes it again first.
     */
    private fun askForKeyboard(node: AccessibilityNodeInfo) {
        val web = node.extras.containsKey(CHROME_ROLE)
        if (web) node.performAction(AccessibilityNodeInfo.ACTION_CLEAR_FOCUS)
        if (web || !node.isFocused) node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun canTakeKeyboard(node: AccessibilityNodeInfo) =
        node.refresh() && node.isEditable && !node.isPassword && node.isVisibleToUser

    private fun keyboardShown() = windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }

    /**
     * Takes input focus from [node]'s window for a frame, then runs [then] once the window has
     * it back: before that, its app can't ask for the keyboard.
     */
    private fun blipFocus(node: AccessibilityNodeInfo, after: () -> Unit) {
        restoring = node
        val then = {
            if (restoring === node) restoring = null
            after()
        }
        val wm = getSystemService(WindowManager::class.java)
        val view = View(this)
        var removed = false
        val start = SystemClock.uptimeMillis()
        val back = object : Runnable {
            override fun run() {
                val focused = windows.any { it.id == node.windowId && it.isFocused }
                // A web page reconnects to the keyboard a few frames after its window has focus.
                if (focused) main.postDelayed(then, if (node.extras.containsKey(CHROME_ROLE)) WEB_SETTLE_MS else 0)
                else if (SystemClock.uptimeMillis() - start > BLIP_TIMEOUT_MS) then()
                else main.postDelayed(this, 16)
            }
        }
        val end = Runnable {
            if (removed) return@Runnable
            removed = true
            runCatching { wm.removeView(view) }
            main.post(back)
        }
        view.viewTreeObserver.addOnWindowFocusChangeListener { if (it) main.post(end) }
        runCatching {
            wm.addView(view, WindowManager.LayoutParams(1, 1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, PixelFormat.TRANSPARENT))
        }.onFailure { removed = true; then(); return }
        main.postDelayed(end, BLIP_TIMEOUT_MS)
    }

    // ---- insertion ----

    /** The field a dictation would go into now, with its app; never a password field. */
    fun captureTarget(): Target? {
        val node = focusedField() ?: return null
        return targetOf(node, node.packageName?.toString())
    }

    private fun targetOf(node: AccessibilityNodeInfo, packageName: String?) = Target(node, packageName, node.windowId,
        node.viewIdResourceName, Rect().also(node::getBoundsInScreen), node.className?.toString(),
        node.hintText?.toString(), configurations)

    /**
     * How many times the configuration changed (the screen turned, dark theme, …) since the
     * service started: each may recreate the app under the bubble in a new window.
     */
    private var configurations = 0

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        configurations++
    }

    /**
     * Puts [text] into [target] as a keyboard would: through the field's input connection, at its
     * cursor, replacing any selection, so the field's text is never written back (an app may
     * report a placeholder or a label as its text). A field without the connection, as most chat
     * apps' boxes are once the keyboard hides, is focused so its app starts input again; one
     * rebuilt since the start has lost the user's cursor, so the words go at its end. With no
     * connection after [REFOCUS_MS], the field's text is rewritten instead ([rewrite]). [done]
     * gets what went where, or null when the field is gone (its window closed, or its app went
     * to the background), can't be told apart from another, or takes a password; nothing once
     * [current] turns false. A field whose app was recreated (the screen turned) is the same
     * field in its new window. A field may take the words and not show them: [landed] tells.
     */
    fun insert(target: Target, text: String, current: () -> Boolean, done: (Insertion?) -> Unit) {
        val node = current(target) ?: return done(null)
        if (node.isPassword) {
            Log.d(TAG, "insert fell back: a password field")
            return done(null)
        }
        if (rewriteOnly) return done(rewrite(node, target, text))
        connection(node, target)?.let { return done(type(it, node, text, atEnd = false)) }
        val rebuilt = node !== target.node
        val start = SystemClock.uptimeMillis()
        // The app asks for the keyboard as its field gets focus. Refused while Burble holds the
        // keyboard down, the app takes it as asked and ignores [showKeyboard]'s request for it
        // after the words; so the keyboard is let go first, as it comes back anyway.
        if (keyboardHidden) softKeyboardController.setShowMode(SHOW_MODE_AUTO)
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        main.post(object : Runnable {
            override fun run() {
                if (!current()) return
                val ic = connection(node, target)
                val waited = SystemClock.uptimeMillis() - start
                when {
                    ic != null -> {
                        Log.d(TAG, "insert: the field's input connection came back $waited ms after focusing it (rebuilt: $rebuilt)")
                        done(type(ic, node, text, atEnd = rebuilt))
                    }
                    waited > REFOCUS_MS -> {
                        Log.d(TAG, "insert: no input connection $waited ms after focusing the field; rewriting its text")
                        // Found again: the text may have changed, or the field gone, while it waited.
                        val now = current(target)
                        done(if (now == null || now.isPassword) null else rewrite(now, target, text))
                    }
                    else -> main.postDelayed(this, 16)
                }
            }
        })
    }

    /**
     * The input connection Android gives this service, while it's [node]'s: [node] has the
     * screen's input focus, in the focused window, not merely its own window's (a dialog over it
     * would have the connection).
     */
    private fun connection(node: AccessibilityNodeInfo, target: Target): InputMethod.AccessibilityInputConnection? {
        val im = inputMethod ?: return null
        val ic = im.currentInputConnection ?: return null
        if (im.currentInputEditorInfo?.packageName != target.packageName) return null
        if (!node.refresh() || !node.isFocused) return null
        return ic.takeIf { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) == node }
    }

    /** Types [text] at the cursor, or at the end of the text when [atEnd], as a keyboard does. */
    private fun type(ic: InputMethod.AccessibilityInputConnection, node: AccessibilityNodeInfo, text: String,
                     atEnd: Boolean): Insertion {
        // Read only to tell afterwards whether the words landed; never written back.
        val held = existingText(node.text?.toString(), node.isShowingHintText, node.selectable())
        // The end of the text as the field reports it, a placeholder counting as none.
        if (atEnd) ic.setSelection(held.length, held.length)
        // The character before the cursor, or before the selection the words replace.
        val around = ic.getSurroundingText(1, 0, 0)
        val before = around?.let { it.text.subSequence(0, it.selectionStart.coerceIn(0, it.text.length)) }
        val spaced = spaced(before?.toString().orEmpty(), text)
        ic.commitText(spaced, 1, null)
        Log.d(TAG, "insert: typed through the input connection${if (atEnd) " at the end" else ""}; cursor at " +
            "${around?.let { if (it.offset < 0) "?" else (it.offset + it.selectionStart).toString() } ?: "?"} of ${held.length}")
        return Insertion(node, held, spaced.trim())
    }

    /**
     * Writes the field's text back with [text] at its cursor, replacing any selection, or at its
     * end when it no longer has focus: for a field whose app gives no input connection. Returns
     * what went where, or null when the field refuses the text.
     */
    private fun rewrite(node: AccessibilityNodeInfo, target: Target, text: String): Insertion? {
        val focused = node.isFocused
        val existing = existingText(node.text?.toString(), node.isShowingHintText, node.selectable())
        // What the field says about itself, never its text: why a hint was or wasn't taken for text.
        Log.d(TAG, "rewrite ${node.className}: text ${node.text?.length ?: -1} chars, hint " +
            "${node.hintText?.length ?: -1} chars, showing hint ${node.isShowingHintText}, text is hint " +
            "${node.text?.toString() == node.hintText?.toString()}, kept ${existing.length} chars, " +
            "focused $focused, selection ${node.textSelectionStart}..${node.textSelectionEnd}")
        var start = node.textSelectionStart
        var end = node.textSelectionEnd
        if (!focused || start !in 0..existing.length || end !in start..existing.length) {
            start = existing.length
            end = existing.length
        }
        val before = existing.substring(0, start)
        val spaced = spaced(before, text)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                before + spaced + existing.substring(end))
        }
        // Some apps drop the field's focus when the keyboard hides; some fields only take text
        // with it. Focus also leaves the cursor where the words went.
        if (!focused) node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            Log.d(TAG, "insert fell back: ${node.className} in ${target.packageName} refused the text")
            return null
        }
        // Park the cursor after the inserted text when the field reports selections.
        val at = start + spaced.length
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, at)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, at)
        })
        return Insertion(node, existing, spaced.trim())
    }

    /** What [insert] did: the [field], the text it held [before], and the [words] as they went in. */
    class Insertion(val field: AccessibilityNodeInfo, val before: String, val words: String)

    /**
     * Replaces [insertion]'s [Insertion.words] in-place with [newText] if the field is still live
     * and still contains [Insertion.words]. Returns an updated [Insertion], or null if the field
     * changed or refused the edit.
     */
    fun replaceInsertion(insertion: Insertion, newText: String): Insertion? {
        val node = insertion.field
        if (!node.refresh() || node.isPassword) return null
        val currentText = existingText(node.text?.toString(), node.isShowingHintText, node.selectable())
        val idx = currentText.lastIndexOf(insertion.words)
        if (idx < 0) return null
        val updated = currentText.substring(0, idx) + newText + currentText.substring(idx + insertion.words.length)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated)
        }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return null
        val at = idx + newText.length
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, at)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, at)
        })
        return Insertion(node, currentText.substring(0, idx), newText)
    }

    /**
     * Whether [insertion]'s words are in its field now, read back from it. A field can take the
     * action and keep its old text, and a Compose field shows new text a frame or more after it.
     * A field that's gone counts as landed: the app moved on with it, so nothing tells.
     */
    fun landed(insertion: Insertion): Boolean {
        val node = insertion.field
        if (!node.refresh()) return true
        return landed(insertion.before, existingText(node.text?.toString(), node.isShowingHintText, node.selectable()),
            insertion.words)
    }

    /** Whether the field holds text: an EditText offers to select it or move through it only then. */
    private fun AccessibilityNodeInfo.selectable() = className?.toString() != EDIT_TEXT ||
        actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_SELECTION } || movementGranularities != 0

    /**
     * [target]'s field as it is now. Apps that redraw their input bar when the keyboard hides
     * (chat apps in Compose do) replace the node a dictation started with, so a stale one is
     * looked for again in the same window of the same app: the one field with the same id, else
     * the one field at the same left and right edges at or below where it was (the bar moves down
     * as the keyboard goes). Two candidates, or none, and the text waits for the user instead: it
     * never goes into a field that merely has focus now. An app recreated by a configuration
     * change (most apps when the screen turns) has its field in a new window: see [recreated].
     */
    private fun current(target: Target): AccessibilityNodeInfo? {
        // Only into a window on screen now: a field in an app the user left gets nothing, now or
        // later; the words go to the clipboard. On screen, not only the active window: an app's
        // popup or a split screen leaves its field in view.
        val root = windows.firstOrNull { it.id == target.windowId }?.root
        if (root == null || root.packageName?.toString() != target.packageName) {
            if (configurations != target.configurations) return recreated(target)
            Log.d(TAG, "insert fell back: ${target.packageName}'s window is no longer on screen")
            return null
        }
        val node = target.node
        if (node.refresh() && node.isEditable && node.windowId == target.windowId) return node
        val fields = fieldsIn(root)
        val found = findAgain(target.viewId, target.bounds, fields.map { it.viewIdResourceName to Rect().also(it::getBoundsInScreen) })
            ?.let(fields::get)
        Log.d(TAG, if (found == null) "insert fell back: the start field is gone or ambiguous (${fields.size} fields in ${target.packageName})"
            else "the start field was redrawn; found it again")
        return found
    }

    /**
     * [target]'s field after its window closed while the configuration changed: the app was
     * recreated, so the field is looked for in the same app's windows on screen now, by
     * [findRecreated]. Another app never gets the words, nor a field that doesn't clearly match.
     */
    private fun recreated(target: Target): AccessibilityNodeInfo? {
        val fields = windows.mapNotNull { it.root }.filter { it.packageName?.toString() == target.packageName }
            .flatMap(::fieldsIn)
        val found = findRecreated(target.seen(), fields.map { it.seen() })?.let(fields::get)
        Log.d(TAG, if (found == null) "insert fell back: ${target.packageName} was recreated; its field is gone or ambiguous (${fields.size} fields)"
            else "${target.packageName} was recreated; found its field again")
        return found
    }

    private fun fieldsIn(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val fields = mutableListOf<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (n.isEditable && !n.isPassword) fields += n
            if (depth < 64) for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(root, 0)
        return fields
    }

    private fun AccessibilityNodeInfo.seen() =
        Seen(viewIdResourceName, className?.toString(), hintText?.toString(), isFocused)

    /** A text field and the app it belongs to, with what finds it again once redrawn or recreated. */
    class Target(
        val node: AccessibilityNodeInfo,
        val packageName: String?,
        val windowId: Int,
        val viewId: String?,
        val bounds: Rect,
        val className: String?,
        val hint: String?,
        /** The service's count of configuration changes when the field was taken. */
        val configurations: Int,
    ) {
        internal fun seen() = Seen(viewId, className, hint, focused = true)
    }

    /** What tells a field apart in a recreated window, where its node and bounds are new. */
    internal data class Seen(val viewId: String?, val className: String?, val hint: String?, val focused: Boolean)

    companion object {
        /**
         * The text a field really holds. An empty field reports its hint as its text, flagged as
         * showing it. WhatsApp's message box draws its own hint and reports it as plain text, with
         * no hint and no flag; but an EditText offers to set its selection or move through its
         * text only when it holds some, so text that isn't [selectable] isn't there. Without
         * that, a dictation landed as "Message hello".
         */
        /** [text] with a space before it when it starts a word right after one ([before]). */
        internal fun spaced(before: String, text: String): String =
            if (before.isNotEmpty() && !before.last().isWhitespace() && text.firstOrNull()?.isLetterOrDigit() == true) " $text" else text

        internal fun existingText(text: String?, showingHint: Boolean, selectable: Boolean): String =
            if (showingHint || !selectable || text.isNullOrEmpty()) "" else text

        /**
         * Whether [now], a field's text after an insertion, holds [words] more often than
         * [before] did: the same words already in the field don't count. Runs of whitespace
         * count as one space, since a field may fold them.
         */
        internal fun landed(before: String, now: String, words: String): Boolean {
            val w = fold(words)
            if (w.isEmpty()) return true
            return count(fold(now), w) > count(fold(before), w)
        }

        private fun fold(s: String) = s.replace(Regex("\\s+"), " ").trim()

        private fun count(text: String, words: String): Int {
            var n = 0
            var at = text.indexOf(words)
            while (at >= 0) {
                n++
                at = text.indexOf(words, at + words.length)
            }
            return n
        }

        private const val EDIT_TEXT = "android.widget.EditText"
        /** How long a field focused again has to hand over its input connection (60 to 130 ms on an emulator). */
        private const val REFOCUS_MS = 600L
        /** Debug builds only: always rewrite the field's text, to compare with typing. */
        @Volatile internal var rewriteOnly = false

        /**
         * Which of [fields] (each its view id and bounds) is the start field, by its [viewId] or
         * else its [bounds]; null unless exactly one matches.
         */
        internal fun findAgain(viewId: String?, bounds: Rect, fields: List<Pair<String?, Rect>>): Int? {
            if (viewId != null) {
                val same = fields.indices.filter { fields[it].first == viewId }
                if (same.isNotEmpty()) return same.singleOrNull()
            }
            val below = fields.indices.filter {
                val b = fields[it].second
                b.left == bounds.left && b.right == bounds.right && b.top >= bounds.top
            }
            return below.singleOrNull()
        }

        /**
         * Which of [fields] is [start] in its app's recreated window: the one with its view id;
         * with no id, the one of its class with its hint, else the focused one of those. Null
         * unless exactly one matches, and when its id is gone: another screen, not the same one.
         */
        internal fun findRecreated(start: Seen, fields: List<Seen>): Int? {
            if (start.viewId != null) return fields.indices.singleOrNull { fields[it].viewId == start.viewId }
            val alike = fields.indices.filter {
                fields[it].viewId == null && fields[it].className == start.className && fields[it].hint == start.hint
            }
            return alike.singleOrNull() ?: alike.singleOrNull { fields[it].focused }
        }

        private const val AWAY_MS = 400L
        private const val TAG = "Insert"
        /** How long after a finger goes down its tap may still move focus. */
        private const val TAP_MS = 1500L
        /** How many nodes the search for a field inside a focused container visits at most. */
        private const val FIELD_SEARCH_NODES = 200
        /** Set on every node of a page in Chrome or a WebView. */
        private const val CHROME_ROLE = "AccessibilityNodeInfo.chromeRole"
        /** A keyboard asked for has its window within about 350 ms on an emulator. */
        private const val KEYBOARD_WAIT_MS = 700L
        /** Long enough for a window to get focus, or get it back. */
        private const val BLIP_TIMEOUT_MS = 400L
        private const val WEB_SETTLE_MS = 100L
        /** A keyboard's window missing this long has gone, not just blinked out as it showed. */
        private const val KEYBOARD_GONE_MS = 200L
        /** How long after it comes up the keyboard's window may still blink out. */
        private const val KEYBOARD_SETTLE_MS = 600L
        private val _connected = MutableStateFlow(false)
        /** True while Android has this service bound, which every background trigger needs. */
        val connected: StateFlow<Boolean> = _connected.asStateFlow()

        /** The connected service; null when the user hasn't turned it on. */
        @Volatile var instance: InsertionService? = null
            private set
    }
}
