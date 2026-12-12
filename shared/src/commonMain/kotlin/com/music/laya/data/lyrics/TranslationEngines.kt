package com.music.laya.data.lyrics

import com.music.laya.platform.HttpException
import com.music.laya.platform.HttpRequest
import com.music.laya.platform.NetHttp
import com.music.laya.platform.ioDispatcher
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.concurrent.Volatile

/**
 * Who the lyrics translate button asks.
 *
 * [GOOGLE] is the keyless default the app always had. The others are the
 * listener's own accounts: the key is theirs, it is sent to that one service
 * only, and it never leaves the device in an export (see AppSettings' SECRETS).
 */
enum class TranslationProvider(val label: String, val needsKey: Boolean) {
    GOOGLE("Google Translate", needsKey = false),
    MICROSOFT("Bing (Microsoft Translator)", needsKey = true),
    GEMINI("Gemini", needsKey = true),
    CLAUDE("Claude", needsKey = true),
    ;

    companion object {
        fun named(name: String?): TranslationProvider =
            entries.firstOrNull { it.name == name } ?: GOOGLE
    }
}

/**
 * The non-Google translation backends. Each takes a list of lines and gives
 * back exactly as many, in order, plus the language it detected — or null for
 * any failure at all, which [LyricsTranslation] answers by falling back to the
 * Google path rather than leaving the button dead.
 */
object TranslationEngines {
    @Volatile var provider: TranslationProvider = TranslationProvider.GOOGLE

    @Volatile var microsoftKey: String = ""
    /** Azure resource region, e.g. "koreacentral"; blank for a global resource. */
    @Volatile var microsoftRegion: String = ""

    @Volatile var geminiApiKey: String = ""
    @Volatile var geminiModel: String = DEFAULT_GEMINI_MODEL

    @Volatile var claudeApiKey: String = ""
    @Volatile var claudeModel: String = DEFAULT_CLAUDE_MODEL

    /** The listener's own instructions for the AI engines (tone, honorifics, names to keep...); blank for none. */
    @Volatile var customPrompt: String = ""

    const val DEFAULT_GEMINI_MODEL = "gemini-flash-latest"
    const val DEFAULT_CLAUDE_MODEL = "claude-opus-5-5"

    data class Answer(val translations: List<String>, val sourceLanguage: String)

    /** Whether the chosen provider has what it needs to be asked at all. */
    fun configured(which: TranslationProvider = provider): Boolean = when (which) {
        TranslationProvider.GOOGLE -> true
        TranslationProvider.MICROSOFT -> microsoftKey.isNotBlank()
        TranslationProvider.GEMINI -> geminiApiKey.isNotBlank()
        TranslationProvider.CLAUDE -> claudeApiKey.isNotBlank()
    }

    /** A part of the cache key, so switching provider or model never serves the other one's answer. */
    fun cacheTag(which: TranslationProvider = provider): String = when (which) {
        TranslationProvider.GOOGLE -> ""
        TranslationProvider.MICROSOFT -> "microsoft"
        TranslationProvider.GEMINI -> "gemini:${geminiModel.trim()}${promptTag()}"
        TranslationProvider.CLAUDE -> "claude:${claudeModel.trim()}${promptTag()}"
    }

