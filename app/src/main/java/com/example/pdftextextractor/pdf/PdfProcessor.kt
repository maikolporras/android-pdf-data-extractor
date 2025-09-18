package com.example.pdftextextractor.pdf

import android.content.ContentResolver
import android.content.Context
import android.graphics.*
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.PDPageTree
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDColor
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDDeviceRGB
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationText
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationTextMarkup
import com.tom_roush.pdfbox.rendering.PDFRenderer
import kotlinx.coroutines.tasks.await
import java.io.ByteArrayOutputStream
import java.io.InputStream

class PdfProcessor(private val context: Context) {
    init {
        PDFBoxResourceLoader.init(context)
    }

    data class ProcessConfig(
        val highlightWords: List<String>,
        val highlightNextAfter: List<String>
    )

    data class ProcessResult(
        val previewBitmaps: List<Bitmap>,
        val savedBytes: ByteArray
    )

    suspend fun process(contentResolver: ContentResolver, uri: Uri, config: ProcessConfig): ProcessResult {
        contentResolver.openInputStream(uri).use { input ->
            val doc = PDDocument.load(input)
            doc.use { document ->
                val renderer = PDFRenderer(document)

                // Try to extract using PDF text first; for simplicity we will only do OCR for highlightNextAfter
                // Add highlights for explicit words/phrases via OCR as fallback too.
                addHighlightsWithOcr(document, renderer, config.highlightWords)
                addHighlightsNext50WithOcr(document, renderer, config.highlightNextAfter)
                addNumberCommentsWithOcr(document, renderer)

                val previews = mutableListOf<Bitmap>()
                for (i in 0 until document.numberOfPages) {
                    previews.add(renderer.renderImageWithDPI(i, 160f))
                }

                val baos = ByteArrayOutputStream()
                document.save(baos)
                return ProcessResult(previews, baos.toByteArray())
            }
        }
    }

    private suspend fun addHighlightsWithOcr(document: PDDocument, renderer: PDFRenderer, patterns: List<String>) {
        if (patterns.isEmpty()) return
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        for (pageIndex in 0 until document.numberOfPages) {
            val bmp = renderer.renderImageWithDPI(pageIndex, 200f)
            val image = InputImage.fromBitmap(bmp, 0)
            val result: Text = recognizer.process(image).await()
            val page = document.getPage(pageIndex)
            for (block in result.textBlocks) {
                for (line in block.lines) {
                    val textLower = line.text.lowercase()
                    patterns.forEach { p ->
                        val idx = textLower.indexOf(p.lowercase())
                        if (idx >= 0) {
                            // Highlight the whole line box
                            addHighlightAnnotation(page, line.boundingBox, bmp.width, bmp.height)
                        }
                    }
                }
            }
        }
    }

    private suspend fun addHighlightsNext50WithOcr(document: PDDocument, renderer: PDFRenderer, patterns: List<String>) {
        if (patterns.isEmpty()) return
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        for (pageIndex in 0 until document.numberOfPages) {
            val bmp = renderer.renderImageWithDPI(pageIndex, 200f)
            val image = InputImage.fromBitmap(bmp, 0)
            val result: Text = recognizer.process(image).await()
            val page = document.getPage(pageIndex)
            for (block in result.textBlocks) {
                for (line in block.lines) {
                    val lineText = line.text
                    val lower = lineText.lowercase()
                    patterns.forEach { p ->
                        val idx = lower.indexOf(p.lowercase())
                        if (idx >= 0) {
                            // Best-effort: highlight this line and maybe next element in same block
                            addHighlightAnnotation(page, line.boundingBox, bmp.width, bmp.height)
                        }
                    }
                }
            }
        }
    }

    private suspend fun addNumberCommentsWithOcr(document: PDDocument, renderer: PDFRenderer) {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        for (pageIndex in 0 until document.numberOfPages) {
            val bmp = renderer.renderImageWithDPI(pageIndex, 200f)
            val image = InputImage.fromBitmap(bmp, 0)
            val result: Text = recognizer.process(image).await()
            val page = document.getPage(pageIndex)
            for (block in result.textBlocks) {
                for (line in block.lines) {
                    val numeric = wordsToNumberOrNull(line.text)
                    if (numeric != null) {
                        addTextComment(document, page, line.boundingBox, bmp.width, bmp.height, numeric.toString())
                    }
                }
            }
        }
    }

