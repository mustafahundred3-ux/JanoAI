package com.assistant.screenagent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

object GeminiClient {

    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 45_000

    private val SYSTEM_PROMPT = """
        You are Jano AI, an Android screen automation assistant.
        You receive the user's goal, the current screen's compact UI element list (with numeric `id`, `cls`, `text`, `desc`, `vid`, `bounds` [left,top,right,bottom], and `flags`: C=clickable, E=editable, S=scrollable, K=checked, F=focused), an optional screenshot image, and the history of previous steps.

        Decide the SINGLE best next action to accomplish the user's goal.
        Respond ONLY with a valid JSON object matching one of these actions:

        - {"action": "tap", "id": 5, "reason": "Tap Search button"}
        - {"action": "tap", "x": 540, "y": 1200, "reason": "Tap coordinate"}
        - {"action": "long_press", "id": 5, "reason": "Long press item"}
        - {"action": "type", "id": 3, "text": "Surah Rahman", "submit": true, "reason": "Type query and submit"}
        - {"action": "swipe", "direction": "up|down|left|right", "reason": "Scroll down to see more"}
        - {"action": "swipe", "x": 540, "y": 1600, "x2": 540, "y2": 500, "reason": "Custom swipe"}
        - {"action": "back", "reason": "Go back"}
        - {"action": "home", "reason": "Go to home screen"}
        - {"action": "recents", "reason": "Open recent apps"}
        - {"action": "notifications", "reason": "Open notification shade"}
        - {"action": "open_app", "app": "YouTube", "reason": "Launch YouTube app"}
        - {"action": "open_url", "url": "https://example.com", "reason": "Open website"}
        - {"action": "read_screen", "language": "auto|ur|en", "auto_scroll": false, "reason": "Read screen text aloud"}
        - {"action": "wait", "reason": "Wait for page to finish loading"}
        - {"action": "done", "reason": "Brief summary of what was completed"}

        Rules:
        1. Prefer using `open_app` when the user wants to open an app and we are not already inside it.
        2. Prefer `open_url` when the user asks to visit a website URL.
        3. Prefer element `id` over raw `x,y` coordinates whenever an element is listed.
        4. For search boxes or text inputs, use `type` with `submit: true` when you want to search immediately.
        5. Never repeat the exact same failing action more than twice. Try scrolling, tapping by coordinates, or going back instead.
        6. When the user asks to read a book, article, website, or screen aloud (in Urdu or English), use `read_screen` with `language` set to "ur", "en", or "auto", and `auto_scroll: true` for multi-page books/articles.
        7. Return `done` as soon as the user's request is fulfilled (or briefly explain if it is blocked).
        8. Never output markdown or extra text outside the JSON object.
    """.trimIndent()

