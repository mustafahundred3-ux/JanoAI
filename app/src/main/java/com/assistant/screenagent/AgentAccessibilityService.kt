package com.assistant.screenagent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

class AgentAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var agentJob: Job? = null
    private var tts: ScreenReaderTts? = null
    private var overlay: FloatingOverlayManager? = null

    @Volatile
    private var autoReadActive = false

    @Volatile
    private var spokenLineHashes = HashSet<String>()

    @Volatile
    private var consecutiveEmptyScrolls = 0

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this

        tts = ScreenReaderTts(
            context = this,
            onStatus = { status ->
                overlay?.updateStatus(status)
                notifyLog(status)
            },
            onAvailabilityChanged = { availability ->
                lastTtsAvailability = availability
                notifyTtsAvailability(availability)
            }
        )

        overlay = FloatingOverlayManager(
            context = this,
            useAccessibilityOverlay = true,
            onReadClicked = {
                readCurrentScreen(autoScroll = false)
            },
            onAutoReadClicked = {
                readCurrentScreen(autoScroll = true)
            },
            onStopClicked = {
                stopAll()
            }
        )

        if (Prefs.isOverlayVisible(this)) {
            overlay?.show()
        }

        notifyServiceState(true)
        notifyLog("Accessibility Service connected. Jano AI is ready.")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Screen state is pulled on-demand during agent steps and TTS reads.
    }

    override fun onInterrupt() {
        stopAll()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        cleanup()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanup()
        super.onDestroy()
    }

    private fun cleanup() {
        stopAll()
        overlay?.hide()
        overlay = null
        tts?.shutdown()
        tts = null
        serviceScope.cancel()
        if (instance === this) {
            instance = null
        }
        notifyServiceState(false)
    }

    fun isOverlayShowing(): Boolean = overlay?.isShowing == true

    fun setOverlayVisible(visible: Boolean) {
        Prefs.setOverlayVisible(this, visible)
        if (visible) {
            overlay?.show()
        } else {
            overlay?.hide()
        }
    }

    fun getTtsAvailability(): TtsAvailability? = tts?.getAvailability() ?: lastTtsAvailability

    fun stopAll() {
        agentJob?.cancel()
        agentJob = null
        autoReadActive = false
        spokenLineHashes.clear()
        consecutiveEmptyScrolls = 0
        tts?.stop()
        overlay?.updateStatus(null)
    }

    fun stopReading() {
        autoReadActive = false
        spokenLineHashes.clear()
        consecutiveEmptyScrolls = 0
        tts?.stop()
        overlay?.updateStatus(null)
    }

    fun speakDirectText(text: String, languageMode: String = Prefs.getTtsLanguage(this)) {
        autoReadActive = false
        tts?.speak(
            text = text,
            languageMode = languageMode,
            speechRate = Prefs.getTtsRate(this),
            onComplete = {
                overlay?.updateStatus(null)
                notifyLog("Finished reading.")
            }
        )
    }

    fun readCurrentScreen(
        languageOverride: String? = null,
        autoScroll: Boolean = Prefs.isAutoScrollEnabled(this)
    ) {
        agentJob?.cancel()
        agentJob = null
        autoReadActive = autoScroll
        spokenLineHashes.clear()
        consecutiveEmptyScrolls = 0

        val lang = languageOverride ?: Prefs.getTtsLanguage(this)
        serviceScope.launch {
            readPageLoop(lang, autoScroll)
        }
    }

    private suspend fun readPageLoop(languageMode: String, autoScroll: Boolean) {
        // Give user a brief moment if launched from MainActivity button
        delay(250)

        val snapshot = captureCurrentSnapshot(includeScreenshotIfSparse = false)
        val rawText = snapshot.readableText.trim()
        if (rawText.isEmpty()) {
            val msg = "No readable text found on this screen."
            overlay?.updateStatus(msg)
            notifyLog(msg)
            autoReadActive = false
            return
        }

        val freshLines = rawText.lines().filter { line ->
            val key = ScreenTextExtractor.normalizeForDedup(line)
            key.isNotEmpty() && spokenLineHashes.add(key)
        }

        if (freshLines.isEmpty()) {
            if (!autoScroll || !autoReadActive) {
                overlay?.updateStatus(null)
                return
            }
            consecutiveEmptyScrolls += 1
            if (consecutiveEmptyScrolls >= 2) {
                autoReadActive = false
                overlay?.updateStatus(null)
                notifyLog("Reached the end of the page.")
                return
            }
            val scrolled = performScrollForwardOrSwipe()
            if (scrolled) {
                delay(900)
                readPageLoop(languageMode, true)
            } else {
                autoReadActive = false
                overlay?.updateStatus(null)
                notifyLog("Reached the end of the page.")
            }
            return
        }

        consecutiveEmptyScrolls = 0
        val toSpeak = freshLines.joinToString("\n")
        val modeLabel = if (autoScroll) "book/auto" else "screen"
        notifyLog("Reading $modeLabel (${toSpeak.length} chars, lang=$languageMode)...")

        tts?.speak(
            text = toSpeak,
            languageMode = languageMode,
            speechRate = Prefs.getTtsRate(this),
            onComplete = {
                if (autoScroll && autoReadActive) {
                    serviceScope.launch {
                        overlay?.updateStatus("Scrolling to next page...")
                        val scrolled = performScrollForwardOrSwipe()
                        if (scrolled && autoReadActive) {
                            delay(950)
                            readPageLoop(languageMode, true)
                        } else {
                            autoReadActive = false
                            overlay?.updateStatus(null)
                            notifyLog("Finished reading.")
                        }
                    }
                } else {
                    autoReadActive = false
                    overlay?.updateStatus(null)
                    notifyLog("Finished reading screen.")
                }
            }
        )
    }

    fun startAgentTask(goal: String) {
        val cleanGoal = goal.trim()
        if (cleanGoal.isEmpty()) {
            notifyLog("Please enter or speak a command first.")
            return
        }
        val apiKey = Prefs.getApiKey(this)
        if (apiKey.isEmpty()) {
            notifyLog("Please save your Gemini API Key first.")
            return
        }
        val model = Prefs.getModel(this)

        stopAll()
        if (Prefs.isOverlayVisible(this)) {
            overlay?.show()
        }

        notifyLog("Starting agent ($model): \"$cleanGoal\"")
        overlay?.updateStatus("Thinking...")

        agentJob = serviceScope.launch {
            val history = mutableListOf<String>()
            val maxSteps = 15

            // Give MainActivity a moment to move aside if needed, or read screen immediately
            delay(300)

            for (step in 1..maxSteps) {
                val snapshot = captureCurrentSnapshot(includeScreenshotIfSparse = true)
                overlay?.updateStatus("Step $step/$maxSteps: Planning...")

                val result = GeminiClient.decideNextAction(
                    apiKey = apiKey,
                    model = model,
                    goal = cleanGoal,
                    snapshot = snapshot,
                    history = history
                )

                val action = result.getOrElse { err ->
                    val msg = "Agent error: ${err.message}"
                    notifyLog(msg)
                    overlay?.updateStatus(err.message?.take(80))
                    return@launch
                }

                val summary = "${action.action}(${action.reason})"
                notifyLog("Step $step: $summary")
                overlay?.updateStatus("Step $step: ${action.reason}")

                when (action.action) {
                    "done" -> {
                        notifyLog("Completed: ${action.reason}")
                        overlay?.updateStatus("Done: ${action.reason}")
                        delay(2500)
                        overlay?.updateStatus(null)
                        return@launch
                    }
                    "read_screen" -> {
                        val lang = action.language?.takeIf { it in setOf("auto", "ur", "en") }
                        readCurrentScreen(languageOverride = lang, autoScroll = action.autoScroll)
                        return@launch
                    }
                    else -> {
                        val ok = executeAction(action, snapshot)
                        history.add("$summary -> ${if (ok) "ok" else "failed"}")
                        if (!ok) {
                            notifyLog("Step $step action could not be completed.")
                        }
                        delay(if (action.action == "open_app" || action.action == "open_url") 1800 else 1200)
                    }
                }
            }

            notifyLog("Stopped after $maxSteps steps.")
            overlay?.updateStatus("Max steps reached.")
        }
    }

    private suspend fun captureCurrentSnapshot(includeScreenshotIfSparse: Boolean): ScreenSnapshot {
        val metrics = resources.displayMetrics
        val roots = ScreenTextExtractor.selectActiveRoots(
            activeRoot = rootInActiveWindow,
            windows = windows,
            ownPackage = packageName,
            includeOwnAppIfOnlyWindow = true
        )

        val initialSnapshot = ScreenTextExtractor.captureSnapshot(
            roots = roots,
            ownPackage = packageName,
            screenWidth = metrics.widthPixels,
            screenHeight = metrics.heightPixels
        )

        val needsScreenshot = includeScreenshotIfSparse &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            initialSnapshot.elements.size < 8

        if (!needsScreenshot) return initialSnapshot

        val screenshot = captureScreenshotBase64()
        return initialSnapshot.copy(screenshotBase64 = screenshot)
    }

    private suspend fun captureScreenshotBase64(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return suspendCancellableCoroutine { cont ->
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            serviceScope.launch(Dispatchers.Default) {
                                val encoded = try {
                                    val buffer = screenshot.hardwareBuffer
                                    val wrapped = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                                    val soft = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                                    buffer.close()
                                    if (soft != null) {
                                        val maxDim = 960
                                        val scale = minOf(
                                            1f,
                                            maxDim.toFloat() / maxOf(soft.width, soft.height).coerceAtLeast(1)
                                        )
                                        val scaled = if (scale < 1f) {
                                            Bitmap.createScaledBitmap(
                                                soft,
                                                (soft.width * scale).toInt().coerceAtLeast(1),
                                                (soft.height * scale).toInt().coerceAtLeast(1),
                                                true
                                            )
                                        } else {
                                            soft
                                        }
                                        val out = ByteArrayOutputStream()
                                        scaled.compress(Bitmap.CompressFormat.JPEG, 65, out)
                                        if (scaled !== soft) scaled.recycle()
                                        soft.recycle()
                                        Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                                    } else {
                                        null
                                    }
                                } catch (_: Exception) {
                                    null
                                }
                                if (cont.isActive) cont.resume(encoded)
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                )
            } catch (_: Exception) {
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    private suspend fun executeAction(action: AgentAction, snapshot: ScreenSnapshot): Boolean {
        return when (action.action) {
            "tap", "click" -> {
                val target = action.id?.let { id -> snapshot.elements.firstOrNull { it.id == id } }
                if (target != null) {
                    val nodeClicked = clickNodeByBounds(target.bounds, longClick = false)
                    nodeClicked || dispatchTap(target.centerX.toFloat(), target.centerY.toFloat(), 90)
                } else if (action.x != null && action.y != null) {
                    dispatchTap(action.x.toFloat(), action.y.toFloat(), 90)
                } else {
                    false
                }
            }
            "long_press" -> {
                val target = action.id?.let { id -> snapshot.elements.firstOrNull { it.id == id } }
                if (target != null) {
                    val nodeLongClicked = clickNodeByBounds(target.bounds, longClick = true)
                    nodeLongClicked || dispatchTap(target.centerX.toFloat(), target.centerY.toFloat(), 650)
                } else if (action.x != null && action.y != null) {
                    dispatchTap(action.x.toFloat(), action.y.toFloat(), 650)
                } else {
                    false
                }
            }
            "type", "input" -> {
                val textToType = action.text.orEmpty()
                if (textToType.isEmpty()) return false
                val target = action.id?.let { id -> snapshot.elements.firstOrNull { it.id == id } }
                typeIntoNode(target, textToType, action.submit)
            }
            "swipe", "scroll" -> {
                if (action.x != null && action.y != null && action.x2 != null && action.y2 != null) {
                    dispatchSwipe(
                        action.x.toFloat(),
                        action.y.toFloat(),
                        action.x2.toFloat(),
                        action.y2.toFloat(),
                        380
                    )
                } else {
                    performDirectionalSwipe(action.direction ?: "down")
                }
            }
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            "open_app" -> openAppByName(action.app.orEmpty())
            "open_url" -> openUrl(action.url.orEmpty())
            "wait" -> {
                delay(1500)
                true
            }
            else -> false
        }
    }

    private fun clickNodeByBounds(targetBounds: Rect, longClick: Boolean): Boolean {
        val node = findNodeMatchingBounds(targetBounds) ?: return false
        var cursor: AccessibilityNodeInfo? = node
        val expectedAction = if (longClick) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
        repeat(6) {
            if (cursor == null) return false
            val isTarget = if (longClick) cursor!!.isLongClickable else cursor!!.isClickable
            if (isTarget) {
                if (cursor!!.performAction(expectedAction)) return true
            }
            cursor = cursor!!.parent
        }
        return false
    }

    private suspend fun typeIntoNode(
        target: UiElement?,
        text: String,
        submit: Boolean
    ): Boolean {
        var node: AccessibilityNodeInfo? = null
        if (target != null) {
            node = findNodeMatchingBounds(target.bounds)
        }
        if (node == null) {
            node = findEditableNode(rootInActiveWindow)
        }
        if (node == null && target != null) {
            dispatchTap(target.centerX.toFloat(), target.centerY.toFloat(), 90)
            delay(450)
            node = findEditableNode(rootInActiveWindow)
        }
        if (node == null) return false

        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        delay(200)

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        var typed = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!typed) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("jano_ai", text))
            typed = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }

        if (typed && submit) {
            delay(250)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val imeDone = node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                if (!imeDone) {
                    clickSubmitButtonFallback()
                }
            } else {
                clickSubmitButtonFallback()
            }
        }
        return typed
    }

    private fun clickSubmitButtonFallback(): Boolean {
        val root = rootInActiveWindow ?: return false
        val labels = listOf("search", "send", "go", "submit", "enter", "تلاش", "بھیجیں")
        val target = findFirstNode(root) { node ->
            if (!node.isClickable) return@findFirstNode false
            val text = node.text?.toString().orEmpty().lowercase()
            val desc = node.contentDescription?.toString().orEmpty().lowercase()
            val vid = node.viewIdResourceName?.toString().orEmpty().lowercase()
            labels.any { lbl -> text == lbl || desc.contains(lbl) || vid.contains(lbl) }
        }
        return target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    private fun findNodeMatchingBounds(bounds: Rect): AccessibilityNodeInfo? {
        val roots = ScreenTextExtractor.selectActiveRoots(
            activeRoot = rootInActiveWindow,
            windows = windows,
            ownPackage = packageName,
            includeOwnAppIfOnlyWindow = true
        )
        val rect = Rect()
        for (root in roots) {
            val found = findFirstNode(root) { node ->
                node.isVisibleToUser && run {
                    node.getBoundsInScreen(rect)
                    rect == bounds
                }
            }
            if (found != null) return found
        }
        return null
    }

    private fun findEditableNode(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (root == null) return null
        return findFirstNode(root) { it.isVisibleToUser && it.isEditable && it.isFocused }
            ?: findFirstNode(root) { it.isVisibleToUser && it.isEditable }
    }

    private fun findFirstNode(
        root: AccessibilityNodeInfo,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        if (predicate(root)) return root
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val match = findFirstNode(child, predicate)
            if (match != null) return match
        }
        return null
    }

    private suspend fun performScrollForwardOrSwipe(): Boolean {
        val roots = ScreenTextExtractor.selectActiveRoots(
            activeRoot = rootInActiveWindow,
            windows = windows,
            ownPackage = packageName,
            includeOwnAppIfOnlyWindow = false
        )
        for (root in roots) {
            val scrollable = findFirstNode(root) { node ->
                node.isVisibleToUser && node.isScrollable &&
                    node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }
            }
            if (scrollable != null && scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
                return true
            }
        }
        return performDirectionalSwipe("down")
    }

    private suspend fun performDirectionalSwipe(direction: String): Boolean {
        val metrics = resources.displayMetrics
        val w = metrics.widthPixels.toFloat()
        val h = metrics.heightPixels.toFloat()
        val cx = w * 0.5f
        val cy = h * 0.5f

        return when (direction.lowercase()) {
            // "down" means scroll content down (finger drags upward)
            "down" -> dispatchSwipe(cx, h * 0.78f, cx, h * 0.24f, 420)
            // "up" means scroll content up (finger drags downward)
            "up" -> dispatchSwipe(cx, h * 0.28f, cx, h * 0.78f, 420)
            // "right" means reveal content to the right (finger drags left)
            "right" -> dispatchSwipe(w * 0.85f, cy, w * 0.15f, cy, 360)
            // "left" means reveal content to the left (finger drags right)
            "left" -> dispatchSwipe(w * 0.15f, cy, w * 0.85f, cy, 360)
            else -> dispatchSwipe(cx, h * 0.78f, cx, h * 0.24f, 420)
        }
    }

    private suspend fun dispatchTap(x: Float, y: Float, durationMs: Long): Boolean {
        val clampedX = x.coerceIn(1f, (resources.displayMetrics.widthPixels - 1).toFloat())
        val clampedY = y.coerceIn(1f, (resources.displayMetrics.heightPixels - 1).toFloat())
        val path = Path().apply { moveTo(clampedX, clampedY) }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        return dispatchGestureAwait(GestureDescription.Builder().addStroke(stroke).build())
    }

    private suspend fun dispatchSwipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long
    ): Boolean {
        val w = (resources.displayMetrics.widthPixels - 1).toFloat()
        val h = (resources.displayMetrics.heightPixels - 1).toFloat()
        val path = Path().apply {
            moveTo(x1.coerceIn(1f, w), y1.coerceIn(1f, h))
            lineTo(x2.coerceIn(1f, w), y2.coerceIn(1f, h))
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        return dispatchGestureAwait(GestureDescription.Builder().addStroke(stroke).build())
    }

    private suspend fun dispatchGestureAwait(gesture: GestureDescription): Boolean {
        return suspendCancellableCoroutine { cont ->
            val started = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
            if (!started && cont.isActive) {
                cont.resume(false)
            }
        }
    }

    private suspend fun openAppByName(nameOrPackage: String): Boolean = withContext(Dispatchers.Main) {
        val target = nameOrPackage.trim()
        if (target.isEmpty()) return@withContext false

        val pm = packageManager
        // 1. Direct package name match
        pm.getLaunchIntentForPackage(target)?.let { intent ->
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            return@withContext true
        }

        // 2. Match installed launcher activities by label
        val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val apps = pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
        val lower = target.lowercase()

        val exactMatch = apps.firstOrNull {
            it.loadLabel(pm).toString().trim().equals(target, ignoreCase = true)
        }
        val partialMatch = exactMatch ?: apps.firstOrNull {
            val label = it.loadLabel(pm).toString().lowercase()
            val pkg = it.activityInfo.packageName.lowercase()
            label.contains(lower) || pkg.contains(lower)
        }

        if (partialMatch != null) {
            val launch = pm.getLaunchIntentForPackage(partialMatch.activityInfo.packageName)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launch)
                return@withContext true
            }
        }
        false
    }

    private fun openUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        val normalized = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "https://$trimmed"
        }
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(normalized)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        @Volatile
        var instance: AgentAccessibilityService? = null
            private set

        @Volatile
        var lastTtsAvailability: TtsAvailability? = null
            private set

        var onLogListener: ((String) -> Unit)? = null
        var onServiceStateListener: ((Boolean) -> Unit)? = null
        var onTtsAvailabilityListener: ((TtsAvailability) -> Unit)? = null

        private fun notifyLog(msg: String) {
            onLogListener?.invoke(msg)
        }

        private fun notifyServiceState(connected: Boolean) {
            onServiceStateListener?.invoke(connected)
        }

        private fun notifyTtsAvailability(availability: TtsAvailability) {
            onTtsAvailabilityListener?.invoke(availability)
        }
    }
}
