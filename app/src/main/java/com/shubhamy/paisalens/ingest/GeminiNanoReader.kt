package com.shubhamy.paisalens.ingest

import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import com.shubhamy.paisalens.core.AiCandidate
import com.shubhamy.paisalens.core.AiPairOpinion
import com.shubhamy.paisalens.core.AiPairPrompt
import com.shubhamy.paisalens.core.PairSide
import com.shubhamy.paisalens.core.AiStatus
import com.shubhamy.paisalens.core.AiValidation
import com.shubhamy.paisalens.core.ExplainSummary
import com.shubhamy.paisalens.core.MessageReader

/**
 * [MessageReader] on Gemini Nano through the ML Kit GenAI Prompt API. Inference runs in AICore, a
 * separate system app that also manages the model download; this app has no network permission.
 * Message text is never logged, and errors are swallowed without their message (which could quote input).
 */
class GeminiNanoReader : MessageReader {
    @Volatile private var model: GenerativeModel? = null
    private fun client(): GenerativeModel = model ?: synchronized(this) { model ?: Generation.getClient().also { model = it } }

    override suspend fun status(): AiStatus = try {
        when (client().checkStatus()) {
            FeatureStatus.AVAILABLE -> AiStatus.AVAILABLE
            FeatureStatus.DOWNLOADABLE -> AiStatus.DOWNLOADABLE
            FeatureStatus.DOWNLOADING -> AiStatus.DOWNLOADING
            else -> AiStatus.UNAVAILABLE
        }
    } catch (_: Throwable) {
        // No AICore (emulators, most older phones), unlocked bootloader, …
        AiStatus.UNAVAILABLE
    }

    override suspend fun read(text: String, sender: String, timestamp: Long): AiCandidate? = try {
        val response = client().generateContent(generateContentRequest(TextPart(AiValidation.PROMPT + "\n" + text)) {
            temperature = 0f
            topK = 1
            maxOutputTokens = 200
        })
        response.candidates.firstOrNull()?.text?.let(AiValidation::parseAnswer)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    override suspend fun compare(a: PairSide, b: PairSide): AiPairOpinion? = try {
        val response = client().generateContent(generateContentRequest(TextPart(AiPairPrompt.prompt(a, b))) {
            temperature = 0f
            topK = 1
            maxOutputTokens = 120
        })
        response.candidates.firstOrNull()?.text?.let(AiPairPrompt::parse)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    override suspend fun summarize(lines: List<String>): String? = try {
        val response = client().generateContent(generateContentRequest(TextPart(ExplainSummary.prompt(lines))) {
            temperature = 0f
            topK = 1
            maxOutputTokens = 120
        })
        response.candidates.firstOrNull()?.text
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    /** Asks AICore to fetch the model (AICore downloads it, not this app). Returns when it finishes or fails. */
    override suspend fun requestDownload() {
        try { client().download().collect { } } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Throwable) {}
    }

    fun close() { model?.close(); model = null }
}
