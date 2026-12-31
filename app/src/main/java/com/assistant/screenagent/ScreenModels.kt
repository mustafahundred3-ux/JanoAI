package com.assistant.screenagent

import android.graphics.Rect

data class UiElement(
    val id: Int,
    val className: String,
    val text: String,
    val contentDesc: String,
    val viewId: String,
    val bounds: Rect,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val checked: Boolean,
    val focused: Boolean,
    val password: Boolean,
    val packageName: String
) {
    val centerX: Int get() = bounds.centerX()
    val centerY: Int get() = bounds.centerY()

    fun displayLabel(): String {
        val raw = text.ifBlank { contentDesc }.ifBlank { viewId.substringAfterLast('/') }
        return raw.replace('\n', ' ').trim().take(80)
    }
}

data class ScreenSnapshot(
    val packageName: String,
    val width: Int,
    val height: Int,
    val elements: List<UiElement>,
    val readableText: String,
    val screenshotBase64: String? = null
)

data class AgentAction(
    val action: String,
    val id: Int? = null,
    val x: Int? = null,
    val y: Int? = null,
    val x2: Int? = null,
    val y2: Int? = null,
    val text: String? = null,
    val direction: String? = null,
    val app: String? = null,
    val url: String? = null,
    val language: String? = null,
    val submit: Boolean = false,
    val autoScroll: Boolean = false,
    val reason: String = ""
)

data class TtsAvailability(
    val ready: Boolean,
    val urduAvailable: Boolean,
    val englishAvailable: Boolean,
    val statusMessage: String
)
