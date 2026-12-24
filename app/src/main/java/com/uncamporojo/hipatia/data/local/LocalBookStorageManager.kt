package com.uncamporojo.hipatia.data.local

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import com.uncamporojo.hipatia.data.catalog.ChallengeHtmlCache
import com.uncamporojo.hipatia.data.catalog.MirrorCatalogHtmlParser
import com.uncamporojo.hipatia.data.catalog.MirrorService
import com.uncamporojo.hipatia.data.catalog.ShadowCatalogRepository
import com.uncamporojo.hipatia.data.catalog.SlumCatalogueManager
import com.uncamporojo.hipatia.data.catalog.WebVerificationRequiredException
import com.uncamporojo.hipatia.data.catalog.ZLibraryEapiClient
import com.uncamporojo.hipatia.data.catalog.ZLibrarySession
import com.uncamporojo.hipatia.data.network.BackgroundChallengeSolver
import com.uncamporojo.hipatia.data.network.DiamWallSolver
import com.uncamporojo.hipatia.data.network.HipatiaHttpClient
import com.uncamporojo.hipatia.data.network.HttpFetchResult
import com.uncamporojo.hipatia.domain.library.LibrarySanitizer
import com.uncamporojo.hipatia.ui.model.BookChapterContent
import com.uncamporojo.hipatia.ui.model.BookUiModel
import com.uncamporojo.hipatia.ui.model.KindleBookmark
import com.uncamporojo.hipatia.ui.model.KindleHighlightQuote
import com.uncamporojo.hipatia.ui.model.ReaderBookState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.Inflater
import java.util.zip.ZipInputStream

/**
 * Resultado de descargar y extraer un libro real en el almacenamiento privado de Hipatia.
 */
data class DownloadedBookArtifacts(
    val bookId: String,
    val epubFile: File,
    val pdfFile: File,
    val parsedChapters: List<BookChapterContent>,
    val availableFormats: List<String>,
    val realPageCount: Int,
    val checksumVerified: Boolean = true,
    val usedZLibrary: Boolean = false
)

/**
 * Candidato de descarga binaria con sus cabeceras HTTP opcionales (p. ej. sesión Z-Library eAPI).
 */
private data class BinaryDownloadCandidate(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val expectedMd5: String? = null,
    val isZLibrary: Boolean = false
)

private data class BinaryDownloadOutcome(
    val downloaded: Boolean,
    val checksumVerified: Boolean,
    val usedZLibrary: Boolean = false
)

internal enum class DownloadSourceStep {
    DIRECT_BINARY,
    INTERNET_ARCHIVE_EXPLICIT,
    ZLIBRARY_EAPI,
    ZLIBRARY_WEB,
    LIBGEN,
    OTHER_WEB_PROVIDERS,
    INTERNET_ARCHIVE_FALLBACK
}

/**
 * Enlaces directos a los ficheros binarios reales resueltos desde fuentes directas,
 * Z-Library eAPI/web, Internet Archive, LibGen, Anna's Archive o WeLib.
 */
private data class ResolvedBinaryLinks(
    val epubCandidates: List<BinaryDownloadCandidate> = emptyList(),
    val pdfCandidates: List<BinaryDownloadCandidate> = emptyList(),
    val fullTextUrls: List<String> = emptyList(),
    val pendingVerification: WebVerificationRequiredException? = null,
    val actionableRejectionMessage: String? = null
)

/**
 * Gestor de descarga real y almacenamiento privado (`filesDir/books/`) + estado del lector digital.
 *
 * Resuelve enlaces frescos justo al pulsar Descargar en el siguiente orden:
 * 1. Binario directo en `mirrorUrls` (`.epub` / `.pdf` / `_djvu.txt`).
 * 2. Internet Archive explícito (`archive.org/metadata/<id>` o `id` `ia_*` de esa ficha).
 * 3. Z-Library eAPI (`zlibrary://book/{id}/{hash}` o búsqueda segura si `zLibSession != null`).
 * 4. Z-Library web (si la ficha proviene de Z-Library web).
 * 5. LibGen (`ads.php?md5=...` rotando entre todos los espejos activos de [SlumCatalogueManager]).
 * 6. Anna's Archive / WeLib (usando [ChallengeHtmlCache] o lanzando [WebVerificationRequiredException]).
 * 7. Fallback por título/autor en Internet Archive solo si ninguna fuente anterior devolvió candidatos.
 *
 * Nunca genera libros falsos ni capítulos sintéticos cuando la descarga falla.
 */
class LocalBookStorageManager(context: Context) {

    private val appContext = context.applicationContext
    private val booksDir = File(appContext.filesDir, "books").apply { mkdirs() }
    private val stateDir = File(appContext.filesDir, "reader_state").apply { mkdirs() }

