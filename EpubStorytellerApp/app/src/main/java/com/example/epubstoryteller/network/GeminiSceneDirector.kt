package com.example.epubstoryteller.network

import com.example.epubstoryteller.model.EpubBook
import com.example.epubstoryteller.model.EpubParagraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class ReadingContextWindow(
    val windowIndex: Int,
    val startParagraphIndex: Int,
    val endParagraphIndex: Int,
    val chapterTitle: String,
    val combinedText: String,
    val wordCount: Int
)

data class SceneDirectionResult(
    val prompt: String,
    val isSameScene: Boolean,
    val musicPrompt: String = "",
    val musicDensity: Float = 0.5f,
    val musicBrightness: Float = 0.5f
)

data class MusicDirectionResult(
    val musicPrompt: String,
    val density: Float = 0.5f,
    val brightness: Float = 0.5f
)

object ContextWindowPlanner {

    private val WORD_REGEX = Regex("\\S+")

    /**
     * Agrupa os parágrafos do livro em janelas contíguas de ~200 palavras (~1,41 min de narração),
     * sempre fechando no final de um parágrafo ou mudança de capítulo.
     */
    fun computeWindows(
        paragraphs: List<EpubParagraph>,
        targetWords: Int = 200
    ): List<ReadingContextWindow> {
        if (paragraphs.isEmpty()) return emptyList()
        val windows = mutableListOf<ReadingContextWindow>()

        var startIdx = 0
        var accWords = 0
        val sb = StringBuilder()
        var currentChapterIdx = paragraphs[0].chapterIndex
        var currentChapterTitle = paragraphs[0].chapterTitle

        for (i in paragraphs.indices) {
            val p = paragraphs[i]
            if (p.chapterIndex != currentChapterIdx && sb.isNotEmpty()) {
                windows.add(
                    ReadingContextWindow(
                        windowIndex = windows.size,
                        startParagraphIndex = startIdx,
                        endParagraphIndex = i - 1,
                        chapterTitle = currentChapterTitle,
                        combinedText = sb.toString().trim(),
                        wordCount = accWords
                    )
                )
                startIdx = i
                accWords = 0
                sb.clear()
                currentChapterIdx = p.chapterIndex
                currentChapterTitle = p.chapterTitle
            }

            val clean = p.text.replace(Regex("\\s+"), " ").trim()
            if (clean.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append("\n")
                sb.append(clean)
                accWords += WORD_REGEX.findAll(clean).count()
            }

            if (accWords >= targetWords) {
                windows.add(
                    ReadingContextWindow(
                        windowIndex = windows.size,
                        startParagraphIndex = startIdx,
                        endParagraphIndex = i,
                        chapterTitle = currentChapterTitle,
                        combinedText = sb.toString().trim(),
                        wordCount = accWords
                    )
                )
                startIdx = i + 1
                accWords = 0
                sb.clear()
                if (i + 1 < paragraphs.size) {
                    currentChapterIdx = paragraphs[i + 1].chapterIndex
                    currentChapterTitle = paragraphs[i + 1].chapterTitle
                }
            }
        }

        if (sb.isNotEmpty() && startIdx <= paragraphs.lastIndex) {
            windows.add(
                ReadingContextWindow(
                    windowIndex = windows.size,
                    startParagraphIndex = startIdx,
                    endParagraphIndex = paragraphs.lastIndex,
                    chapterTitle = currentChapterTitle,
                    combinedText = sb.toString().trim(),
                    wordCount = accWords
                )
            )
        }

        return windows
    }

    fun findWindowForParagraph(
        windows: List<ReadingContextWindow>,
        paragraphIndex: Int
    ): ReadingContextWindow? {
        return windows.firstOrNull {
            paragraphIndex in it.startParagraphIndex..it.endParagraphIndex
        }
    }
}