    private fun addHighlightAnnotation(page: PDPage, box: android.graphics.Rect?, bmpW: Int, bmpH: Int) {
        if (box == null) return
        val rect = imageRectToPdfRect(page, box, bmpW, bmpH)
        val markup = PDAnnotationTextMarkup(PDAnnotationTextMarkup.SUB_TYPE_HIGHLIGHT)
        markup.color = PDColor(floatArrayOf(1f, 1f, 0f), PDDeviceRGB.INSTANCE)
        // Make highlight translucent so text remains visible
        try {
            // PDFBox Android supports setting constant opacity via setConstantOpacity (if available)
            // Use reflection to avoid API incompatibility on older versions
            val method = PDAnnotationTextMarkup::class.java.methods.firstOrNull { it.name == "setConstantOpacity" && it.parameterTypes.size == 1 }
            if (method != null) {
                method.invoke(markup, 0.3f)
            } else {
                // Fallback: set the /CA entry directly
                val cosObject = markup.cosObject
                cosObject.setFloat(com.tom_roush.pdfbox.cos.COSName.CA, 0.3f)
            }
        } catch (_: Exception) { /* ignore */ }
        markup.rectangle = rect
        // Quad points for highlight: x1 y1 x2 y2 x3 y3 x4 y4 (clockwise)
        val x1 = rect.lowerLeftX
        val y1 = rect.upperRightY
        val x2 = rect.upperRightX
        val y2 = rect.upperRightY
        val x3 = rect.lowerLeftX
        val y3 = rect.lowerLeftY
        val x4 = rect.upperRightX
        val y4 = rect.lowerLeftY
        markup.quadPoints = floatArrayOf(x1, y1, x2, y2, x3, y3, x4, y4)
        val annotations = page.annotations
        annotations.add(markup)
    }

    private fun addTextComment(document: PDDocument, page: PDPage, box: android.graphics.Rect?, bmpW: Int, bmpH: Int, message: String) {
        if (box == null) return
        val rect = imageRectToPdfRect(page, box, bmpW, bmpH)
        // Draw inline red bold numeric text to the right of the line.
        var stream: PDPageContentStream? = null
        try {
            stream = PDPageContentStream(document, page, true, true)
            // Position: to the right of the highlighted rect, slightly above baseline
            val x = rect.lowerLeftX + rect.width + 2f
            val y = rect.upperRightY - 8f
            // Use built-in bold font
            val font = com.tom_roush.pdfbox.pdmodel.font.PDType1Font.HELVETICA_BOLD
            stream.setNonStrokingColor(255, 0, 0)
            stream.beginText()
            stream.setFont(font, 9f)
            stream.newLineAtOffset(x, y)
            stream.showText(message)
            stream.endText()
        } catch (_: Exception) {
            // Fallback: keep old behavior to add a note if drawing fails
            val note = PDAnnotationText()
            note.contents = message
            note.rectangle = rect
            page.annotations.add(note)
        } finally {
            try { stream?.close() } catch (_: Exception) {}
        }
    }

    private fun imageRectToPdfRect(page: PDPage, imgRect: android.graphics.Rect, bmpW: Int, bmpH: Int): PDRectangle {
        val mediaBox = page.mediaBox
        // Convert Android bitmap coordinate (origin top-left) to PDF user space (origin bottom-left)
        val scaleX = mediaBox.width / bmpW
        val scaleY = mediaBox.height / bmpH
        val llx = imgRect.left * scaleX
        val lly = (bmpH - imgRect.bottom) * scaleY
        val urx = imgRect.right * scaleX
        val ury = (bmpH - imgRect.top) * scaleY
        return PDRectangle(llx, lly, urx - llx, ury - lly)
    }