    companion object {
        private const val MAX_BINARY_DOWNLOAD_BYTES = 48_000_000L // 48 MB límite de seguridad por fichero
        private val DEAD_DOWNLOAD_HOSTS = setOf(
            "annas-archive.org",
            "1lib.sk",
            "annas-archive.rs",
            "annas-archive.gs",
            "1lib.domains"
        )

        /**
         * Determina el orden de resolución de fuentes binarias respetando estrictamente la fuente
         * original de la ficha mostrada antes de pasar a fallbacks (evitando que distintas ediciones
         * descarguen siempre el mismo archivo), y dejando la búsqueda por título en Internet Archive
         * únicamente como último recurso.
         */
        internal fun buildDownloadSourceOrder(
            book: BookUiModel,
            hasZLibSession: Boolean
        ): List<DownloadSourceStep> = buildList {
            val hasExplicitArchiveMetadata = book.mirrorUrls.any {
                it.startsWith("https://archive.org/metadata/", ignoreCase = true)
            } || (book.id.startsWith("ia_") && !book.id.removePrefix("ia_").contains("_"))
            val isZlibEapiBook = book.id.startsWith("zlib-") ||
                book.mirrorUrls.any { ZLibraryEapiClient.parseBookUri(it) != null }
            val isZlibWebBook = book.id.startsWith("zlib_web_") ||
                book.mirrorUrls.any {
                    it.contains("/book/", ignoreCase = true) || it.contains("/dl/", ignoreCase = true)
                }
            val isLibgenBook = book.id.startsWith("lg_") ||
                book.sourceLabel.equals("LibGen", ignoreCase = true) ||
                book.mirrorUrls.any { it.contains("/ads.php?md5=", ignoreCase = true) }
            val isOtherWebBook = book.id.startsWith("wl_") ||
                book.id.startsWith("aa_") ||
                book.sourceLabel.equals("WeLib", ignoreCase = true) ||
                book.sourceLabel.equals("Anna's Archive", ignoreCase = true) ||
                book.mirrorUrls.any {
                    it.contains("welib", ignoreCase = true) ||
                        it.contains("annas", ignoreCase = true) ||
                        it.contains("/md5/", ignoreCase = true)
                }

            add(DownloadSourceStep.DIRECT_BINARY)

            when {
                hasExplicitArchiveMetadata -> add(DownloadSourceStep.INTERNET_ARCHIVE_EXPLICIT)
                isZlibEapiBook -> if (hasZLibSession) add(DownloadSourceStep.ZLIBRARY_EAPI)
                isZlibWebBook -> add(DownloadSourceStep.ZLIBRARY_WEB)
                isLibgenBook -> add(DownloadSourceStep.LIBGEN)
                isOtherWebBook -> add(DownloadSourceStep.OTHER_WEB_PROVIDERS)
            }

            if (hasZLibSession) add(DownloadSourceStep.ZLIBRARY_EAPI)
            if (isZlibWebBook) add(DownloadSourceStep.ZLIBRARY_WEB)
            add(DownloadSourceStep.LIBGEN)
            if (!isZlibWebBook) add(DownloadSourceStep.OTHER_WEB_PROVIDERS)
            if (!hasExplicitArchiveMetadata) add(DownloadSourceStep.INTERNET_ARCHIVE_FALLBACK)
        }.distinct()
        private val PDF_BT_ET_BLOCK_REGEX = Regex("""BT\b(.*?)\bET""", setOf(RegexOption.DOT_MATCHES_ALL))
        private val PDF_TEXT_OP_REGEX = Regex("""\(([^()\\]*(?:\\.[^()\\]*)*)\)\s*Tj|\[([^]]{4,2000})]\s*TJ""")
        private val PDF_LITERAL_IN_ARRAY_REGEX = Regex("""\(([^()\\]*(?:\\.[^()\\]*)*)\)""")
        private val PDF_RAW_LITERAL_REGEX = Regex("""\(([^()\\]{25,240})\)""")
        private val LONG_S_OCR_ARTIFACT_REGEX = Regex(
            """\b(?:nueftr|feñor|efp[ai]|efl[ao]|fanta|mefmo|defde|hafta|fiempre|fobre|efcr[iy]|perfona)\w*""",
            RegexOption.IGNORE_CASE
        )

        /**
         * Extrae texto legible de un flujo PDF (incluyendo streams comprimidos con `FlateDecode`
         * y operadores `Tj` / `TJ` en bloques `BT..ET`).
         */
        fun extractReadableParagraphsFromPdfBytes(
            bytes: ByteArray,
            bookTitle: String
        ): List<BookChapterContent> {
            if (bytes.size < 64) return emptyList()
            val latin1 = String(bytes, StandardCharsets.ISO_8859_1)
            val chaptersByStreamPage = mutableListOf<BookChapterContent>()
            val globalSeen = LinkedHashSet<String>()

            var searchStart = 0
            var inspectedStreams = 0
            while (searchStart < latin1.length && inspectedStreams < 420 && chaptersByStreamPage.size < 220) {
                val streamIdx = latin1.indexOf("stream", searchStart)
                if (streamIdx < 0) break
                var dataStart = streamIdx + 6
                if (dataStart < latin1.length && latin1[dataStart] == '\r') dataStart++
                if (dataStart < latin1.length && latin1[dataStart] == '\n') dataStart++

                val endStreamIdx = latin1.indexOf("endstream", dataStart)
                if (endStreamIdx < 0) break
                searchStart = endStreamIdx + 9
                inspectedStreams++

                val headerSlice = latin1.substring((streamIdx - 280).coerceAtLeast(0), streamIdx)
                if (headerSlice.contains("/Subtype /Image", ignoreCase = true) ||
                    headerSlice.contains("/Subtype/Image", ignoreCase = true) ||
                    headerSlice.contains("/FontFile", ignoreCase = true) ||
                    headerSlice.contains("/Metadata", ignoreCase = true)
                ) {
                    continue
                }

                val isFlate = headerSlice.contains("/FlateDecode", ignoreCase = true)
                val streamLen = (endStreamIdx - dataStart).coerceAtMost(512_000)
                if (streamLen <= 8) continue

                val decodedContent = if (isFlate) {
                    inflatePdfStreamBytes(bytes, dataStart, streamLen)
                } else {
                    String(bytes, dataStart, streamLen, StandardCharsets.ISO_8859_1)
                }

                if (!decodedContent.isNullOrBlank() && (decodedContent.contains("Tj") || decodedContent.contains("TJ"))) {
                    val streamParagraphs = LinkedHashSet<String>()
                    extractParagraphsFromPdfContentStream(decodedContent, streamParagraphs)
                    val uniqueForPage = streamParagraphs.filter { globalSeen.add(it) }
                    if (uniqueForPage.isNotEmpty()) {
                        val secNum = chaptersByStreamPage.size + 1
                        chaptersByStreamPage.add(
                            BookChapterContent(
                                id = "pdf_sec_$secNum",
                                title = "$bookTitle · Sección $secNum",
                                paragraphs = uniqueForPage
                            )
                        )
                    }
                }
            }

            if (chaptersByStreamPage.isNotEmpty()) return chaptersByStreamPage

            val fallbackChunks = LinkedHashSet<String>()
            PDF_RAW_LITERAL_REGEX.findAll(latin1).forEach { match ->
                val cleaned = unescapePdfLiteral(match.groupValues[1])
                if (isUsefulPdfParagraph(cleaned)) fallbackChunks.add(cleaned)
                if (fallbackChunks.size >= 140) return@forEach
            }

            val list = fallbackChunks.toList()
            if (list.isEmpty()) return emptyList()
            return list.chunked(6).mapIndexed { index, chunk ->
                BookChapterContent(
                    id = "pdf_sec_${index + 1}",
                    title = "$bookTitle · Sección ${index + 1}",
                    paragraphs = chunk
                )
            }
        }

        private fun inflatePdfStreamBytes(source: ByteArray, offset: Int, length: Int): String? {
            if (offset < 0 || length <= 0 || offset + length > source.size) return null
            return tryInflate(source, offset, length, nowrap = false)
                ?: tryInflate(source, offset, length, nowrap = true)
        }

        private fun tryInflate(source: ByteArray, offset: Int, length: Int, nowrap: Boolean): String? {
            return runCatching {
                val inflater = Inflater(nowrap)
                try {
                    inflater.setInput(source, offset, length)
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(4096)
                    var total = 0
                    while (!inflater.finished() && total < 450_000) {
                        val count = inflater.inflate(buf)
                        if (count <= 0) {
                            if (inflater.needsInput() || inflater.needsDictionary()) break
                            break
                        }
                        out.write(buf, 0, count)
                        total += count
                    }
                    if (total == 0) null else out.toString(StandardCharsets.ISO_8859_1.name())
                } finally {
                    inflater.end()
                }
            }.getOrNull()
        }

        private fun extractParagraphsFromPdfContentStream(contentStream: String, sink: MutableSet<String>) {
            val blocks = PDF_BT_ET_BLOCK_REGEX.findAll(contentStream).map { it.groupValues[1] }.toList()
                .ifEmpty { listOf(contentStream) }

            val lineBuilder = StringBuilder()
            for (block in blocks) {
                PDF_TEXT_OP_REGEX.findAll(block).forEach { match ->
                    val direct = match.groupValues[1]
                    val arrayContent = match.groupValues[2]
                    val piece = if (direct.isNotEmpty()) {
                        unescapePdfLiteral(direct)
                    } else {
                        PDF_LITERAL_IN_ARRAY_REGEX.findAll(arrayContent)
                            .joinToString("") { unescapePdfLiteral(it.groupValues[1]) }
                    }
                    if (piece.isNotBlank()) {
                        if (lineBuilder.isNotEmpty()) {
                            if (lineBuilder.endsWith("-") && piece.firstOrNull()?.isLowerCase() == true) {
                                lineBuilder.setLength(lineBuilder.length - 1)
                            } else if (!lineBuilder.endsWith(" ") && !piece.startsWith(" ")) {
                                lineBuilder.append(' ')
                            }
                        }
                        lineBuilder.append(piece.trim())
                        val endsSentence = piece.endsWith(".") || piece.endsWith("!") ||
                            piece.endsWith("?") || piece.endsWith("»") || piece.endsWith("\"")
                        if ((lineBuilder.length >= 90 && endsSentence) || lineBuilder.length >= 240) {
                            val candidate = lineBuilder.toString().replace(Regex("\\s+"), " ").trim()
                            if (isUsefulPdfParagraph(candidate)) sink.add(candidate)
                            lineBuilder.clear()
                        }
                    }
                }
            }
            if (lineBuilder.isNotEmpty()) {
                val tail = lineBuilder.toString().replace(Regex("\\s+"), " ").trim()
                if (isUsefulPdfParagraph(tail)) sink.add(tail)
            }
        }

        private fun unescapePdfLiteral(raw: String): String {
            return raw
                .replace("\\(", "(")
                .replace("\\)", ")")
                .replace("\\\\", "\\")
                .replace("\\n", " ")
                .replace("\\r", " ")
                .replace("\\t", " ")
                .replace(Regex("\\\\[0-7]{1,3}"), " ")
                .replace(Regex("[\\x00-\\x1F]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        private fun isUsefulPdfParagraph(snippet: String): Boolean {
            if (snippet.length !in 24..500) return false
            val letters = snippet.count { it.isLetter() }
            val spaces = snippet.count { it == ' ' }
            if (letters < 16 || spaces < 3) return false
            if (letters.toFloat() / snippet.length.toFloat() < 0.55f) return false
            return !snippet.contains("http://", ignoreCase = true) &&
                !snippet.contains("Adobe", ignoreCase = true) &&
                !snippet.contains("FlateDecode", ignoreCase = true) &&
                !snippet.contains("endobj", ignoreCase = true)
        }

        /**
         * Detecta texto OCR antiguo o corrupto para impedir empaquetar basura ilegible.
         */
        fun isCorruptOcrText(text: String): Boolean {
            if (text.isBlank()) return true
            val sample = text.take(12_000)
            val nonWhitespace = sample.count { !it.isWhitespace() }
            if (nonWhitespace < 80) return false

            val hasGoogleBanner = sample.contains("Digitized by Google", ignoreCase = true) ||
                (sample.contains("Generated on ", ignoreCase = true) && sample.contains("HathiTrust", ignoreCase = true))

            val hardJunkCount = sample.count { ch ->
                ch in charArrayOf('^', '£', '™', '~', '|', '{', '}', '$', '*', '#', '■', '\\', '¬', '¦')
            }
            val hardJunkRatio = hardJunkCount.toFloat() / nonWhitespace.toFloat()

            val words = sample.split(Regex("\\s+")).filter { it.isNotBlank() }
            val garbledWords = words.count { word ->
                if (word.length < 3) return@count false
                val inner = word.substring(1, word.length - 1)
                val hasInternalJunk = inner.any { it in charArrayOf(';', '¿', '¡', '^', '$', '\\', '|', '*', '~', '»', '«') }
                val hasMixedJunk = word.any { it.isLetter() } && word.any { it in charArrayOf('^', '£', '™', '■', '¦', '\\', '$') }
                hasInternalJunk || hasMixedJunk
            }
            val garbledRatio = if (words.isNotEmpty()) garbledWords.toFloat() / words.size.toFloat() else 0f
            val longSArtifacts = LONG_S_OCR_ARTIFACT_REGEX.findAll(sample).count()

            if (hasGoogleBanner && (hardJunkRatio >= 0.008f || garbledRatio >= 0.025f || longSArtifacts >= 2)) return true
            if (longSArtifacts >= 5 && (hardJunkRatio >= 0.005f || garbledRatio >= 0.02f)) return true
            return hardJunkRatio >= 0.025f || garbledRatio >= 0.055f
        }

        fun isArchiveCandidateSafeForBook(
            candidate: BookUiModel,
            targetTitle: String,
            targetAuthor: String,
            rawDocTitle: String = candidate.title
        ): Boolean {
            val normTargetTitle = ShadowCatalogRepository.normalizeForMatch(targetTitle)
            val normCandidateTitle = ShadowCatalogRepository.normalizeForMatch(candidate.title)
            if (normTargetTitle.isBlank() || normCandidateTitle.isBlank()) return false

            val cleanTargetAuthor = targetAuthor.takeIf { !LibrarySanitizer.isPlaceholderAuthor(it) }.orEmpty()
            val normTargetAuthor = ShadowCatalogRepository.normalizeForMatch(cleanTargetAuthor)
            val normRawTitle = ShadowCatalogRepository.normalizeForMatch(rawDocTitle)

            val authorCompatible = cleanTargetAuthor.isBlank() ||
                ShadowCatalogRepository.authorsAreCompatible(candidate.author, cleanTargetAuthor) ||
                (normTargetAuthor.isNotBlank() && normRawTitle.contains(normTargetAuthor))
            if (!authorCompatible) return false

            val exactAuthorMatch = cleanTargetAuthor.isNotBlank() &&
                !LibrarySanitizer.isPlaceholderAuthor(candidate.author) &&
                ShadowCatalogRepository.authorsAreCompatible(candidate.author, cleanTargetAuthor)

            if (ShadowCatalogRepository.isHistoricalAntiqueItem(candidate) && !exactAuthorMatch) return false
            if (ShadowCatalogRepository.titlesMatchClosely(normCandidateTitle, normTargetTitle)) return true

            val lowerCand = "${candidate.title} ${candidate.id}".lowercase(Locale.ROOT)
            val looksLikePack = listOf("obras", "libros", "collection", "complete", "trilog", "saga", "cantos", "box", "popular")
                .any { lowerCand.contains(it) }
            return exactAuthorMatch && looksLikePack
        }

        fun isRepositoryCandidateSafeForBook(
            candidate: BookUiModel,
            targetTitle: String,
            targetAuthor: String
        ): Boolean {
            if (isArchiveCandidateSafeForBook(candidate, targetTitle, targetAuthor)) return true
            val cleanTargetAuthor = targetAuthor.takeIf { !LibrarySanitizer.isPlaceholderAuthor(it) }.orEmpty()
            if (cleanTargetAuthor.isBlank() || LibrarySanitizer.isPlaceholderAuthor(candidate.author)) return false
            if (!ShadowCatalogRepository.authorsAreCompatible(candidate.author, cleanTargetAuthor)) return false
            if (ShadowCatalogRepository.isHistoricalAntiqueItem(candidate)) return false

            val targetTokens = ShadowCatalogRepository.extractSearchTokens(targetTitle)
            val normCandTitle = ShadowCatalogRepository.normalizeForMatch(candidate.title)
            val commonDistinctive = targetTokens.count { token ->
                val padded = " $normCandTitle "
                padded.contains(" $token ") || (token.length >= 4 && padded.contains(" $token"))
            }
            return commonDistinctive >= minOf(2, targetTokens.size)
        }

        /**
         * Serializa [ReaderBookState] a [JSONObject] conservando metadatos previos opcionales.
         */
        internal fun readerStateToJson(
            state: ReaderBookState,
            existing: ReaderBookState? = null
        ): JSONObject = JSONObject().apply {
            put("bookId", state.bookId)
            put("lastPageIndex", state.lastPageIndex)
            put("totalPages", state.totalPages)
            put("personalProgressFraction", state.personalProgressFraction.toDouble())
            put("preferredFormat", state.preferredFormat)
            put("fontSizeSp", state.fontSizeSp.coerceIn(12, 32))
            put("useSerifFont", state.useSerifFont)
            put("readerPaperTheme", state.readerPaperTheme.ifBlank { "AUTO" })
            put("readiumLocatorJson", state.readiumLocatorJson?.takeIf { it.isNotBlank() }.orEmpty())
            put("updatedAtMs", state.updatedAtMs.takeIf { it > 0L } ?: existing?.updatedAtMs ?: 0L)
            put("fontScale", state.fontScale.toDouble())
            put("fontFamilyKey", state.fontFamilyKey.ifBlank { "ORIGINAL" })
            put("lineHeight", state.lineHeight.toDouble())
            put("pageMargins", state.pageMargins.toDouble())
            put("publisherStyles", state.publisherStyles)
            put("scrollMode", state.scrollMode)
            put("textAlign", state.textAlign.ifBlank { "JUSTIFY" })
            put("bookTitle", state.bookTitle.ifBlank { existing?.bookTitle.orEmpty() })
            put("bookAuthor", state.bookAuthor.ifBlank { existing?.bookAuthor.orEmpty() })
            put("bookGenre", state.bookGenre.ifBlank { existing?.bookGenre.orEmpty() })
            put("bookSynopsis", state.bookSynopsis.ifBlank { existing?.bookSynopsis.orEmpty() })
            put("bookCoverUrl", state.bookCoverUrl ?: existing?.bookCoverUrl.orEmpty())
            put("bookSourceLabel", state.bookSourceLabel.ifBlank { existing?.bookSourceLabel.orEmpty() })

            val mirrorArray = JSONArray()
            state.bookMirrorUrls.ifEmpty { existing?.bookMirrorUrls.orEmpty() }.forEach(mirrorArray::put)
            put("bookMirrorUrls", mirrorArray)

            val bmArray = JSONArray()
            state.bookmarks.forEach { bm ->
                bmArray.put(
                    JSONObject().apply {
                        put("id", bm.id)
                        put("pageIndex", bm.pageIndex)
                        put("chapterTitle", bm.chapterTitle)
                        put("locNumber", bm.locNumber)
                        put("createdAtLabel", bm.createdAtLabel)
                        if (!bm.locatorJson.isNullOrBlank()) {
                            put("locatorJson", bm.locatorJson)
                        }
                    }
                )
            }
            put("bookmarks", bmArray)

            val hlArray = JSONArray()
            state.highlights.forEach { hl ->
                hlArray.put(
                    JSONObject().apply {
                        put("id", hl.id)
                        put("chapterTitle", hl.chapterTitle)
                        put("pageIndex", hl.pageIndex)
                        put("locNumber", hl.locNumber)
                        put("quoteText", hl.quoteText)
                        put("personalNote", hl.personalNote)
                        put("isSharedToClub", hl.isSharedToClub)
                        if (!hl.locatorJson.isNullOrBlank()) {
                            put("locatorJson", hl.locatorJson)
                        }
                        put("highlightColorHex", hl.highlightColorHex.ifBlank { "#F6D55C" })
                    }
                )
            }
            put("highlights", hlArray)
        }

        /**
         * Deserializa un [JSONObject] en [ReaderBookState], con valores por defecto retrocompatibles.
         */
        internal fun readerStateFromJson(bookId: String, root: JSONObject): ReaderBookState {
            val bookmarksArray = root.optJSONArray("bookmarks") ?: JSONArray()
            val bookmarks = buildList {
                for (i in 0 until bookmarksArray.length()) {
                    val obj = bookmarksArray.optJSONObject(i) ?: continue
                    add(
                        KindleBookmark(
                            id = obj.optString("id"),
                            pageIndex = obj.optInt("pageIndex", 0),
                            chapterTitle = obj.optString("chapterTitle", "Capítulo"),
                            locNumber = obj.optInt("locNumber", 1),
                            createdAtLabel = obj.optString("createdAtLabel", "Guardado"),
                            locatorJson = obj.optString("locatorJson", "").takeIf { it.isNotBlank() }
                        )
                    )
                }
            }
            val highlightsArray = root.optJSONArray("highlights") ?: JSONArray()
            val highlights = buildList {
                for (i in 0 until highlightsArray.length()) {
                    val obj = highlightsArray.optJSONObject(i) ?: continue
                    add(
                        KindleHighlightQuote(
                            id = obj.optString("id"),
                            chapterTitle = obj.optString("chapterTitle", "Capítulo"),
                            pageIndex = obj.optInt("pageIndex", 0),
                            locNumber = obj.optInt("locNumber", 1),
                            quoteText = obj.optString("quoteText", ""),
                            personalNote = obj.optString("personalNote", ""),
                            isSharedToClub = obj.optBoolean("isSharedToClub", false),
                            locatorJson = obj.optString("locatorJson", "").takeIf { it.isNotBlank() },
                            highlightColorHex = obj.optString("highlightColorHex", "#F6D55C").ifBlank { "#F6D55C" }
                        )
                    )
                }
            }
            val mirrorArray = root.optJSONArray("bookMirrorUrls") ?: JSONArray()
            val mirrorUrls = buildList {
                for (i in 0 until mirrorArray.length()) {
                    val u = mirrorArray.optString(i, "").trim()
                    if (u.isNotBlank()) add(u)
                }
            }

            return ReaderBookState(
                bookId = bookId,
                lastPageIndex = root.optInt("lastPageIndex", 0).coerceAtLeast(0),
                totalPages = root.optInt("totalPages", 1).coerceAtLeast(1),
                personalProgressFraction = root.optDouble("personalProgressFraction", 0.0).toFloat().coerceIn(0f, 1f),
                preferredFormat = root.optString("preferredFormat", "EPUB"),
                fontSizeSp = root.optInt("fontSizeSp", 18).coerceIn(12, 32),
                useSerifFont = root.optBoolean("useSerifFont", true),
                readerPaperTheme = root.optString("readerPaperTheme", "AUTO").ifBlank { "AUTO" },
                bookmarks = bookmarks,
                highlights = highlights,
                bookTitle = root.optString("bookTitle", ""),
                bookAuthor = root.optString("bookAuthor", ""),
                bookGenre = root.optString("bookGenre", ""),
                bookSynopsis = root.optString("bookSynopsis", ""),
                bookCoverUrl = root.optString("bookCoverUrl", "").takeIf { it.isNotBlank() },
                bookSourceLabel = root.optString("bookSourceLabel", ""),
                bookMirrorUrls = mirrorUrls,
                readiumLocatorJson = root.optString("readiumLocatorJson", "").takeIf { it.isNotBlank() },
                fontScale = root.optDouble("fontScale", 1.0).toFloat().let {
                    if (it > 0f) it.coerceIn(0.5f, 3.0f) else 1.0f
                },
                fontFamilyKey = root.optString("fontFamilyKey", "ORIGINAL").ifBlank { "ORIGINAL" },
                lineHeight = root.optDouble("lineHeight", 1.4).toFloat().let {
                    if (it > 0f) it.coerceIn(1.0f, 3.0f) else 1.4f
                },
                pageMargins = root.optDouble("pageMargins", 1.0).toFloat().let {
                    if (it > 0f) it.coerceIn(0.25f, 3.0f) else 1.0f
                },
                publisherStyles = root.optBoolean("publisherStyles", true),
                scrollMode = root.optBoolean("scrollMode", false),
                textAlign = root.optString("textAlign", "JUSTIFY").ifBlank { "JUSTIFY" },
                updatedAtMs = root.optLong("updatedAtMs", 0L).coerceAtLeast(0L)
            )
        }

        /**
         * Comprueba si los primeros bytes corresponden a un contenedor binario real EPUB (`PK\x03\x04`) o PDF (`%PDF-`).
         */
        fun isValidEpubOrPdfHeader(headerBytes: ByteArray, length: Int): Boolean {
            if (length < 4) return false
            val isZipLocalHeader = headerBytes[0] == 0x50.toByte() &&
                headerBytes[1] == 0x4B.toByte() &&
                headerBytes[2] == 0x03.toByte() &&
                headerBytes[3] == 0x04.toByte()
            val isPdf = length >= 5 &&
                headerBytes[0] == 0x25.toByte() &&
                headerBytes[1] == 0x50.toByte() &&
                headerBytes[2] == 0x44.toByte() &&
                headerBytes[3] == 0x46.toByte() &&
                headerBytes[4] == 0x2D.toByte()
            return isZipLocalHeader || isPdf
        }

        /**
         * Verifica que el fichero ZIP corresponda estructuralmente a un EPUB (`META-INF/container.xml` o `.opf`).
         */
        fun isValidEpubArchive(file: File): Boolean {
            if (!file.exists() || file.length() < 128L) return false
            val header = ByteArray(4)
            val headerRead = runCatching { FileInputStream(file).use { it.read(header) } }.getOrDefault(0)
            if (headerRead < 4 ||
                header[0] != 0x50.toByte() ||
                header[1] != 0x4B.toByte() ||
                header[2] != 0x03.toByte() ||
                header[3] != 0x04.toByte()
            ) {
                return false
            }
            return runCatching {
                FileInputStream(file).use { fis ->
                    ZipInputStream(fis).use { zip ->
                        var entry = zip.nextEntry
                        var inspected = 0
                        var hasContainerOrOpf = false
                        while (entry != null && inspected < 256) {
                            inspected++
                            val name = entry.name.replace('\\', '/').lowercase(Locale.ROOT)
                            if (name == "meta-inf/container.xml" || name.endsWith(".opf")) {
                                hasContainerOrOpf = true
                                break
                            }
                            zip.closeEntry()
                            entry = zip.nextEntry
                        }
                        hasContainerOrOpf
                    }
                }
            }.getOrDefault(false)
        }

        fun decodeSampledBitmapFromFile(file: File, maxDimPx: Int): Bitmap? {
            return runCatching {
                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
                if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return@runCatching null
                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = computeInSampleSize(boundsOpts.outWidth, boundsOpts.outHeight, maxDimPx)
                }
                BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
            }.getOrNull()
        }

        fun decodeSampledBitmapFromBytes(bytes: ByteArray, maxDimPx: Int): Bitmap? {
            return runCatching {
                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
                if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return@runCatching null
                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = computeInSampleSize(boundsOpts.outWidth, boundsOpts.outHeight, maxDimPx)
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
            }.getOrNull()
        }

        private fun computeInSampleSize(rawWidth: Int, rawHeight: Int, maxDimPx: Int): Int {
            var sampleSize = 1
            var w = rawWidth
            var h = rawHeight
            while (w > maxDimPx || h > maxDimPx) {
                sampleSize *= 2
                w /= 2
                h /= 2
            }
            return sampleSize.coerceAtLeast(1)
        }

        internal fun detectZLibraryRefusalMessage(html: String?): String? {
            if (html.isNullOrBlank()) return null
            val text = LibrarySanitizer.stripHtmlAndNormalize(html, "").lowercase(Locale.ROOT)
            if (text.isBlank()) return null
            if (text.contains("downloads from your ip") || text.contains("daily limit reached")) {
                return "Has alcanzado el límite diario de descargas en Z-Library para esta red. Conecta tu cuenta en Ajustes o inténtalo mañana."
            }
            if (text.contains("please sign in to your account") || text.contains("registration to download")) {
                return "Z-Library exige iniciar sesión para servir este archivo. Conecta tu cuenta en Ajustes."
            }
            return null
        }

        /**
         * Verifica opcionalmente el checksum MD5 de un fichero descargado frente a un MD5 real de 32 hex.
         * Devuelve `true` si no hay MD5 real que comprobar o si la suma coincide exactamente.
         */
        fun verifyFileMd5(file: File, expectedMd5: String?): Boolean {
            val cleanMd5 = LibrarySanitizer.normalizeMd5(expectedMd5) ?: return true
            if (cleanMd5.endsWith("0000") || cleanMd5.endsWith("aaaa")) return true
            if (!file.exists() || !file.isFile) return false
            return runCatching {
                val digest = MessageDigest.getInstance("MD5")
                FileInputStream(file).use { input ->
                    val buffer = ByteArray(8192)
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        digest.update(buffer, 0, read)
                    }
                }
                val computed = digest.digest().joinToString("") { "%02x".format(it) }
                computed.equals(cleanMd5, ignoreCase = true)
            }.getOrDefault(false)
        }

        private fun isPdfFile(file: File): Boolean {
            if (!file.exists() || file.length() < 5L) return false
            val header = ByteArray(5)
            val read = runCatching { FileInputStream(file).use { it.read(header) } }.getOrDefault(0)
            return read >= 5 &&
                header[0] == 0x25.toByte() &&
                header[1] == 0x50.toByte() &&
                header[2] == 0x44.toByte() &&
                header[3] == 0x46.toByte() &&
                header[4] == 0x2D.toByte()
        }

        data class PdfRenderLine(
            val text: String,
            val isChapterTitle: Boolean = false,
            val spaceAfterPx: Float = 0f
        )

        data class PdfRenderPage(
            val pageNumber: Int,
            val chapterHeader: String,
            val lines: List<PdfRenderLine>
        )

        fun planFlowPdfPages(
            chapters: List<BookChapterContent>,
            fallbackTitle: String,
            wrapLine: (text: String, isTitle: Boolean) -> List<String>,
            maxContentHeightPx: Float = 668f,
            bodyLineHeightPx: Float = 16.5f,
            titleLineHeightPx: Float = 21f,
            paragraphGapPx: Float = 9f,
            chapterHeadingGapPx: Float = 11f,
            maxPages: Int = 1_500
        ): List<PdfRenderPage> {
            val pages = mutableListOf<PdfRenderPage>()
            var currentLines = mutableListOf<PdfRenderLine>()
            var currentHeight = 0f
            var currentChapterHeader = fallbackTitle.ifBlank { "Hipatia" }

            fun flushPage() {
                if (currentLines.isNotEmpty() && pages.size < maxPages) {
                    pages.add(PdfRenderPage(pages.size + 1, currentChapterHeader, currentLines))
                }
                currentLines = mutableListOf()
                currentHeight = 0f
            }

            for (chapter in chapters) {
                if (pages.size >= maxPages) break
                val cleanChapterTitle = chapter.title.trim().ifBlank { fallbackTitle }
                val titleLines = wrapLine(cleanChapterTitle, true).ifEmpty { listOf(cleanChapterTitle) }
                val headingNeededHeight = titleLines.size * titleLineHeightPx + chapterHeadingGapPx + bodyLineHeightPx * 2f
                if (currentLines.isNotEmpty() && currentHeight + headingNeededHeight > maxContentHeightPx) flushPage()
                if (pages.size >= maxPages) break

                currentChapterHeader = cleanChapterTitle
                for ((idx, tLine) in titleLines.withIndex()) {
                    val lineSpace = if (idx == titleLines.lastIndex) chapterHeadingGapPx else 0f
                    if (currentHeight + titleLineHeightPx > maxContentHeightPx && currentLines.isNotEmpty()) {
                        flushPage()
                        if (pages.size >= maxPages) break
                    }
                    currentLines.add(PdfRenderLine(tLine, isChapterTitle = true, spaceAfterPx = lineSpace))
                    currentHeight += titleLineHeightPx + lineSpace
                }

                for (paragraph in chapter.paragraphs) {
                    if (pages.size >= maxPages) break
                    val cleanParagraph = paragraph.replace(Regex("\\s+"), " ").trim()
                    if (cleanParagraph.isBlank()) continue
                    val wrapped = wrapLine(cleanParagraph, false)
                    for ((lineIdx, line) in wrapped.withIndex()) {
                        if (pages.size >= maxPages) break
                        if (currentHeight + bodyLineHeightPx > maxContentHeightPx && currentLines.isNotEmpty()) {
                            flushPage()
                            if (pages.size >= maxPages) break
                        }
                        val extraGap = if (lineIdx == wrapped.lastIndex) paragraphGapPx else 0f
                        currentLines.add(PdfRenderLine(line, isChapterTitle = false, spaceAfterPx = extraGap))
                        currentHeight += bodyLineHeightPx + extraGap
                    }
                }
            }

            if (currentLines.isNotEmpty() && pages.size < maxPages) flushPage()
            if (pages.isEmpty()) {
                pages.add(
                    PdfRenderPage(
                        pageNumber = 1,
                        chapterHeader = fallbackTitle.ifBlank { "Hipatia" },
                        lines = listOf(PdfRenderLine(fallbackTitle.ifBlank { "Obra sin contenido textual" }, isChapterTitle = true))
                    )
                )
            }
            return pages
        }
    }