class GeminiSceneDirector(
    private val modelId: String = "gemini-3.5-flash-lite"
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    suspend fun createImagePrompt(
        apiKey: String,
        book: EpubBook,
        chapterTitle: String,
        passageText: String,
        visualStyle: String,
        previousPrompt: String? = null,
        isSameChapter: Boolean = false
    ): SceneDirectionResult? = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.length < 5 || passageText.isBlank()) return@withContext null

        val clippedPassage = passageText.take(2400)
        val hasPrevious = isSameChapter && !previousPrompt.isNullOrBlank()

        val instructionText = buildString {
            append("You are a visual scene and soundtrack director for an audiobook.\n")
            append("Book: \"").append(book.title).append("\" by ").append(book.author).append("\n")
            if (chapterTitle.isNotBlank()) {
                append("Chapter: \"").append(chapterTitle).append("\"\n")
            }
            append("Visual style: ").append(visualStyle).append("\n")
            append("Aspect ratio: vertical 9:16 portrait composition.\n")
            if (hasPrevious) {
                append("Previous scene prompt: \"").append(previousPrompt).append("\"\n")
            }
            append("\nReading passage:\n\"\"\"\n").append(clippedPassage).append("\n\"\"\"\n\n")
            if (hasPrevious) {
                append("Task 1 (Visual): Decide if this passage continues in the SAME physical setting/characters as the previous scene (SAME_SCENE) ")
                append("or moves to a DIFFERENT location/time/scene (NEW_SCENE). ")
                append("Write ONE concise English image-generation prompt (max 45 words) depicting the main visual scene, characters, lighting, and mood. ")
                append("Incorporate the visual style naturally. Do NOT include any text overlays, speech bubbles, or watermarks.\n")
            } else {
                append("Task 1 (Visual): Write ONE concise English image-generation prompt (max 45 words) ")
                append("depicting the main visual scene, characters, setting, lighting, and mood of this passage. ")
                append("Incorporate the visual style naturally. Do NOT include any text overlays, speech bubbles, or watermarks.\n")
            }
            append("Task 2 (Soundtrack): Write ONE concise English instrumental background music prompt (max 20 words; genre, instruments, mood — strictly instrumental, no vocals/lyrics, suitable under spoken narration), ")
            append("plus density (0.2 to 0.8) and brightness (0.2 to 0.8).\n")
            append("Format your output strictly as ONE line:\n")
            if (hasPrevious) {
                append("SAME_SCENE | <image_prompt> || <music_prompt> | <density> | <brightness>\n")
                append("or\n")
            }
            append("NEW_SCENE | <image_prompt> || <music_prompt> | <density> | <brightness>")
        }

        val rawText = callGeminiText(cleanKey, instructionText, maxOutputTokens = 220) ?: return@withContext null
        val sections = rawText.split("||", limit = 2)
        val visualPart = sections[0].trim()
        val upperVisual = visualPart.uppercase()
        val sameScene = hasPrevious && upperVisual.startsWith("SAME_SCENE")
        val cleanedPrompt = visualPart
            .replace(Regex("^(SAME_SCENE|NEW_SCENE)\\s*\\|\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("^[\"'`]+|[\"'`]+$"), "")
            .trim()

        if (cleanedPrompt.length < 10) return@withContext null

        var musicPrompt = ""
        var musicDensity = 0.45f
        var musicBrightness = 0.5f
        if (sections.size > 1) {
            val musicParts = sections[1].split("|").map { it.trim() }
            musicPrompt = musicParts.getOrNull(0)
                ?.replace(Regex("^[\"'`]+|[\"'`]+$"), "")
                ?.trim()
                .orEmpty()
            musicDensity = musicParts.getOrNull(1)?.toFloatOrNull()?.coerceIn(0.15f, 0.85f) ?: 0.45f
            musicBrightness = musicParts.getOrNull(2)?.toFloatOrNull()?.coerceIn(0.15f, 0.85f) ?: 0.5f
        }

        SceneDirectionResult(
            prompt = cleanedPrompt,
            isSameScene = sameScene,
            musicPrompt = musicPrompt,
            musicDensity = musicDensity,
            musicBrightness = musicBrightness
        )
    }

    suspend fun createMusicPrompt(
        apiKey: String,
        book: EpubBook,
        chapterTitle: String,
        passageText: String
    ): MusicDirectionResult? = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.length < 5 || passageText.isBlank()) return@withContext null

        val clippedPassage = passageText.take(2400)
        val instructionText = buildString {
            append("You are an audiobook soundtrack director.\n")
            append("Book: \"").append(book.title).append("\" by ").append(book.author).append("\n")
            if (chapterTitle.isNotBlank()) {
                append("Chapter: \"").append(chapterTitle).append("\"\n")
            }
            append("\nReading passage:\n\"\"\"\n").append(clippedPassage).append("\n\"\"\"\n\n")
            append("Task: Write ONE concise English instrumental background music prompt (max 20 words; genre, instruments, mood — strictly instrumental, no vocals/lyrics, unobtrusive under narration), ")
            append("plus density (0.2 to 0.8) and brightness (0.2 to 0.8).\n")
            append("Format your output strictly as ONE line:\n")
            append("<music_prompt> | <density> | <brightness>")
        }

        val rawText = callGeminiText(cleanKey, instructionText, maxOutputTokens = 90) ?: return@withContext null
        val parts = rawText.split("|").map { it.trim() }
        val prompt = parts.getOrNull(0)
            ?.replace(Regex("^[\"'`]+|[\"'`]+$"), "")
            ?.trim()
            .orEmpty()
        if (prompt.length < 5) return@withContext null
        val density = parts.getOrNull(1)?.toFloatOrNull()?.coerceIn(0.15f, 0.85f) ?: 0.45f
        val brightness = parts.getOrNull(2)?.toFloatOrNull()?.coerceIn(0.15f, 0.85f) ?: 0.5f
        MusicDirectionResult(musicPrompt = prompt, density = density, brightness = brightness)
    }

    private fun callGeminiText(
        cleanKey: String,
        instructionText: String,
        maxOutputTokens: Int
    ): String? {
        val payload = JSONObject().apply {
            put("contents", JSONArray().apply {
                put(JSONObject().apply {
                    put("parts", JSONArray().apply {
                        put(JSONObject().apply {
                            put("text", instructionText)
                        })
                    })
                })
            })
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.4)
                put("maxOutputTokens", maxOutputTokens)
            })
        }

        val url = "https://generativelanguage.googleapis.com/v1beta/models/$modelId:generateContent"
        val req = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", cleanKey)
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()

        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                val body = resp.body?.string().orEmpty()
                val json = JSONObject(body)
                val candidates = json.optJSONArray("candidates") ?: return@runCatching null
                if (candidates.length() == 0) return@runCatching null
                val parts = candidates.getJSONObject(0)
                    .optJSONObject("content")
                    ?.optJSONArray("parts") ?: return@runCatching null
                if (parts.length() == 0) return@runCatching null

                val rawText = parts.getJSONObject(0).optString("text")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                if (rawText.length < 5) null else rawText
            }
        }.getOrNull()
    }
}