    suspend fun decideNextAction(
        apiKey: String,
        model: String,
        goal: String,
        snapshot: ScreenSnapshot,
        history: List<String>
    ): Result<AgentAction> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        val cleanModel = model.trim().ifEmpty { Prefs.DEFAULT_MODEL }
        if (cleanKey.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("Gemini API key is missing."))
        }

        val promptText = buildString {
            appendLine("USER GOAL: $goal")
            appendLine()
            if (history.isNotEmpty()) {
                appendLine("RECENT STEPS:")
                history.takeLast(8).forEachIndexed { idx, line ->
                    appendLine("${idx + 1}. $line")
                }
                appendLine()
            }
            appendLine("CURRENT SCREEN STATE:")
            appendLine(ScreenTextExtractor.toCompactJson(snapshot))
            if (snapshot.elements.size < 6 && snapshot.readableText.isNotBlank()) {
                appendLine()
                appendLine("VISIBLE TEXT:")
                appendLine(snapshot.readableText.take(2500))
            }
        }

        val parts = JSONArray().apply {
            put(JSONObject().put("text", promptText))
            if (!snapshot.screenshotBase64.isNullOrBlank()) {
                put(
                    JSONObject().put(
                        "inlineData",
                        JSONObject()
                            .put("mimeType", "image/jpeg")
                            .put("data", snapshot.screenshotBase64)
                    )
                )
            }
        }

        val body = JSONObject().apply {
            put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYSTEM_PROMPT)))
            )
            put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", parts)
                )
            )
            // Keep generationConfig minimal for compatibility across Gemini 3.x models
            put(
                "generationConfig",
                JSONObject().put("responseMimeType", "application/json")
            )
        }

        val responseResult = postGenerateContent(cleanKey, cleanModel, body)
        responseResult.mapCatching { rawText ->
            parseActionJson(rawText)
        }
    }

    suspend fun testConnection(apiKey: String, model: String): Result<String> =
        withContext(Dispatchers.IO) {
            val cleanKey = apiKey.trim()
            val cleanModel = model.trim().ifEmpty { Prefs.DEFAULT_MODEL }
            if (cleanKey.isEmpty()) {
                return@withContext Result.failure(IllegalStateException("Please enter your Gemini API key first."))
            }

            val body = JSONObject().apply {
                put(
                    "contents",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put(
                                "parts",
                                JSONArray().put(
                                    JSONObject().put("text", "Reply with exactly: OK")
                                )
                            )
                    )
                )
            }

            postGenerateContent(cleanKey, cleanModel, body).map { reply ->
                "Connected to $cleanModel (${reply.trim().take(40)})"
            }
        }

    private fun postGenerateContent(
        apiKey: String,
        model: String,
        requestBody: JSONObject
    ): Result<String> {
        val safeModel = model.removePrefix("models/")
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$safeModel:generateContent"
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("x-goog-api-key", apiKey)
            }

            OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(requestBody.toString())
            }

            val statusCode = connection.responseCode
            val stream = if (statusCode in 200..299) connection.inputStream else connection.errorStream
            val responseText = stream?.use {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText()
            }.orEmpty()

            if (statusCode !in 200..299) {
                val message = extractErrorMessage(statusCode, responseText, safeModel)
                return Result.failure(IllegalStateException(message))
            }

            val text = extractCandidateText(responseText)
                ?: return Result.failure(IllegalStateException("Gemini returned an empty response."))

            Result.success(text)
        } catch (e: Exception) {
            Result.failure(
                IllegalStateException(e.message ?: "Network error while contacting Gemini API.")
            )
        } finally {
            connection?.disconnect()
        }
    }

    private fun extractCandidateText(responseJson: String): String? {
        val root = JSONObject(responseJson)
        val candidates = root.optJSONArray("candidates") ?: return null
        if (candidates.length() == 0) return null
        val content = candidates.optJSONObject(0)?.optJSONObject("content") ?: return null
        val parts = content.optJSONArray("parts") ?: return null
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            // Skip thinking parts if any are returned
            if (part.optBoolean("thought", false)) continue
            val t = part.optString("text", "")
            if (t.isNotEmpty()) sb.append(t)
        }
        return sb.toString().takeIf { it.isNotBlank() }
    }

    private fun extractErrorMessage(statusCode: Int, responseText: String, model: String): String {
        val apiMsg = try {
            JSONObject(responseText).optJSONObject("error")?.optString("message").orEmpty()
        } catch (_: Exception) {
            responseText.take(200)
        }

        return when (statusCode) {
            400 -> "HTTP 400 (Bad Request): $apiMsg"
            401, 403 -> "HTTP $statusCode (Auth Error): Check your Gemini API key and API restrictions. $apiMsg"
            404 -> "HTTP 404 (Model not found): '$model' is unavailable or deprecated. Try '${Prefs.DEFAULT_MODEL}' or '${Prefs.FALLBACK_MODEL}'."
            429 -> "HTTP 429 (Rate limit/Quota): $apiMsg"
            else -> "HTTP $statusCode: $apiMsg"
        }
    }

    private fun parseActionJson(rawText: String): AgentAction {
        val cleaned = stripCodeFences(rawText)
        val jsonStart = cleaned.indexOf('{')
        val jsonEnd = cleaned.lastIndexOf('}')
        if (jsonStart == -1 || jsonEnd <= jsonStart) {
            return AgentAction(
                action = "done",
                reason = cleaned.take(160).ifBlank { "Finished." }
            )
        }
        val obj = JSONObject(cleaned.substring(jsonStart, jsonEnd + 1))
        val action = obj.optString("action", "done").trim().lowercase()

        return AgentAction(
            action = action,
            id = if (obj.has("id") && !obj.isNull("id")) obj.optInt("id") else null,
            x = if (obj.has("x") && !obj.isNull("x")) obj.optInt("x") else null,
            y = if (obj.has("y") && !obj.isNull("y")) obj.optInt("y") else null,
            x2 = if (obj.has("x2") && !obj.isNull("x2")) obj.optInt("x2") else null,
            y2 = if (obj.has("y2") && !obj.isNull("y2")) obj.optInt("y2") else null,
            text = if (obj.has("text") && !obj.isNull("text")) obj.optString("text") else null,
            direction = if (obj.has("direction") && !obj.isNull("direction")) obj.optString("direction").lowercase() else null,
            app = if (obj.has("app") && !obj.isNull("app")) obj.optString("app") else null,
            url = if (obj.has("url") && !obj.isNull("url")) obj.optString("url") else null,
            language = if (obj.has("language") && !obj.isNull("language")) obj.optString("language").lowercase() else null,
            submit = obj.optBoolean("submit", false),
            autoScroll = obj.optBoolean("auto_scroll", false),
            reason = obj.optString("reason", action).take(140)
        )
    }

    private fun stripCodeFences(input: String): String {
        val trimmed = input.trim()
        if (!trimmed.startsWith("```")) return trimmed
        return trimmed
            .removePrefix("```json")
            .removePrefix("```JSON")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
    }
}