    fun isBookDownloaded(bookId: String): Boolean {
        val safeId = LibrarySanitizer.sanitizeFileName(bookId)
        val epub = File(booksDir, "$safeId.epub")
        val pdf = File(booksDir, "$safeId.pdf")
        return (epub.exists() && epub.length() > 15_000) || (pdf.exists() && pdf.length() > 25_000)
    }

    fun getLocalEpubFile(bookId: String): File =
        File(booksDir, "${LibrarySanitizer.sanitizeFileName(bookId)}.epub")

    fun getLocalPdfFile(bookId: String): File =
        File(booksDir, "${LibrarySanitizer.sanitizeFileName(bookId)}.pdf")

    fun deleteLocalBookFiles(bookId: String): Boolean {
        val safeId = LibrarySanitizer.sanitizeFileName(bookId)
        val epubFile = File(booksDir, "$safeId.epub")
        val pdfFile = File(booksDir, "$safeId.pdf")
        val mediaDir = File(booksDir, "${safeId}_media")

        var deletedAny = false
        if (epubFile.exists() && epubFile.delete()) deletedAny = true
        if (pdfFile.exists() && pdfFile.delete()) deletedAny = true
        if (mediaDir.exists() && mediaDir.deleteRecursively()) deletedAny = true
        return deletedAny
    }