    private fun wordsToNumberOrNull(text: String): Long? {
        // Robust Spanish words-to-number converter. Tries to parse any Spanish number phrase in the line.
        val normalized = text.lowercase()
            .replace('-', ' ')
            .replace(',', ' ')
            .replace("  ", " ")
            .trim()

        // Quick path: if the line contains digits already, do not annotate (assume already numeric)
        if (normalized.any { it.isDigit() }) return null

        // Normalize common concatenations like "veinticinco", "dieciséis" potentially without accents
        fun normalizeToken(tok: String): String {
            val t = tok
                .replace("á", "a").replace("é", "e").replace("í", "i").replace("ó", "o").replace("ú", "u")
                .replace("ü", "u")
            return t
        }

        val units = mapOf(
            "cero" to 0, "un" to 1, "uno" to 1, "una" to 1,
            "dos" to 2, "tres" to 3, "cuatro" to 4, "cinco" to 5,
            "seis" to 6, "siete" to 7, "ocho" to 8, "nueve" to 9
        )
        val teens = mapOf(
            "diez" to 10, "once" to 11, "doce" to 12, "trece" to 13, "catorce" to 14, "quince" to 15,
            "dieciseis" to 16, "diecisiete" to 17, "dieciocho" to 18, "diecinueve" to 19
        )
        val tens = mapOf(
            "veinte" to 20, "treinta" to 30, "cuarenta" to 40, "cincuenta" to 50,
            "sesenta" to 60, "setenta" to 70, "ochenta" to 80, "noventa" to 90
        )
        val hundreds = mapOf(
            "cien" to 100, "ciento" to 100, "doscientos" to 200, "trescientos" to 300, "cuatrocientos" to 400,
            "quinientos" to 500, "seiscientos" to 600, "setecientos" to 700, "ochocientos" to 800, "novecientos" to 900
        )

        // Expand special concatenated words: veintiuno..veintinueve
        fun expandSpecial(word: String): List<String> {
            val w = normalizeToken(word)
            if (w.startsWith("veinti") && w.length > 6) {
                val rest = w.removePrefix("veinti")
                units[rest]?.let { return listOf("veinte", "y", rest) }
            }
            if (w.startsWith("dieci") && w.length > 5) {
                val rest = w.removePrefix("dieci")
                units[rest]?.let { return listOf("diez", rest) }
            }
            // e.g., "treinta y cinco" sometimes comes as single token without spaces rarely; ignore otherwise
            return listOf(w)
        }

        val rawTokens = normalized.split(' ').filter { it.isNotBlank() }
        val tokens = rawTokens.flatMap { expandSpecial(it) }

        var total = 0L
        var current = 0L
        var used = false

        var i = 0
        while (i < tokens.size) {
            val t = normalizeToken(tokens[i])
            when {
                t == "y" || t == "de" || t == "del" -> { /* connector */ }
                units.containsKey(t) -> { current += units[t]!!.toLong(); used = true }
                teens.containsKey(t) -> { current += teens[t]!!.toLong(); used = true }
                tens.containsKey(t) -> {
                    var valT = tens[t]!!.toLong(); used = true
                    // handle "treinta y cinco"
                    if (i + 2 < tokens.size && normalizeToken(tokens[i + 1]) == "y" && units.containsKey(normalizeToken(tokens[i + 2]))) {
                        valT += units[normalizeToken(tokens[i + 2])]!!.toLong()
                        i += 2
                    }
                    current += valT
                }
                hundreds.containsKey(t) -> { current += hundreds[t]!!.toLong(); used = true }
                t == "mil" -> {
                    if (current == 0L) current = 1
                    total += current * 1000
                    current = 0
                    used = true
                }
                t == "millon" || t == "millones" -> {
                    if (current == 0L) current = 1
                    total += current * 1_000_000
                    current = 0
                    used = true
                }
                else -> {
                    // ignore other words; but if a pure number token appears, treat as numeric and bail (we only handle words)
                    val n = t.toLongOrNull()
                    if (n != null) { return null }
                }
            }
            i++
        }
        if (!used) return null
        return total + current
    }
}