    suspend fun translate(
        which: TranslationProvider,
        texts: List<String>,
        target: String,
    ): Answer? {
        if (texts.isEmpty() || !configured(which)) return null
        return withContext(ioDispatcher) {
            try {
                when (which) {
                    TranslationProvider.GOOGLE -> null
                    TranslationProvider.MICROSOFT -> microsoft(texts, target)
                    TranslationProvider.GEMINI -> gemini(texts, target)
                    TranslationProvider.CLAUDE -> claude(texts, target)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }?.takeIf { answer ->
                answer.translations.size == texts.size && answer.translations.none { it.isBlank() }
            }
        }
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** A changed prompt is a different translation: keep its answers apart in the cache. */
    private fun promptTag(): String = customPrompt.trim().takeIf { it.isNotEmpty() }?.let { ":p" + it.hashCode().toUInt().toString(16) }.orEmpty()

    // ---------------------------------------------------------------- Microsoft

    /**
     * Azure AI Translator — the engine Bing Translator runs on — with the
     * listener's own resource key. The free F0 tier covers 2M characters a
     * month, which is a great many songs. Up to 1000 lines per request.
     */
    private suspend fun microsoft(texts: List<String>, target: String): Answer? {
        val lines = texts.chunked(900).map { chunk ->
            currentCoroutineContext().ensureActive()
            val body = buildJsonArray { chunk.forEach { add(buildJsonObject { put("Text", it) }) } }
            val headers = buildMap {
                put("Ocp-Apim-Subscription-Key", microsoftKey.trim())
                microsoftRegion.trim().takeIf { it.isNotEmpty() }?.let { put("Ocp-Apim-Subscription-Region", it) }
            }
            val url = "https://api.cognitive.microsofttranslator.com/translate?api-version=3.0&to=" +
                microsoftLanguage(target).encodeURLParameter()
            val response = post(url, headers, body.toString()) ?: return null
            json.parseToJsonElement(response).jsonArray.map { item ->
                val obj = item.jsonObject
                val text = obj["translations"]?.jsonArray?.firstOrNull()?.jsonObject
                    ?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty()
                val detected = obj["detectedLanguage"]?.jsonObject?.get("language")?.jsonPrimitive?.contentOrNull.orEmpty()
                text to detected
            }
        }.flatten()
        val source = lines.map { it.second }.filter { it.isNotBlank() }
            .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key.orEmpty()
        return Answer(lines.map { it.first.trim() }, source)
    }

    /** Microsoft spells Chinese by script rather than region. */
    private fun microsoftLanguage(tag: String): String = when (tag.replace('_', '-').lowercase()) {
        "zh", "zh-cn", "zh-sg", "zh-hans" -> "zh-Hans"
        "zh-tw", "zh-hk", "zh-mo", "zh-hant" -> "zh-Hant"
        else -> tag
    }

    // ---------------------------------------------------------------- LLMs

    private fun instructions(target: String) =
        "You translate song lyrics. You receive a JSON array of lyric lines. " +
            "Translate every line into the language with BCP-47 tag \"$target\", keeping the meaning, " +
            "tone and line breaks natural for a singer. Return exactly one translation per input line, " +
            "in the same order and the same count; never merge, split, skip or explain lines. " +
            "Keep names, ad-libs and onomatopoeia as they are when they have no translation. " +
            "Also report the main source language of the lyrics as a BCP-47 tag in \"source_language\"." +
            customPrompt.trim().takeIf { it.isNotEmpty() }?.let {
                "\n\nThe listener's own instructions (follow them, but always keep one translation per line):\n$it"
            }.orEmpty()

    private fun linesJson(texts: List<String>): String = buildJsonArray { texts.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } }.toString()

    private val SCHEMA = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("source_language") { put("type", "string") }
            putJsonObject("translations") {
                put("type", "array")
                putJsonObject("items") { put("type", "string") }
            }
        }
        putJsonArray("required") {
            add(kotlinx.serialization.json.JsonPrimitive("source_language"))
            add(kotlinx.serialization.json.JsonPrimitive("translations"))
        }
        put("additionalProperties", false)
    }

    private fun parseAnswer(text: String): Answer? {
        val obj = json.parseToJsonElement(text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim())
            as? JsonObject ?: return null
        val translations = (obj["translations"] as? JsonArray)?.map { it.jsonPrimitive.contentOrNull.orEmpty().trim() }
            ?: return null
        val source = obj["source_language"]?.jsonPrimitive?.contentOrNull.orEmpty()
        return Answer(translations, source)
    }

    /** Lyrics are sent in batches this size so one long song can't run a reply out of room. */
    private const val LLM_BATCH_LINES = 120

    private suspend fun gemini(texts: List<String>, target: String): Answer? {
        val parts = texts.chunked(LLM_BATCH_LINES).map { chunk ->
            currentCoroutineContext().ensureActive()
            val model = geminiModel.trim().ifBlank { DEFAULT_GEMINI_MODEL }
            val body = buildJsonObject {
                putJsonObject("systemInstruction") {
                    putJsonArray("parts") { add(buildJsonObject { put("text", instructions(target)) }) }
                }
                putJsonArray("contents") {
                    add(
                        buildJsonObject {
                            put("role", "user")
                            putJsonArray("parts") { add(buildJsonObject { put("text", linesJson(chunk)) }) }
                        },
                    )
                }
                putJsonObject("generationConfig") {
                    put("responseMimeType", "application/json")
                    put("temperature", 0.3)
                }
            }
            val url = "https://generativelanguage.googleapis.com/v1beta/models/" +
                model.encodeURLParameter() + ":generateContent"
            val response = post(url, mapOf("x-goog-api-key" to geminiApiKey.trim()), body.toString(), callMs = 60_000)
                ?: return null
            val text = json.parseToJsonElement(response).jsonObject["candidates"]?.jsonArray?.firstOrNull()
                ?.jsonObject?.get("content")?.jsonObject?.get("parts")?.jsonArray
                ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
                ?: return null
            parseAnswer(text)?.takeIf { it.translations.size == chunk.size } ?: return null
        }
        return merge(parts)
    }

    /**
     * The Messages API over plain HTTP — this runs in shared code that also
     * builds for iOS, where the JVM SDK is not available. Structured output
     * pins the reply to the schema above; effort is low because translation
     * needs no long deliberation; server-side fallback answers a classifier
     * decline on another model inside the same call.
     */
    private suspend fun claude(texts: List<String>, target: String): Answer? {
        val parts = texts.chunked(LLM_BATCH_LINES).map { chunk ->
            currentCoroutineContext().ensureActive()
            val body = buildJsonObject {
                put("model", claudeModel.trim().ifBlank { DEFAULT_CLAUDE_MODEL })
                put("max_tokens", 16_000)
                put("system", instructions(target))
                put("fallbacks", "default")
                putJsonArray("messages") {
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("content", linesJson(chunk))
                        },
                    )
                }
                putJsonObject("output_config") {
                    put("effort", "low")
                    putJsonObject("format") {
                        put("type", "json_schema")
                        put("schema", SCHEMA)
                    }
                }
            }
            val response = post(
                "https://api.anthropic.com/v1/messages",
                mapOf(
                    "x-api-key" to claudeApiKey.trim(),
                    "anthropic-version" to "2026-10-21",
                    "anthropic-beta" to "server-side-fallback-2026-07-01",
                ),
                body.toString(),
                callMs = 90_000,
            ) ?: return null
            val root = json.parseToJsonElement(response).jsonObject
            // A decline or a reply cut off at max_tokens is not a translation.
            val stop = root["stop_reason"]?.jsonPrimitive?.contentOrNull
            if (stop == "refusal" || stop == "max_tokens") return null
            val text = root["content"]?.jsonArray
                ?.filter { it.jsonObject["type"]?.jsonPrimitive?.contentOrNull == "text" }
                ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
                ?: return null
            parseAnswer(text)?.takeIf { it.translations.size == chunk.size } ?: return null
        }
        return merge(parts)
    }

    private fun merge(parts: List<Answer>): Answer? {
        if (parts.isEmpty()) return null
        val source = parts.map { it.sourceLanguage }.filter { it.isNotBlank() }
            .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key.orEmpty()
        return Answer(parts.flatMap { it.translations }, source)
    }

    private suspend fun post(url: String, headers: Map<String, String>, body: String, callMs: Long = 20_000): String? = try {
        val response = NetHttp.executeSuspend(
            HttpRequest(
                url,
                "POST",
                headers + mapOf("User-Agent" to LYRICS_AGENT, "Accept" to "application/json"),
                body.encodeToByteArray(),
                "application/json; charset=utf-8",
                callTimeoutMs = callMs,
                connectTimeoutMs = 8_000,
            ),
        )
        if (response.isSuccessful) response.text() else null
    } catch (_: HttpException) {
        null
    }
}