    fun loadAllSavedReaderStates(): Map<String, ReaderBookState> {
        val files = stateDir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return emptyMap()
        val map = LinkedHashMap<String, ReaderBookState>()
        for (file in files) {
            runCatching {
                val root = JSONObject(file.readText(StandardCharsets.UTF_8))
                val id = root.optString("bookId", "").ifBlank { file.nameWithoutExtension }
                if (id.isNotBlank()) map[id] = loadReaderState(id)
            }
        }
        return map
    }

    fun loadPersistedDownloadedBooks(): List<BookUiModel> {
        val allStates = loadAllSavedReaderStates()
        val discoveredIds = LinkedHashSet<String>()
        allStates.keys.forEach { if (isBookDownloaded(it)) discoveredIds.add(it) }

        booksDir.listFiles { f ->
            f.isFile && (
                (f.name.endsWith(".epub", ignoreCase = true) && f.length() > 15_000) ||
                    (f.name.endsWith(".pdf", ignoreCase = true) && f.length() > 25_000)
                )
        }?.forEach { file ->
            val candidateId = file.nameWithoutExtension
            if (candidateId.isNotBlank() && discoveredIds.none { LibrarySanitizer.sanitizeFileName(it) == candidateId }) {
                discoveredIds.add(candidateId)
            }
        }

        val downloaded = mutableListOf<BookUiModel>()
        for (bookId in discoveredIds) {
            if (!isBookDownloaded(bookId)) continue
            val state = allStates[bookId] ?: ReaderBookState(bookId = bookId)
            val epubFile = getLocalEpubFile(bookId)
            val pdfFile = getLocalPdfFile(bookId)
            val formats = buildList {
                if (epubFile.exists() && epubFile.length() > 5_000) add("EPUB")
                if (pdfFile.exists() && pdfFile.length() > 10_000) add("PDF")
            }.ifEmpty { listOf(state.preferredFormat) }

            val sizeBytes = maxOf(
                if (epubFile.exists()) epubFile.length() else 0L,
                if (pdfFile.exists()) pdfFile.length() else 0L
            )
            val sizeLabel = if (sizeBytes > 0L) {
                String.format(Locale.US, "%.1f MB", sizeBytes.toDouble() / (1024.0 * 1024.0))
            } else {
                "1.8 MB"
            }

            downloaded.add(
                BookUiModel(
                    id = bookId,
                    title = state.bookTitle.ifBlank { bookId.removePrefix("ia_").replace("_", " ") },
                    author = state.bookAuthor.ifBlank { "Autor en archivo" },
                    genre = state.bookGenre.ifBlank { "Biblioteca Local" },
                    pages = state.totalPages.coerceAtLeast(1),
                    synopsis = state.bookSynopsis.ifBlank { "Obra descargada en el almacenamiento local del dispositivo." },
                    isDownloaded = true,
                    personalProgressFraction = state.personalProgressFraction,
                    availableFormats = formats,
                    fileSizeLabel = sizeLabel,
                    sourceLabel = state.bookSourceLabel.ifBlank { "Almacenamiento local" },
                    mirrorUrls = state.bookMirrorUrls,
                    localEpubPath = epubFile.takeIf { it.exists() }?.absolutePath,
                    localPdfPath = pdfFile.takeIf { it.exists() }?.absolutePath,
                    coverUrl = state.bookCoverUrl,
                    chapters = emptyList()
                )
            )
        }
        return downloaded
    }

    /**
     * Descarga los ficheros originales `.epub` y `.pdf` (o `_djvu.txt`) de la obra.
     *
     * Si el libro ya está en disco, omite red y parsea inmediatamente los ficheros locales.
     * Si la fuente web exige verificación manual anti-bot, propaga [WebVerificationRequiredException]
     * dentro de `Result.failure(...)` para que la UI abra el diálogo visible.
     */
    suspend fun ensureBookDownloaded(
        book: BookUiModel,
        zLibSession: ZLibrarySession? = null
    ): Result<DownloadedBookArtifacts> = withContext(Dispatchers.IO) {
        runCatching {
            val safeId = LibrarySanitizer.sanitizeFileName(book.id)
            val epubFile = File(booksDir, "$safeId.epub")
            val pdfFile = File(booksDir, "$safeId.pdf")
            val mediaDir = File(booksDir, "${safeId}_media")

            if (epubFile.exists() && epubFile.length() < 15_000L) epubFile.delete()
            if (pdfFile.exists() && pdfFile.length() < 25_000L) pdfFile.delete()

            var downloadedRealEpub = epubFile.exists() && epubFile.length() >= 15_000L
            var downloadedRealPdf = pdfFile.exists() && pdfFile.length() >= 25_000L
            val effectiveZLibSession = zLibSession
                ?: HipatiaPreferencesManager(appContext).loadZLibrarySession()

            val resolvedLinks = if (!downloadedRealEpub && !downloadedRealPdf) {
                resolveRealBinaryLinks(book = book, zLibSession = effectiveZLibSession)
            } else {
                ResolvedBinaryLinks()
            }

            var checksumVerified = true
            var usedZLibrary = false
            val orderedEpubCandidates = reorderDownloadCandidates(resolvedLinks.epubCandidates)
            val orderedPdfCandidates = reorderDownloadCandidates(resolvedLinks.pdfCandidates)

            if (!downloadedRealEpub && orderedEpubCandidates.isNotEmpty()) {
                val downloadResult = downloadBinaryFromCandidateUrls(
                    candidates = orderedEpubCandidates,
                    targetFile = epubFile,
                    expectedFormat = "EPUB"
                )
                downloadedRealEpub = downloadResult.downloaded
                checksumVerified = downloadResult.checksumVerified
                if (downloadResult.downloaded && downloadResult.usedZLibrary) usedZLibrary = true
                if (downloadedRealEpub && isPdfFile(epubFile)) {
                    if (pdfFile.exists()) pdfFile.delete()
                    if (epubFile.renameTo(pdfFile)) {
                        downloadedRealPdf = true
                        downloadedRealEpub = false
                    }
                }
            }

            if (!downloadedRealPdf && orderedPdfCandidates.isNotEmpty()) {
                val downloadResult = downloadBinaryFromCandidateUrls(
                    candidates = orderedPdfCandidates,
                    targetFile = pdfFile,
                    expectedFormat = "PDF"
                )
                downloadedRealPdf = downloadResult.downloaded
                if (downloadResult.downloaded) {
                    checksumVerified = checksumVerified && downloadResult.checksumVerified
                    if (downloadResult.usedZLibrary) usedZLibrary = true
                }
            }

            var fullTextChapters: List<BookChapterContent> = emptyList()
            if (!downloadedRealEpub && resolvedLinks.fullTextUrls.isNotEmpty()) {
                val fullBookPlainText = downloadPlainTextFromCandidateUrls(resolvedLinks.fullTextUrls)
                if (!fullBookPlainText.isNullOrBlank()) {
                    fullTextChapters = EpubBookParser.parsePlainTextToChapters(fullBookPlainText, book.title)
                    if (fullTextChapters.isNotEmpty()) {
                        FileOutputStream(epubFile).use { out ->
                            EpubBookParser.writeValidEpubStream(book.copy(chapters = fullTextChapters), out)
                        }
                        downloadedRealEpub = true
                    }
                }
            }

            if (!downloadedRealEpub && !downloadedRealPdf && resolvedLinks.pendingVerification != null) {
                throw resolvedLinks.pendingVerification
            }

            var parsedChapters = when {
                fullTextChapters.isNotEmpty() -> fullTextChapters
                downloadedRealEpub && epubFile.exists() && epubFile.length() > 500 -> {
                    FileInputStream(epubFile).use { input -> EpubBookParser.parseEpubStream(input, mediaDir) }
                }
                else -> emptyList()
            }

            var generatedLocalPdf = false
            val realFormats = mutableListOf<String>()

            if (downloadedRealEpub && parsedChapters.isNotEmpty()) {
                val preferPdfFirst = downloadedRealPdf && book.availableFormats.firstOrNull() == "PDF"
                if (preferPdfFirst) {
                    realFormats.add("PDF")
                    realFormats.add("EPUB")
                } else {
                    realFormats.add("EPUB")
                    if (!downloadedRealPdf || !pdfFile.exists() || pdfFile.length() < 1000) {
                        generateLocalPdfDocument(book.copy(chapters = parsedChapters), pdfFile)
                        generatedLocalPdf = true
                    }
                    realFormats.add("PDF")
                }
            } else if (downloadedRealPdf && pdfFile.exists() && pdfFile.length() >= 15_000) {
                if (epubFile.exists()) epubFile.delete()
                parsedChapters = if (fullTextChapters.isNotEmpty()) {
                    fullTextChapters
                } else {
                    extractSelectableParagraphsFromPdfFile(pdfFile, book.title)
                }
                realFormats.add("PDF")
                val currentState = loadReaderState(book.id)
                saveReaderState(
                    currentState.copy(
                        preferredFormat = "PDF",
                        bookTitle = book.title,
                        bookAuthor = book.author,
                        bookGenre = book.genre,
                        bookSynopsis = book.synopsis,
                        bookCoverUrl = book.coverUrl,
                        bookSourceLabel = book.sourceLabel,
                        bookMirrorUrls = book.mirrorUrls
                    )
                )
            } else {
                if (epubFile.exists()) epubFile.delete()
                if (pdfFile.exists()) pdfFile.delete()
                val errorMessage = resolvedLinks.actionableRejectionMessage ?: if (effectiveZLibSession == null) {
                    "No se pudo descargar «${book.title}» desde los espejos abiertos ni LibGen. Puedes conectar tu cuenta de Z-Library en Ajustes para ampliar las ediciones disponibles en español."
                } else {
                    "No se pudo descargar un archivo EPUB o PDF válido para «${book.title}» desde los espejos activos. Inténtalo de nuevo más tarde."
                }
                throw IllegalStateException(errorMessage)
            }

            val detectedPdfPages = countPdfPages(pdfFile)
            val epubEstimatedPages = if (parsedChapters.isNotEmpty()) {
                val totalWords = parsedChapters.sumOf { ch ->
                    ch.paragraphs.sumOf { p -> p.split(Regex("\\s+")).count { it.isNotBlank() } }
                }
                (totalWords / 250).coerceAtLeast(1)
            } else {
                0
            }
            val resolvedRealPageCount = when {
                downloadedRealPdf && !generatedLocalPdf && detectedPdfPages > 10 -> detectedPdfPages
                book.pages > 0 -> book.pages
                generatedLocalPdf && detectedPdfPages > 5 -> detectedPdfPages
                epubEstimatedPages > 0 -> epubEstimatedPages
                else -> detectedPdfPages
            }

            val existingState = loadReaderState(book.id)
            saveReaderState(
                existingState.copy(
                    totalPages = if (resolvedRealPageCount > 0) resolvedRealPageCount else existingState.totalPages,
                    bookTitle = book.title,
                    bookAuthor = book.author,
                    bookGenre = book.genre,
                    bookSynopsis = book.synopsis,
                    bookCoverUrl = book.coverUrl,
                    bookSourceLabel = book.sourceLabel,
                    bookMirrorUrls = book.mirrorUrls
                )
            )

            DownloadedBookArtifacts(
                bookId = book.id,
                epubFile = epubFile,
                pdfFile = pdfFile,
                parsedChapters = parsedChapters,
                availableFormats = realFormats.distinct(),
                realPageCount = resolvedRealPageCount,
                checksumVerified = checksumVerified,
                usedZLibrary = usedZLibrary
            )
        }
    }

