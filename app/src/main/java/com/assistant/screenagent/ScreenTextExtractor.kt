package com.assistant.screenagent

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject

object ScreenTextExtractor {

    private const val MAX_ELEMENTS = 140
    private const val MAX_TEXT_CHARS = 180
    private const val MAX_READABLE_CHARS = 24000

    private val IGNORED_PACKAGES = setOf(
        "com.android.systemui",
        "android"
    )

    /**
     * Collects indexed interactive & textual UI elements for Gemini agent reasoning,
     * plus clean reading-order text suitable for TTS aloud reading (books, articles, web pages).
     */
    fun captureSnapshot(
        roots: List<AccessibilityNodeInfo>,
        ownPackage: String,
        screenWidth: Int,
        screenHeight: Int,
        screenshotBase64: String? = null
    ): ScreenSnapshot {
        val elements = mutableListOf<UiElement>()
        val readableLines = mutableListOf<String>()
        val seenReadable = LinkedHashSet<String>()
        var primaryPackage = ""

        val screenBounds = Rect(0, 0, screenWidth.coerceAtLeast(1), screenHeight.coerceAtLeast(1))

        for (root in roots) {
            val pkg = root.packageName?.toString().orEmpty()
            if (pkg.isNotEmpty() && pkg in IGNORED_PACKAGES) continue
            if (primaryPackage.isEmpty() && pkg.isNotEmpty()) {
                primaryPackage = pkg
            }
            // Skip own overlay window inside accessibility traversal when reading other apps
            val isOwnAppWindow = pkg == ownPackage && roots.size > 1
            if (isOwnAppWindow) continue

            traverseNode(
                node = root,
                screenBounds = screenBounds,
                elements = elements,
                readableLines = readableLines,
                seenReadable = seenReadable,
                depth = 0
            )
        }

        return ScreenSnapshot(
            packageName = primaryPackage.ifEmpty { "unknown" },
            width = screenWidth,
            height = screenHeight,
            elements = elements,
            readableText = readableLines.joinToString("\n").take(MAX_READABLE_CHARS),
            screenshotBase64 = screenshotBase64
        )
    }

