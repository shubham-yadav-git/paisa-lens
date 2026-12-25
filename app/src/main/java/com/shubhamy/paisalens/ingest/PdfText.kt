package com.shubhamy.paisalens.ingest

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.text.PDFTextStripper

/**
 * Text from a PDF statement, on device with PdfBox-Android (no network code, no permissions).
 * Many Indian bank statements are password-protected (often DOB or customer id), so a locked
 * file reports [Result.Locked] and the caller asks for the password.
 */
object PdfText {
    sealed interface Result {
        data class Text(val text: String, val pages: Int = 0) : Result
        data object Locked : Result
        /** [stage]: "open", "extract" or "no text". [error]: the exception's class only; messages can hold private data. */
        data class Failed(val stage: String, val pages: Int = 0, val error: String? = null) : Result
    }

    @Volatile private var ready = false

    private fun init(context: Context) {
        if (!ready) synchronized(this) { if (!ready) { PDFBoxResourceLoader.init(context.applicationContext); ready = true } }
    }

    /** "%PDF" at the start of the file. */
    fun looksLikePdf(head: ByteArray): Boolean =
        head.size >= 4 && head[0] == '%'.code.toByte() && head[1] == 'P'.code.toByte() && head[2] == 'D'.code.toByte() && head[3] == 'F'.code.toByte()

    fun extract(context: Context, bytes: ByteArray, password: String?): Result {
        init(context)
        return extract(bytes, password)
    }

    /** Without a Context the bundled font resources aren't loaded; text from simple fonts still works (used by tests). */
    internal fun extract(bytes: ByteArray, password: String?): Result {
        val doc = try {
            PDDocument.load(bytes, password.orEmpty())
        } catch (_: InvalidPasswordException) {
            return Result.Locked
        } catch (e: Exception) {
            return Result.Failed("open", error = e.javaClass.simpleName)
        }
        var pages = 0
        return try {
            doc.use {
                pages = it.numberOfPages
                // Statements are tables: keep each row's cells on one line, left to right.
                val text = PDFTextStripper().apply { sortByPosition = true }.getText(it)
                if (text.isBlank()) Result.Failed("no text", pages) else Result.Text(text, pages)
            }
        } catch (e: Exception) {
            Result.Failed("extract", pages, e.javaClass.simpleName)
        }
    }
}