    private fun countPdfPages(pdfFile: File): Int {
        if (!pdfFile.exists() || pdfFile.length() < 10_000L) return 0
        return runCatching {
            android.os.ParcelFileDescriptor.open(pdfFile, android.os.ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                android.graphics.pdf.PdfRenderer(pfd).use { renderer -> renderer.pageCount }
            }
        }.getOrDefault(0)
    }

    private fun extractSelectableParagraphsFromPdfFile(pdfFile: File, bookTitle: String): List<BookChapterContent> {
        if (!pdfFile.exists() || pdfFile.length() < 1024L) return emptyList()
        return runCatching {
            val maxInspectBytes = minOf(pdfFile.length(), 6_000_000L).toInt()
            val buffer = ByteArray(maxInspectBytes)
            FileInputStream(pdfFile).use { input ->
                var offset = 0
                while (offset < maxInspectBytes) {
                    val read = input.read(buffer, offset, maxInspectBytes - offset)
                    if (read <= 0) break
                    offset += read
                }
            }
            extractReadableParagraphsFromPdfBytes(buffer, bookTitle)
        }.getOrDefault(emptyList())
    }

    /**
     * Resuelve enlaces frescos justo al descargar:
     * 1. Binario directo / Gutenberg / Internet Archive.
     * 2. Z-Library eAPI (`zlibrary://book/{id}/{hash}` o búsqueda segura cuando `zLibSession != null`).
     * 3. LibGen (`ads.php?md5=...` rotando entre todos los espejos activos de [SlumCatalogueManager]).
     * 4. Anna's Archive / WeLib / Z-Lib web (usando [ChallengeHtmlCache] o preparando [WebVerificationRequiredException]).
     */
    private fun resolveRealBinaryLinks(
        book: BookUiModel,
        zLibSession: ZLibrarySession?
    ): ResolvedBinaryLinks {
        val epubCandidates = mutableListOf<BinaryDownloadCandidate>()
        val pdfCandidates = mutableListOf<BinaryDownloadCandidate>()
        val fullTextUrls = mutableListOf<String>()
        var pendingVerification: WebVerificationRequiredException? = null
        var actionableRejection: String? = null
        val realMd5 = LibrarySanitizer.normalizeMd5(book.md5Hash)
            ?.takeIf { !it.endsWith("0000") && !it.endsWith("aaaa") }

        val sourceOrder = buildDownloadSourceOrder(book = book, hasZLibSession = zLibSession != null)

        for (step in sourceOrder) {
            if (step != DownloadSourceStep.DIRECT_BINARY && (epubCandidates.isNotEmpty() || pdfCandidates.isNotEmpty())) {
                break
            }
            when (step) {
                DownloadSourceStep.DIRECT_BINARY -> {
                    for (url in book.mirrorUrls) {
                        if (!LibrarySanitizer.isSafeHttpsUrl(url)) continue
                        val cleanPath = url.substringBefore('?').lowercase(Locale.ROOT)
                        val isDirectEpub = (cleanPath.endsWith(".epub") ||
                            cleanPath.endsWith(".epub3.images") ||
                            cleanPath.endsWith(".epub.images") ||
                            cleanPath.endsWith(".epub.noimages")) &&
                            !cleanPath.endsWith("_lcp.epub")
                        when {
                            isDirectEpub -> epubCandidates.add(BinaryDownloadCandidate(url, expectedMd5 = realMd5))
                            cleanPath.endsWith(".pdf") -> pdfCandidates.add(BinaryDownloadCandidate(url, expectedMd5 = realMd5))
                            cleanPath.endsWith("_djvu.txt") -> fullTextUrls.add(url)
                        }
                    }
                }
                DownloadSourceStep.INTERNET_ARCHIVE_EXPLICIT -> {
                    val archiveMetadataUrls = book.mirrorUrls
                        .filter { it.startsWith("https://archive.org/metadata/", ignoreCase = true) }
                        .toMutableList()
                    if (archiveMetadataUrls.isEmpty() && book.id.startsWith("ia_")) {
                        val rawId = book.id.removePrefix("ia_")
                        if (!rawId.contains("_")) archiveMetadataUrls.add("https://archive.org/metadata/$rawId")
                    }
                    for (metaUrl in archiveMetadataUrls) {
                        val parsed = fetchDirectNodesFromArchiveMetadata(metaUrl, book.title)
                        epubCandidates.addAll(parsed.epubCandidates)
                        pdfCandidates.addAll(parsed.pdfCandidates)
                        fullTextUrls.addAll(parsed.fullTextUrls)
                    }
                }
                DownloadSourceStep.ZLIBRARY_EAPI -> {
                    if (zLibSession != null) {
                        actionableRejection = resolveZLibraryEapiLinks(book, zLibSession, epubCandidates, pdfCandidates)
                    }
                }
                DownloadSourceStep.ZLIBRARY_WEB,
                DownloadSourceStep.OTHER_WEB_PROVIDERS -> {
                    val webOutcome = resolveWebProvidersLinks(book, realMd5, epubCandidates, pdfCandidates)
                    if (pendingVerification == null) pendingVerification = webOutcome.first
                    if (actionableRejection == null) actionableRejection = webOutcome.second
                }
                DownloadSourceStep.LIBGEN -> {
                    resolveLibgenLinks(book, realMd5, epubCandidates, pdfCandidates)
                }
                DownloadSourceStep.INTERNET_ARCHIVE_FALLBACK -> {
                    if (pendingVerification == null) {
                        val metaUrl = searchInternetArchiveMetadataUrlByTitle(book.title, book.author)
                        if (metaUrl != null) {
                            val parsed = fetchDirectNodesFromArchiveMetadata(metaUrl, book.title)
                            epubCandidates.addAll(parsed.epubCandidates)
                            pdfCandidates.addAll(parsed.pdfCandidates)
                            fullTextUrls.addAll(parsed.fullTextUrls)
                        }
                    }
                }
            }
        }

        return ResolvedBinaryLinks(
            epubCandidates = epubCandidates.distinctBy { it.url },
            pdfCandidates = pdfCandidates.distinctBy { it.url },
            fullTextUrls = fullTextUrls.distinct(),
            pendingVerification = pendingVerification,
            actionableRejectionMessage = if (epubCandidates.isEmpty() && pdfCandidates.isEmpty()) actionableRejection else null
        )
    }

    private fun resolveZLibraryEapiLinks(
        book: BookUiModel,
        zLibSession: ZLibrarySession,
        epubCandidates: MutableList<BinaryDownloadCandidate>,
        pdfCandidates: MutableList<BinaryDownloadCandidate>
    ): String? {
        val authHeaders = ZLibraryEapiClient.buildAuthHeaders(zLibSession)
        var lastRefusal: String? = null

        fun appendResolution(downloadUrl: String, extension: String?) {
            if (!LibrarySanitizer.isSafeHttpsUrl(downloadUrl)) return
            val ext = extension?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val cleanPath = downloadUrl.substringBefore('?').lowercase(Locale.ROOT)
            val candidate = BinaryDownloadCandidate(
                url = downloadUrl,
                headers = authHeaders,
                isZLibrary = true
            )
            if (ext == "pdf" || cleanPath.endsWith(".pdf")) pdfCandidates.add(candidate)
            else epubCandidates.add(candidate)
        }

        val directZLibPairs = book.mirrorUrls.mapNotNull { ZLibraryEapiClient.parseBookUri(it) }
        for ((bookId, hash) in directZLibPairs) {
            val result = ZLibraryEapiClient.resolveDownloadLink(bookId, hash, zLibSession)
            val resolved = result.getOrNull()
            if (resolved != null) {
                appendResolution(resolved.downloadUrl, resolved.extension)
                if (epubCandidates.isNotEmpty() || pdfCandidates.isNotEmpty()) return null
            } else {
                lastRefusal = result.exceptionOrNull()?.message ?: lastRefusal
            }
        }

        val preferSpanish = book.languageLabel.equals("Español", ignoreCase = true)
        val cleanAuthor = book.author.takeIf { !LibrarySanitizer.isPlaceholderAuthor(it) }?.trim().orEmpty()
        val searchResults = ZLibraryEapiClient.searchBooks(
            query = book.title,
            session = zLibSession,
            preferSpanish = preferSpanish
        )
        val safeMatches = searchResults
            .filter { candidate ->
                isRepositoryCandidateSafeForBook(candidate, book.title, cleanAuthor)
            }
            .sortedWith(
                compareByDescending<BookUiModel> { it.languageLabel.equals(book.languageLabel, ignoreCase = true) }
                    .thenByDescending { it.availableFormats.contains("EPUB") }
            )

        for (match in safeMatches.take(3)) {
            val uriPair = match.mirrorUrls.firstNotNullOfOrNull { ZLibraryEapiClient.parseBookUri(it) } ?: continue
            val result = ZLibraryEapiClient.resolveDownloadLink(uriPair.first, uriPair.second, zLibSession)
            val resolved = result.getOrNull()
            if (resolved != null) {
                appendResolution(resolved.downloadUrl, resolved.extension)
                if (epubCandidates.isNotEmpty() || pdfCandidates.isNotEmpty()) return null
            } else {
                lastRefusal = result.exceptionOrNull()?.message ?: lastRefusal
            }
        }
        return lastRefusal
    }

    private fun resolveLibgenLinks(
        book: BookUiModel,
        realMd5: String?,
        epubCandidates: MutableList<BinaryDownloadCandidate>,
        pdfCandidates: MutableList<BinaryDownloadCandidate>
    ) {
        val activeLibGenMirrors = SlumCatalogueManager.enabledUrls(MirrorService.LIBGEN)
        if (activeLibGenMirrors.isEmpty()) return

        val adsPages = buildList {
            book.mirrorUrls.forEach { url ->
                val lower = url.lowercase(Locale.ROOT)
                if (LibrarySanitizer.isSafeHttpsUrl(url) &&
                    (activeLibGenMirrors.any { mirror -> lower.startsWith(mirror.lowercase(Locale.ROOT)) } ||
                        lower.contains("/ads.php?md5="))
                ) {
                    add(url)
                }
            }
            if (realMd5 != null) {
                activeLibGenMirrors.forEach { mirror ->
                    add("${mirror.trimEnd('/')}/ads.php?md5=$realMd5")
                }
            }
        }.distinct()

        resolveDirectLinksFromAdsPages(adsPages, realMd5, epubCandidates, pdfCandidates)

        if (epubCandidates.isEmpty() && pdfCandidates.isEmpty()) {
            val discovered = discoverLibgenBooksByTitle(book.title, book.author, activeLibGenMirrors)
            val hasSpecificLanguage = book.languageLabel.isNotBlank() &&
                !book.languageLabel.equals("Sin especificar", ignoreCase = true) &&
                !book.languageLabel.equals("Idioma no especificado", ignoreCase = true)
            val prioritized = if (hasSpecificLanguage) {
                discovered.filter { it.languageLabel.equals(book.languageLabel, ignoreCase = true) }
            } else {
                discovered
            }.distinctBy { it.md5Hash.ifBlank { it.id } }
            for (repoBook in prioritized.take(4)) {
                val candMd5 = LibrarySanitizer.normalizeMd5(repoBook.md5Hash) ?: realMd5
                val repoAdsPages = repoBook.mirrorUrls.filter {
                    LibrarySanitizer.isSafeHttpsUrl(it) && it.contains("/ads.php?md5=", ignoreCase = true)
                }
                resolveDirectLinksFromAdsPages(repoAdsPages, candMd5, epubCandidates, pdfCandidates)
                if (epubCandidates.isNotEmpty() || pdfCandidates.isNotEmpty()) break
            }
        }
    }