    /**
     * Picks the best accessibility root nodes for the current screen, excluding Jano AI's own overlay.
     */
    fun selectActiveRoots(
        activeRoot: AccessibilityNodeInfo?,
        windows: List<AccessibilityWindowInfo>?,
        ownPackage: String,
        includeOwnAppIfOnlyWindow: Boolean = true
    ): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        if (!windows.isNullOrEmpty()) {
            val sorted = windows
                .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION || it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                .sortedByDescending { it.layer }

            for (window in sorted) {
                val root = window.root ?: continue
                val pkg = root.packageName?.toString().orEmpty()
                if (pkg == ownPackage && window.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    if (includeOwnAppIfOnlyWindow && result.isEmpty() && window.isActive) {
                        result.add(root)
                    }
                    continue
                }
                if (pkg in IGNORED_PACKAGES) continue
                if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    result.add(root)
                }
            }
        }

        if (result.isEmpty() && activeRoot != null) {
            result.add(activeRoot)
        }
        return result
    }

    private fun traverseNode(
        node: AccessibilityNodeInfo,
        screenBounds: Rect,
        elements: MutableList<UiElement>,
        readableLines: MutableList<String>,
        seenReadable: MutableSet<String>,
        depth: Int
    ) {
        if (depth > 45) return
        if (!node.isVisibleToUser) return

        val rect = Rect()
        node.getBoundsInScreen(rect)
        val onScreen = !rect.isEmpty && Rect.intersects(rect, screenBounds)

        val className = node.className?.toString().orEmpty().substringAfterLast('.')
        val isPassword = node.isPassword
        val rawText = if (isPassword) {
            "[PASSWORD]"
        } else {
            node.text?.toString()?.trim().orEmpty()
        }
        val contentDesc = node.contentDescription?.toString()?.trim().orEmpty()
        val viewId = node.viewIdResourceName?.toString().orEmpty()
        val clickable = node.isClickable
        val editable = node.isEditable
        val scrollable = node.isScrollable
        val checked = node.isChecked
        val focused = node.isFocused
        val pkg = node.packageName?.toString().orEmpty()

        val hasUsefulText = rawText.isNotEmpty() || contentDesc.isNotEmpty()
        val isInteractive = clickable || editable || scrollable

        // Add to Gemini element index
        if (onScreen && elements.size < MAX_ELEMENTS && (hasUsefulText || isInteractive)) {
            elements.add(
                UiElement(
                    id = elements.size,
                    className = className,
                    text = rawText.take(MAX_TEXT_CHARS),
                    contentDesc = contentDesc.take(MAX_TEXT_CHARS),
                    viewId = viewId.substringAfterLast('/'),
                    bounds = Rect(rect),
                    clickable = clickable,
                    editable = editable,
                    scrollable = scrollable,
                    checked = checked,
                    focused = focused,
                    password = isPassword,
                    packageName = pkg
                )
            )
        }

        // Collect clean reading text for books, articles, and websites
        if (onScreen && !isPassword) {
            val isWebOrTextContainer = className.contains("TextView", ignoreCase = true) ||
                className.contains("WebView", ignoreCase = true) ||
                className.contains("View", ignoreCase = true)

            val candidate = when {
                rawText.isNotBlank() && !isNoiseText(rawText) -> rawText
                contentDesc.isNotBlank() && node.childCount == 0 && !isNoiseText(contentDesc) -> contentDesc
                else -> ""
            }

            if (candidate.isNotBlank() && isWebOrTextContainer && !className.equals("EditText", ignoreCase = true)) {
                val normalized = normalizeForDedup(candidate)
                if (normalized.isNotEmpty() && seenReadable.add(normalized)) {
                    readableLines.add(candidate.replace(Regex("\\s+"), " ").trim())
                }
            }
        }

        val count = node.childCount
        for (i in 0 until count) {
            val child = node.getChild(i) ?: continue
            traverseNode(
                node = child,
                screenBounds = screenBounds,
                elements = elements,
                readableLines = readableLines,
                seenReadable = seenReadable,
                depth = depth + 1
            )
        }
    }

    /**
     * Converts snapshot elements into compact JSON for Gemini prompts.
     */
    fun toCompactJson(snapshot: ScreenSnapshot): String {
        val root = JSONObject()
        root.put("package", snapshot.packageName)
        root.put("screen", "${snapshot.width}x${snapshot.height}")

        val arr = JSONArray()
        for (el in snapshot.elements) {
            val obj = JSONObject()
            obj.put("id", el.id)
            obj.put("cls", el.className)
            if (el.text.isNotEmpty()) obj.put("text", el.text)
            if (el.contentDesc.isNotEmpty() && el.contentDesc != el.text) obj.put("desc", el.contentDesc)
            if (el.viewId.isNotEmpty()) obj.put("vid", el.viewId)
            obj.put("bounds", JSONArray(listOf(el.bounds.left, el.bounds.top, el.bounds.right, el.bounds.bottom)))
            val flags = StringBuilder()
            if (el.clickable) flags.append('C')
            if (el.editable) flags.append('E')
            if (el.scrollable) flags.append('S')
            if (el.checked) flags.append('K')
            if (el.focused) flags.append('F')
            if (flags.isNotEmpty()) obj.put("flags", flags.toString())
            arr.put(obj)
        }
        root.put("elements", arr)
        return root.toString()
    }

    /**
     * Normalizes text lines for deduplicating overlapping scroll content in books and websites.
     */
    fun normalizeForDedup(text: String): String {
        return text.lowercase()
            .replace(Regex("[\\p{Punct}\\u060C\\u061B\\u061F\\u06D4\\s]+"), " ")
            .trim()
    }

    private fun isNoiseText(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return true
        // Skip single symbols or pure punctuation/dividers
        if (trimmed.length == 1 && !trimmed[0].isLetterOrDigit()) return true
        if (trimmed.all { !it.isLetterOrDigit() }) return true
        // Skip obvious Jano AI overlay button labels
        if (trimmed == "⋮⋮") return true
        return false
    }
}
