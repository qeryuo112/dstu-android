package com.deepstudent.features.chat.backend.attachment

import com.deepstudent.services.engine.api.pdf.PdfSession

/**
 * PDF text extraction through the signed narrow `PdfSession` port. The
 * candidate borrows the session (open → paginate → read text → close); it
 * never rewrites the PDF engine, never downloads PDFium, and never touches the
 * desktop blob/preview pipeline.
 *
 * Frozen desktop contract (`vfs-handlers/src/upload-file.ts` extract path):
 * page texts join with a blank line and the joined text is trimmed once; an
 * empty result keeps the slot empty instead of fabricating text.
 *
 * Known boundary (explicitly recorded, not hidden): `PdfSession` runs the
 * PDFium engine via android.graphics.pdf on-device. JVM unit tests exercise
 * this class through a fake session; ARM64 emulator/device runs of the real
 * native engine are a separate verification lane this candidate does not
 * claim.
 */
class PdfTextExtractor(private val sessionOpener: () -> PdfSession, private val pageLimit: Int = MAX_PAGES) {
    /**
     * Extracts page texts; returns null when the document has no text at all
     * (scanned PDF without a text layer). Cancellation is checked per page
     * through the injected [cancel] hook, which should call
     * `kotlinx.coroutines.ensureActive()` (or throw its own
     * CancellationException) so cancellation propagates instead of being
     * folded into a failure.
     */
    fun extractPages(cancel: () -> Unit = {}): List<String>? {
        sessionOpener().use { session ->
            val count = session.pageCount()
            val limit = minOf(count, pageLimit)
            val pages = ArrayList<String>(limit)
            for (page in 0 until limit) {
                cancel()
                pages += session.text(page).text
            }
            return joinedPages(pages)?.pages
        }
    }

    /** Extracted joined text, or null when no page has text. */
    fun extractJoinedText(cancel: () -> Unit = {}): String? {
        sessionOpener().use { session ->
            val count = session.pageCount()
            val limit = minOf(count, pageLimit)
            val pages = ArrayList<String>(limit)
            for (page in 0 until limit) {
                cancel()
                pages += session.text(page).text
            }
            return joinPdfPages(pages)
        }
    }

    data class Joined(val text: String, val pages: List<String>)

    private fun joinedPages(pages: List<String>): Joined? {
        val text = joinPdfPages(pages) ?: return null
        return Joined(text, pages)
    }

    companion object {
        /** Sends-side page budget; large scanned PDFs stay in the OCR lane, not here. */
        const val MAX_PAGES = 200

        /** Frozen desktop `rustTrim(pages.join('\n\n'))`; null keeps the slot empty. */
        fun joinPdfPages(pages: List<String>): String? {
            val joined = pages.joinToString("\n\n")
            val trimmed = joined.trim { Character.isWhitespace(it) }
            return trimmed.ifEmpty { null }
        }
    }
}