    private fun resolveDirectLinksFromAdsPages(
        adsPages: List<String>,
        expectedMd5: String?,
        epubCandidates: MutableList<BinaryDownloadCandidate>,
        pdfCandidates: MutableList<BinaryDownloadCandidate>
    ) {
        if (adsPages.isEmpty()) return
        val activeMirrors = SlumCatalogueManager.enabledUrls(MirrorService.LIBGEN)
        val prioritizedPages = adsPages.sortedBy { url ->
            val idx = activeMirrors.indexOfFirst { mirror -> url.startsWith(mirror, ignoreCase = true) }
            if (idx >= 0) idx else activeMirrors.size
        }

        for (attempt in 0 until 2) {
            var hitPoolSaturation = false
            var collectedHosts = 0
            for (adsPageUrl in prioritizedPages) {
                val mirrorOrigin = extractOrigin(adsPageUrl)
                val response = HipatiaHttpClient.executeGet(
                    url = adsPageUrl,
                    connectTimeoutMs = 6000,
                    readTimeoutMs = 12000,
                    maxChars = 180_000,
                    extraHeaders = mirrorOrigin?.let { mapOf("Referer" to "$it/index.php") } ?: emptyMap()
                )
                if (response.statusCode !in 200..299 || response.body.isNullOrBlank()) {
                    mirrorOrigin?.let(SlumCatalogueManager::recordMirrorFailure)
                    if (response.statusCode == 500 || response.statusCode == 503 || response.statusCode == 429) {
                        hitPoolSaturation = true
                    }
                    continue
                }
                if (response.body.contains("max_user_connections", ignoreCase = true)) {
                    mirrorOrigin?.let(SlumCatalogueManager::recordMirrorFailure)
                    hitPoolSaturation = true
                    continue
                }
                mirrorOrigin?.let(SlumCatalogueManager::recordMirrorSuccess)

                val extracted = MirrorCatalogHtmlParser.parseLibgenAdsLinks(response.body, adsPageUrl)
                val before = epubCandidates.size + pdfCandidates.size
                for (foundUrl in extracted) {
                    classifyDirectBinaryUrl(foundUrl, epubCandidates, pdfCandidates, expectedMd5 = expectedMd5)
                }
                if (epubCandidates.size + pdfCandidates.size > before) {
                    collectedHosts++
                    if (collectedHosts >= 2) return
                }
            }
            if (epubCandidates.isNotEmpty() || pdfCandidates.isNotEmpty()) return
            if (!hitPoolSaturation || attempt == 1) break
            runCatching { Thread.sleep(600L) }
        }
    }

    private fun discoverLibgenBooksByTitle(
        title: String,
        author: String,
        activeMirrors: List<String>
    ): List<BookUiModel> {
        val cleanTitle = title.trim()
        if (cleanTitle.isBlank() || activeMirrors.isEmpty()) return emptyList()
        val cleanAuthor = author.takeIf { !LibrarySanitizer.isPlaceholderAuthor(it) }?.trim().orEmpty()
        val titleTokens = ShadowCatalogRepository.extractSearchTokens(cleanTitle)
        val tailQuery = if (titleTokens.size >= 3) titleTokens.takeLast(2).joinToString(" ") else cleanTitle

        val searchQueries = buildList {
            add(cleanTitle)
            if (tailQuery != cleanTitle) add(tailQuery)
            if (cleanAuthor.isNotBlank() && tailQuery != cleanAuthor) add("$tailQuery $cleanAuthor")
        }.distinct()

        val collected = mutableListOf<BookUiModel>()
        for (queryText in searchQueries) {
            val encoded = URLEncoder.encode(queryText, StandardCharsets.UTF_8.name())
            for (mirror in activeMirrors) {
                val baseUrl = mirror.trimEnd('/')
                val response = HipatiaHttpClient.executeGet(
                    url = "$baseUrl/index.php?req=$encoded&res=25&covers=on&filesuns=all",
                    connectTimeoutMs = 6000,
                    readTimeoutMs = 12000,
                    maxChars = 350_000
                )
                if (response.statusCode !in 200..299 || response.body.isNullOrBlank()) {
                    SlumCatalogueManager.recordMirrorFailure(baseUrl)
                    continue
                }
                if (response.body.contains("max_user_connections", ignoreCase = true)) {
                    SlumCatalogueManager.recordMirrorFailure(baseUrl)
                    continue
                }
                SlumCatalogueManager.recordMirrorSuccess(baseUrl)
                val parsed = MirrorCatalogHtmlParser.parseLibgenResults(response.body, baseUrl, activeMirrors)
                val safeMatches = parsed.filter { isRepositoryCandidateSafeForBook(it, cleanTitle, cleanAuthor) }
                collected.addAll(safeMatches)
                if (safeMatches.isNotEmpty() || response.body.contains("tablelibgen", ignoreCase = true)) break
            }
            if (collected.any { it.languageLabel == "Español" && it.availableFormats.contains("EPUB") }) break
        }

        return collected.distinctBy { it.md5Hash.ifBlank { it.id } }
            .sortedWith(
                compareByDescending<BookUiModel> { it.languageLabel == "Español" }
                    .thenByDescending { it.availableFormats.contains("EPUB") }
                    .thenByDescending { it.pages > 0 }
            )
    }

    /**
     * Resuelve enlaces desde Anna's Archive, WeLib o Z-Library web usando [ChallengeHtmlCache]
     * o devolviendo un [WebVerificationRequiredException] si un reto bloquea la petición.
     */
    private fun resolveWebProvidersLinks(
        book: BookUiModel,
        realMd5: String?,
        epubCandidates: MutableList<BinaryDownloadCandidate>,
        pdfCandidates: MutableList<BinaryDownloadCandidate>
    ): Pair<WebVerificationRequiredException?, String?> {
        var firstChallenge: WebVerificationRequiredException? = null
        var firstRefusal: String? = null

        val isWelib = book.id.startsWith("wl_") ||
            book.sourceLabel.equals("WeLib", ignoreCase = true) ||
            book.mirrorUrls.any { it.contains("welib", ignoreCase = true) }

        val isAnnas = book.id.startsWith("aa_") ||
            book.sourceLabel.equals("Anna's Archive", ignoreCase = true) ||
            book.mirrorUrls.any { it.contains("annas", ignoreCase = true) || it.contains("/md5/", ignoreCase = true) }

        val isZlibWeb = book.id.startsWith("zlib_web_") ||
            book.mirrorUrls.any { it.contains("/book/", ignoreCase = true) || it.contains("/dl/", ignoreCase = true) }

        if (isWelib && realMd5 != null) {
            val (welibChallenge, welibRefusal) = resolveWelibBookLinks(book, realMd5, epubCandidates, pdfCandidates)
            if (firstChallenge == null) firstChallenge = welibChallenge
            if (firstRefusal == null) firstRefusal = welibRefusal
        }

        if (epubCandidates.isEmpty() && pdfCandidates.isEmpty() && isAnnas && realMd5 != null) {
            val annasChallenge = resolveAnnasBookLinks(book, realMd5, epubCandidates, pdfCandidates)
            if (firstChallenge == null) firstChallenge = annasChallenge
        }

        if (epubCandidates.isEmpty() && pdfCandidates.isEmpty() && isZlibWeb) {
            val (zlibChallenge, zlibRefusal) = resolveZLibWebBookLinks(book, epubCandidates, pdfCandidates)
            if (firstChallenge == null) firstChallenge = zlibChallenge
            if (firstRefusal == null) firstRefusal = zlibRefusal
        }

        return if (epubCandidates.isEmpty() && pdfCandidates.isEmpty()) {
            firstChallenge to firstRefusal
        } else {
            null to null
        }
    }

    private fun resolveWelibBookLinks(
        book: BookUiModel,
        md5: String,
        epubCandidates: MutableList<BinaryDownloadCandidate>,
        pdfCandidates: MutableList<BinaryDownloadCandidate>
    ): Pair<WebVerificationRequiredException?, String?> {
        val mirrors = SlumCatalogueManager.enabledUrls(MirrorService.WELIB)
        val candidateSlowUrls = buildList {
            book.mirrorUrls.filter { it.contains("/slow_download/", ignoreCase = true) }.forEach(::add)
            mirrors.forEach { mirror -> add("${mirror.trimEnd('/')}/slow_download/$md5/0/0") }
        }.distinct()

        var challengeException: WebVerificationRequiredException? = null
        var refusalMessage: String? = null
        for (slowUrl in candidateSlowUrls) {
            val html = fetchWithCacheOrChallenge(slowUrl)
            if (html.statusCode == 429 && refusalMessage == null) {
                refusalMessage = "WeLib está limitando temporalmente las descargas desde tu IP (HTTP 429). Espera unos minutos e inténtalo de nuevo."
            }
            if (html.isChallenge) {
                if (challengeException == null) {
                    challengeException = WebVerificationRequiredException(
                        targetUrl = slowUrl,
                        providerName = "WeLib",
                        message = "WeLib requiere verificación manual en el navegador para descargar «${book.title}»."
                    )
                }
                continue
            }
            val body = html.body ?: continue
            val directLinks = MirrorCatalogHtmlParser.parseWelibDownloadLinks(body, slowUrl)
            for (link in directLinks) {
                classifyDirectBinaryUrl(link, epubCandidates, pdfCandidates, expectedMd5 = md5)
            }
            if (epubCandidates.isNotEmpty() || pdfCandidates.isNotEmpty()) return null to null
        }
        return challengeException to refusalMessage
    }

    private fun resolveAnnasBookLinks(
        book: BookUiModel,
        md5: String,
        epubCandidates: MutableList<BinaryDownloadCandidate>,
        pdfCandidates: MutableList<BinaryDownloadCandidate>
    ): WebVerificationRequiredException? {
        val mirrors = SlumCatalogueManager.enabledUrls(MirrorService.ANNAS_ARCHIVE)
        val detailUrls = buildList {
            book.mirrorUrls.filter { it.contains("/md5/", ignoreCase = true) && !it.contains("welib", ignoreCase = true) }.forEach(::add)
            mirrors.forEach { mirror -> add("${mirror.trimEnd('/')}/md5/$md5") }
        }.distinct()

        var challengeException: WebVerificationRequiredException? = null
        for (detailUrl in detailUrls) {
            val detailResult = fetchWithCacheOrChallenge(detailUrl)
            if (detailResult.isChallenge) {
                if (challengeException == null) {
                    challengeException = WebVerificationRequiredException(
                        targetUrl = detailUrl,
                        providerName = "Anna's Archive",
                        message = "Anna's Archive requiere verificación manual en el navegador para descargar «${book.title}»."
                    )
                }
                continue
            }
            val detailBody = detailResult.body ?: continue
            val extractedMirrors = MirrorCatalogHtmlParser.parseAnnasDetailMirrors(detailBody, detailUrl)
            val libgenUrls = extractedMirrors.filter { it.contains("ads.php", ignoreCase = true) }
            if (libgenUrls.isNotEmpty()) {
                resolveDirectLinksFromAdsPages(libgenUrls, md5, epubCandidates, pdfCandidates)
                if (epubCandidates.isNotEmpty() || pdfCandidates.isNotEmpty()) return null
            }

            val directOrIpfs = extractedMirrors.filterNot {
                it.contains("/slow_download/", ignoreCase = true) || it.contains("ads.php", ignoreCase = true)
            }
            directOrIpfs.forEach { classifyDirectBinaryUrl(it, epubCandidates, pdfCandidates, expectedMd5 = md5) }
            if (epubCandidates.isNotEmpty() || pdfCandidates.isNotEmpty()) return null

            val slowUrls = extractedMirrors.filter { it.contains("/slow_download/", ignoreCase = true) }
            for (slowUrl in slowUrls) {
                val slowRes = fetchWithCacheOrChallenge(slowUrl)
                if (slowRes.isChallenge) {
                    if (challengeException == null) {
                        challengeException = WebVerificationRequiredException(
                            targetUrl = slowUrl,
                            providerName = "Anna's Archive",
                            message = "Anna's Archive requiere verificación manual para obtener el enlace lento."
                        )
                    }
                    continue
                }
                val directLink = slowRes.body?.let { MirrorCatalogHtmlParser.extractAnnasSlowDownloadLink(it, slowUrl) }
                if (!directLink.isNullOrBlank()) {
                    classifyDirectBinaryUrl(directLink, epubCandidates, pdfCandidates, expectedMd5 = md5)
                    if (epubCandidates.isNotEmpty() || pdfCandidates.isNotEmpty()) return null
                }
            }
        }
        return challengeException
    }

    private fun resolveZLibWebBookLinks(
        book: BookUiModel,
        epubCandidates: MutableList<BinaryDownloadCandidate>,
        pdfCandidates: MutableList<BinaryDownloadCandidate>
    ): Pair<WebVerificationRequiredException?, String?> {
        var challengeException: WebVerificationRequiredException? = null
        var refusalMessage: String? = null
        val dlLinks = mutableListOf<String>()

        for (url in book.mirrorUrls) {
            if (!LibrarySanitizer.isSafeHttpsUrl(url)) continue
            if (url.contains("/dl/", ignoreCase = true)) {
                dlLinks.add(url)
            } else if (url.contains("/book/", ignoreCase = true)) {
                val pageRes = fetchWithCacheOrChallenge(url, useDiamWall = true)
                if (pageRes.isChallenge) {
                    if (challengeException == null) {
                        challengeException = WebVerificationRequiredException(
                            targetUrl = url,
                            providerName = "Z-Library",
                            message = "Z-Library requiere verificación manual en el navegador para descargar «${book.title}»."
                        )
                    }
                    continue
                }
                pageRes.body?.let { html ->
                    if (refusalMessage == null) {
                        refusalMessage = detectZLibraryRefusalMessage(html)
                    }
                    val origin = extractOrigin(url) ?: "https://es.z-lib.gl"
                    dlLinks.addAll(MirrorCatalogHtmlParser.parseZlibraryBookPage(html, origin))
                }
            }
        }

        for (dlUrl in dlLinks.distinct()) {
            var res = HipatiaHttpClient.executeGet(
                url = dlUrl,
                connectTimeoutMs = 6000,
                readTimeoutMs = 10000,
                maxChars = 64_000,
                followRedirects = false
            )
            if (DiamWallSolver.looksLikeChallenge(res.statusCode, res.body.orEmpty()) &&
                DiamWallSolver.solveAndStoreCookies(dlUrl, res.body.orEmpty()) != null
            ) {
                res = HipatiaHttpClient.executeGet(
                    url = dlUrl,
                    connectTimeoutMs = 6000,
                    readTimeoutMs = 10000,
                    maxChars = 64_000,
                    extraHeaders = mapOf("Referer" to dlUrl),
                    followRedirects = false
                )
            }
            if (DiamWallSolver.looksLikeBlock(res.statusCode, res.body.orEmpty())) {
                if (refusalMessage == null) {
                    refusalMessage = "Z-Library bloqueó temporalmente el acceso automático (DiamWall). Prueba otro espejo o conecta tu cuenta en Ajustes."
                }
                continue
            }
            if (isWebChallenge(res)) {
                if (challengeException == null) {
                    challengeException = WebVerificationRequiredException(
                        targetUrl = dlUrl,
                        providerName = "Z-Library",
                        message = "Z-Library requiere verificación manual para descargar «${book.title}»."
                    )
                }
                continue
            }
            if (res.statusCode in 301..308 && !res.locationHeader.isNullOrBlank()) {
                classifyDirectBinaryUrl(res.locationHeader, epubCandidates, pdfCandidates)
                if (epubCandidates.isNotEmpty() || pdfCandidates.isNotEmpty()) return null to null
            } else if (res.statusCode == 200) {
                val lowerBody = res.body.orEmpty().lowercase(Locale.ROOT)
                if (lowerBody.contains("<html")) {
                    if (refusalMessage == null) {
                        refusalMessage = detectZLibraryRefusalMessage(res.body)
                    }
                } else {
                    classifyDirectBinaryUrl(dlUrl, epubCandidates, pdfCandidates)
                    if (epubCandidates.isNotEmpty() || pdfCandidates.isNotEmpty()) return null to null
                }
            }
        }
        return challengeException to refusalMessage
    }

    private data class CachedOrFetchedPage(
        val body: String?,
        val isChallenge: Boolean,
        val statusCode: Int = 200
    )

    private fun fetchWithCacheOrChallenge(
        url: String,
        useDiamWall: Boolean = false
    ): CachedOrFetchedPage {
        val cached = ChallengeHtmlCache.get(url)
        if (cached != null) {
            return CachedOrFetchedPage(body = cached, isChallenge = false, statusCode = 200)
        }
        val response = if (useDiamWall) {
            DiamWallSolver.executeWithDiamWall(
                url = url,
                connectTimeoutMs = 5500,
                readTimeoutMs = 9500,
                maxChars = 400_000
            )
        } else {
            HipatiaHttpClient.executeGet(
                url = url,
                connectTimeoutMs = 5500,
                readTimeoutMs = 9500,
                maxChars = 400_000
            )
        }
        if (useDiamWall && DiamWallSolver.looksLikeBlock(response.statusCode, response.body.orEmpty())) {
            return CachedOrFetchedPage(body = null, isChallenge = false, statusCode = response.statusCode)
        }
        if (isWebChallenge(response)) {
            if (!useDiamWall) {
                val solved = runBlocking { BackgroundChallengeSolver.solve(url) }
                if (BackgroundChallengeSolver.isUsableHtml(solved)) {
                    return CachedOrFetchedPage(body = solved, isChallenge = false, statusCode = 200)
                }
            }
            return CachedOrFetchedPage(body = null, isChallenge = true, statusCode = response.statusCode)
        }
        if (response.statusCode !in 200..299 || response.body.isNullOrBlank()) {
            return CachedOrFetchedPage(body = null, isChallenge = false, statusCode = response.statusCode)
        }
        return CachedOrFetchedPage(body = response.body, isChallenge = false, statusCode = response.statusCode)
    }

    private fun isWebChallenge(response: HttpFetchResult): Boolean {
        if (response.isAntiBotChallenge) return true
        if (HipatiaHttpClient.isCloudflareOrDdosBlock(response.statusCode, response.cfMitigatedHeader, response.body)) {
            return true
        }
        return DiamWallSolver.looksLikeChallenge(response.statusCode, response.body.orEmpty())
    }

    private fun reorderDownloadCandidates(candidates: List<BinaryDownloadCandidate>): List<BinaryDownloadCandidate> {
        val httpsCdn = mutableListOf<BinaryDownloadCandidate>()
        val ipfs = mutableListOf<BinaryDownloadCandidate>()
        for (candidate in candidates.distinctBy { it.url }) {
            val host = runCatching { URI(candidate.url).host.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("")
            if (DEAD_DOWNLOAD_HOSTS.any { dead -> host == dead || host.endsWith(".$dead") }) continue
            if (candidate.url.contains("ipfs", ignoreCase = true) || candidate.url.contains("dweb.link", ignoreCase = true)) {
                ipfs.add(candidate)
            } else {
                httpsCdn.add(candidate)
            }
        }
        return httpsCdn + ipfs
    }

    private fun classifyDirectBinaryUrl(
        foundUrl: String,
        epubCandidates: MutableList<BinaryDownloadCandidate>,
        pdfCandidates: MutableList<BinaryDownloadCandidate>,
        headers: Map<String, String> = emptyMap(),
        expectedMd5: String? = null
    ) {
        if (!LibrarySanitizer.isSafeHttpsUrl(foundUrl)) return
        val cleanPath = foundUrl.substringBefore('?').lowercase(Locale.ROOT)
        val candidate = BinaryDownloadCandidate(url = foundUrl, headers = headers, expectedMd5 = expectedMd5)
        if (cleanPath.endsWith(".pdf")) pdfCandidates.add(candidate)
        else epubCandidates.add(candidate)
    }

    private fun fetchDirectNodesFromArchiveMetadata(
        metadataUrl: String,
        targetBookTitle: String = ""
    ): ResolvedBinaryLinks {
        val response = HipatiaHttpClient.executeGet(
            url = metadataUrl,
            connectTimeoutMs = 6000,
            readTimeoutMs = 12000,
            maxChars = 2_500_000
        )
        val jsonText = response.takeIf { it.statusCode in 200..299 }?.body ?: return ResolvedBinaryLinks()

        return runCatching {
            val root = JSONObject(jsonText)
            if (root.optJSONObject("metadata")?.optString("access-restricted-item", "") == "true") {
                return ResolvedBinaryLinks()
            }
            val hosts = listOf(root.optString("d1", ""), root.optString("d2", ""), root.optString("server", ""))
                .map { it.trim().lowercase(Locale.ROOT) }
                .filter { host ->
                    host.isNotBlank() &&
                        !host.startsWith("dn72") &&
                        (host == "archive.org" || host.endsWith(".archive.org"))
                }
                .distinct()
            val dir = root.optString("dir", "").trim()
            val files = root.optJSONArray("files") ?: return ResolvedBinaryLinks()
            if (hosts.isEmpty() || dir.isBlank()) return ResolvedBinaryLinks()

            data class ArchiveFileCandidate(val path: String, val isOriginal: Boolean)
            val epubFiles = mutableListOf<ArchiveFileCandidate>()
            val pdfFiles = mutableListOf<ArchiveFileCandidate>()
            val txtFiles = mutableListOf<ArchiveFileCandidate>()

            for (i in 0 until files.length()) {
                val f = files.optJSONObject(i) ?: continue
                if (f.optString("private", "").equals("true", ignoreCase = true)) continue
                val name = f.optString("name", "").trim()
                val format = f.optString("format", "").uppercase(Locale.ROOT)
                val source = f.optString("source", "").lowercase(Locale.ROOT)
                val size = f.optLong("size", 0L)
                val leafName = name.substringAfterLast('/')
                if (name.isBlank() || name.startsWith(".") || name.contains("__MACOSX/", true) ||
                    leafName.isBlank() || format.contains("ENCRYPTED") || leafName.endsWith("_lcp.epub", true)
                ) continue

                val isOriginal = source == "original"
                when {
                    leafName.endsWith(".epub", true) && size in 5_000L..MAX_BINARY_DOWNLOAD_BYTES -> epubFiles.add(ArchiveFileCandidate(name, isOriginal))
                    leafName.endsWith(".pdf", true) && size in 15_000L..MAX_BINARY_DOWNLOAD_BYTES -> pdfFiles.add(ArchiveFileCandidate(name, isOriginal))
                    leafName.endsWith("_djvu.txt", true) && size in 10_000L..12_000_000L -> txtFiles.add(ArchiveFileCandidate(name, isOriginal))
                }
            }

            val normTarget = ShadowCatalogRepository.normalizeForMatch(targetBookTitle)
            val targetTokens = ShadowCatalogRepository.extractSearchTokens(targetBookTitle)

            fun sortCandidates(candidates: List<ArchiveFileCandidate>): List<String> {
                if (candidates.size <= 1) return candidates.map { it.path }
                val scored = candidates.map { item ->
                    val normFile = ShadowCatalogRepository.normalizeForMatch(item.path.substringAfterLast('/').substringBeforeLast('.'))
                    val exact = if (normTarget.isNotBlank() && (normFile.contains(normTarget) || normTarget.contains(normFile))) 12 else 0
                    val hits = targetTokens.count { normFile.contains(it) } * 3
                    item.path to (exact + hits + if (item.isOriginal) 4 else 0)
                }
                val best = scored.filter { it.second > 0 }.sortedByDescending { it.second }.map { it.first }
                return best.ifEmpty { candidates.sortedByDescending { it.isOriginal }.map { it.path } }
            }

            fun buildDirectUrls(candidates: List<ArchiveFileCandidate>): List<String> {
                return buildList {
                    for (fileName in sortCandidates(candidates)) {
                        val rel = if (dir.startsWith("/")) "$dir/${fileName.trimStart('/')}" else "/$dir/${fileName.trimStart('/')}"
                        for (host in hosts) {
                            runCatching { URI("https", null, host, -1, rel, null, null).toASCIIString() }
                                .getOrNull()
                                ?.takeIf { LibrarySanitizer.isSafeHttpsUrl(it) }
                                ?.let(::add)
                        }
                    }
                }
            }

            ResolvedBinaryLinks(
                epubCandidates = buildDirectUrls(epubFiles).map { BinaryDownloadCandidate(it) },
                pdfCandidates = buildDirectUrls(pdfFiles).map { BinaryDownloadCandidate(it) },
                fullTextUrls = buildDirectUrls(txtFiles)
            )
        }.getOrDefault(ResolvedBinaryLinks())
    }

    private fun searchInternetArchiveMetadataUrlByTitle(title: String, author: String): String? {
        val cleanTitle = title.replace(Regex("[\"&|!(){}\\[\\]^~*?:\\\\/]"), " ").trim()
        if (cleanTitle.isBlank()) return null
        val cleanAuthor = author.takeIf { !LibrarySanitizer.isPlaceholderAuthor(it) }
            ?.replace(Regex("[\"&|!(){}\\[\\]^~*?:\\\\/]"), " ")?.trim().orEmpty()

        val searchQueries = listOfNotNull(
            cleanAuthor.takeIf { it.isNotBlank() }?.let { "$cleanTitle $it" },
            cleanTitle
        ).distinct()

        for (queryText in searchQueries) {
            val lucene = ShadowCatalogRepository.buildInternetArchiveLuceneQuery(queryText, spanishOnly = false, fastDiscoveryMode = false)
            if (lucene.isBlank()) continue
            val encoded = URLEncoder.encode(lucene, StandardCharsets.UTF_8.name())
            val res = HipatiaHttpClient.executeGet(
                url = "https://archive.org/advancedsearch.php?q=$encoded&fl[]=identifier,title,creator,subject,description,collection&rows=10&output=json",
                connectTimeoutMs = 6000,
                readTimeoutMs = 12000,
                maxChars = 120_000
            )
            val json = res.takeIf { it.statusCode in 200..299 }?.body ?: continue
            val matchedUrl = runCatching {
                val docs = JSONObject(json).optJSONObject("response")?.optJSONArray("docs") ?: return@runCatching null
                for (i in 0 until docs.length()) {
                    val doc = docs.optJSONObject(i) ?: continue
                    val id = doc.optString("identifier", "").trim()
                    val docTitle = doc.optString("title", "").trim()
                    if (id.isBlank() || docTitle.isBlank()) continue
                    val rawCreator = doc.opt("creator")
                    val docCreator = if (rawCreator is JSONArray) rawCreator.optString(0, "").trim() else doc.optString("creator", "").trim()
                    val (cleanedTitle, cleanedAuthor) = ShadowCatalogRepository.cleanRawArchiveTitleAndAuthor(docTitle, docCreator)
                    val candidate = LibrarySanitizer.normalizeShadowBook(
                        id = "ia_$id",
                        rawTitle = cleanedTitle,
                        rawAuthor = cleanedAuthor ?: docCreator,
                        rawGenre = null,
                        rawSynopsis = null,
                        rawPages = null,
                        rawFormats = listOf("EPUB", "PDF")
                    )
                    if (isArchiveCandidateSafeForBook(candidate, cleanTitle, cleanAuthor, docTitle)) {
                        return@runCatching "https://archive.org/metadata/$id"
                    }
                }
                null
            }.getOrNull()
            if (matchedUrl != null) return matchedUrl
        }
        return null
    }

    /**
     * Descarga un fichero binario real verificando la firma mágica (`PK` o `%PDF-`), rotando espejos
     * ante errores 429/5xx y timeouts, y comprobando MD5 opcional cuando está disponible.
     *
     * @return Par `(descargaValida, checksumVerificado)`.
     */
    private fun downloadBinaryFromCandidateUrls(
        candidates: List<BinaryDownloadCandidate>,
        targetFile: File,
        expectedFormat: String? = null
    ): BinaryDownloadOutcome {
        for (attempt in 0 until 2) {
            var sawTransientError = false
            for (candidate in candidates) {
                if (!LibrarySanitizer.isSafeHttpsUrl(candidate.url)) continue
                var transientThisMirror = false
                val ok = try {
                    HipatiaHttpClient.executeBinaryStream(
                        url = candidate.url,
                        connectTimeoutMs = 7000,
                        readTimeoutMs = 22000,
                        extraHeaders = candidate.headers
                    ).use { response ->
                        if (response.code == 429 || response.code in 500..504) {
                            transientThisMirror = true
                            return@use false
                        }
                        if (!response.isSuccessful) return@use false
                        val contentType = response.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
                        if (contentType.contains("text/html")) return@use false
                        val body = response.body ?: return@use false

                        val headerProbe = ByteArray(16)
                        var headerProbeLen = 0
                        body.byteStream().use { input ->
                            FileOutputStream(targetFile).use { output ->
                                val buffer = ByteArray(8192)
                                var totalBytes = 0L
                                var read: Int
                                while (input.read(buffer).also { read = it } != -1) {
                                    if (headerProbeLen < headerProbe.size) {
                                        val copyCount = minOf(read, headerProbe.size - headerProbeLen)
                                        System.arraycopy(buffer, 0, headerProbe, headerProbeLen, copyCount)
                                        headerProbeLen += copyCount
                                    }
                                    totalBytes += read
                                    if (totalBytes > MAX_BINARY_DOWNLOAD_BYTES) return@use false
                                    output.write(buffer, 0, read)
                                }
                                totalBytes > 5_000L && isValidEpubOrPdfHeader(headerProbe, headerProbeLen)
                            }
                        }
                    }
                } catch (_: IOException) {
                    transientThisMirror = true
                    false
                } catch (_: Exception) {
                    false
                }

                if (transientThisMirror) sawTransientError = true
                if (ok) {
                    val structureValid = when (expectedFormat?.uppercase(Locale.ROOT)) {
                        "PDF" -> isPdfFile(targetFile)
                        "EPUB" -> isPdfFile(targetFile) || isValidEpubArchive(targetFile)
                        else -> isPdfFile(targetFile) || isValidEpubArchive(targetFile)
                    }
                    if (structureValid && verifyFileMd5(targetFile, candidate.expectedMd5)) {
                        return BinaryDownloadOutcome(
                            downloaded = true,
                            checksumVerified = true,
                            usedZLibrary = candidate.isZLibrary
                        )
                    }
                }
                if (targetFile.exists()) targetFile.delete()
            }
            if (!sawTransientError || attempt == 1) break
            runCatching { Thread.sleep(800L) }
        }
        return BinaryDownloadOutcome(downloaded = false, checksumVerified = false)
    }

    private fun downloadPlainTextFromCandidateUrls(urls: List<String>): String? {
        for (url in urls) {
            if (!LibrarySanitizer.isSafeHttpsUrl(url)) continue
            val response = HipatiaHttpClient.executeGet(url, connectTimeoutMs = 6000, readTimeoutMs = 12000, maxChars = 1_500_000)
            val text = response.takeIf { it.statusCode in 200..299 }?.body
            if (!text.isNullOrBlank() &&
                text.length > 2_000 &&
                !text.trimStart().startsWith("<!DOCTYPE", ignoreCase = true) &&
                !isCorruptOcrText(text)
            ) {
                return text
            }
        }
        return null
    }

    suspend fun exportBookToUri(
        book: BookUiModel,
        format: String,
        targetUri: Uri
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val artifacts = ensureBookDownloaded(book).getOrThrow()
            val normalizedFormat = format.trim().uppercase(Locale.ROOT)
            val sourceFile = if (normalizedFormat == "PDF" || !artifacts.epubFile.exists()) {
                artifacts.pdfFile
            } else {
                artifacts.epubFile
            }
            appContext.contentResolver.openOutputStream(targetUri)?.use { outStream ->
                FileInputStream(sourceFile).use { inStream -> inStream.copyTo(outStream) }
            } ?: throw IllegalStateException("No se pudo abrir el destino seleccionado para exportar.")
            "Archivo original de «${book.title}» (${if (sourceFile == artifacts.pdfFile) "PDF" else "EPUB"}) exportado correctamente."
        }
    }

    fun loadReaderState(bookId: String): ReaderBookState {
        return loadReaderStateOrNull(bookId) ?: ReaderBookState(bookId = bookId)
    }

    fun loadReaderStateOrNull(bookId: String): ReaderBookState? {
        val safeId = LibrarySanitizer.sanitizeFileName(bookId)
        val file = File(stateDir, "$safeId.json")
        if (!file.exists()) return null

        return runCatching {
            val root = JSONObject(file.readText(StandardCharsets.UTF_8))
            readerStateFromJson(bookId, root)
        }.getOrNull()
    }

    fun saveReaderState(state: ReaderBookState) {
        val safeId = LibrarySanitizer.sanitizeFileName(state.bookId)
        val file = File(stateDir, "$safeId.json")
        runCatching {
            val existing = if (file.exists()) loadReaderState(state.bookId) else null
            val root = readerStateToJson(state, existing)
            file.writeText(root.toString(2), StandardCharsets.UTF_8)
        }
    }

    private fun extractOrigin(url: String): String? {
        return runCatching {
            val uri = URI(url)
            if (!uri.scheme.isNullOrBlank() && !uri.host.isNullOrBlank()) {
                val port = if (uri.port > 0) ":${uri.port}" else ""
                "${uri.scheme}://${uri.host}$port"
            } else null
        }.getOrNull()
    }

    private fun generateLocalPdfDocument(book: BookUiModel, targetPdfFile: File) {
        val pdfDocument = PdfDocument()
        val marginLeft = 54f
        val maxTextWidthPx = 487f
        val contentTopY = 94f
        val maxContentHeightPx = 668f
        val bodyLineHeightPx = 16.5f
        val titleLineHeightPx = 21f

        val bgPaint = Paint().apply { color = Color.rgb(252, 248, 240); style = Paint.Style.FILL }
        val borderPaint = Paint().apply { color = Color.rgb(168, 134, 96); style = Paint.Style.STROKE; strokeWidth = 1f }
        val dividerPaint = Paint().apply { color = Color.rgb(214, 194, 168); style = Paint.Style.STROKE; strokeWidth = 0.8f }
        val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(112, 74, 38)
            textSize = 10f
            typeface = Typeface.create(Typeface.SERIF, Typeface.ITALIC)
        }
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(42, 28, 16)
            textSize = 14.5f
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
        }
        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(36, 28, 20)
            textSize = 11.5f
            typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
        }

        val plannedPages = planFlowPdfPages(
            chapters = book.chapters,
            fallbackTitle = book.title,
            wrapLine = { text, isTitle -> wrapTextToWidth(text, if (isTitle) titlePaint else bodyPaint, maxTextWidthPx) },
            maxContentHeightPx = maxContentHeightPx,
            bodyLineHeightPx = bodyLineHeightPx,
            titleLineHeightPx = titleLineHeightPx
        )

        val runningHeaderText = fitSingleLineToWidth("${book.title} · ${book.author}", headerPaint, maxTextWidthPx)

        try {
            plannedPages.forEach { pageData ->
                val pageInfo = PdfDocument.PageInfo.Builder(595, 842, pageData.pageNumber).create()
                val page = pdfDocument.startPage(pageInfo)
                val canvas: Canvas = page.canvas

                canvas.drawRect(0f, 0f, 595f, 842f, bgPaint)
                canvas.drawRect(34f, 34f, 561f, 808f, borderPaint)
                canvas.drawText(runningHeaderText, marginLeft, 60f, headerPaint)
                canvas.drawLine(marginLeft, 70f, marginLeft + maxTextWidthPx, 70f, dividerPaint)

                var currentY = contentTopY
                pageData.lines.forEach { line ->
                    val paint = if (line.isChapterTitle) titlePaint else bodyPaint
                    val lineStep = if (line.isChapterTitle) titleLineHeightPx else bodyLineHeightPx
                    canvas.drawText(line.text, marginLeft, currentY, paint)
                    currentY += lineStep + line.spaceAfterPx
                }

                canvas.drawLine(marginLeft, 778f, marginLeft + maxTextWidthPx, 778f, dividerPaint)
                canvas.drawText("Hipatia · Página ${pageData.pageNumber} de ${plannedPages.size}", marginLeft, 796f, headerPaint)
                pdfDocument.finishPage(page)
            }

            FileOutputStream(targetPdfFile).use { out -> pdfDocument.writeTo(out) }
        } finally {
            pdfDocument.close()
        }
    }

    private fun fitSingleLineToWidth(text: String, paint: Paint, maxWidthPx: Float): String {
        val clean = text.replace(Regex("\\s+"), " ").trim()
        if (paint.measureText(clean) <= maxWidthPx) return clean
        var end = clean.length
        while (end > 4 && paint.measureText("${clean.substring(0, end)}…") > maxWidthPx) end--
        return "${clean.substring(0, end).trimEnd()}…"
    }

    private fun wrapTextToWidth(text: String, paint: Paint, maxWidthPx: Float = 487f): List<String> {
        val words = text.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return emptyList()
        val lines = mutableListOf<String>()
        var currentLine = StringBuilder()

        fun flushOversizedWord(word: String) {
            var remaining = word
            while (remaining.isNotEmpty()) {
                var takeCount = remaining.length
                while (takeCount > 1 && paint.measureText(remaining.substring(0, takeCount)) > maxWidthPx) takeCount--
                val chunk = remaining.substring(0, takeCount)
                remaining = remaining.substring(takeCount)
                if (remaining.isNotEmpty()) lines.add(chunk) else currentLine = StringBuilder(chunk)
            }
        }

        for (word in words) {
            val candidate = if (currentLine.isEmpty()) word else "$currentLine $word"
            if (paint.measureText(candidate) <= maxWidthPx) {
                currentLine = StringBuilder(candidate)
            } else {
                if (currentLine.isNotEmpty()) {
                    lines.add(currentLine.toString())
                    currentLine = StringBuilder()
                }
                if (paint.measureText(word) <= maxWidthPx) currentLine = StringBuilder(word)
                else flushOversizedWord(word)
            }
        }
        if (currentLine.isNotEmpty()) lines.add(currentLine.toString())
        return lines
    }
}
