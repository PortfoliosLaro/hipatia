package com.uncamporojo.hipatia.data.local

import com.uncamporojo.hipatia.data.local.EpubBookParser.writeValidEpubStream
import com.uncamporojo.hipatia.ui.model.BookChapterContent
import com.uncamporojo.hipatia.ui.model.BookUiModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LocalStorageValidationTest {

    @Test
    fun isValidEpubOrPdfHeader_enforcesFourByteZipAndFiveBytePdfSignatures() {
        val validZipHeader = byteArrayOf(0x50, 0x4B, 0x03, 0x04)
        val weakTwoBytePk = byteArrayOf(0x50, 0x4B, 0x00, 0x00)
        val validPdfHeader = "%PDF-".toByteArray(StandardCharsets.US_ASCII)
        val incompletePdfHeader = "%PDF".toByteArray(StandardCharsets.US_ASCII)
        val htmlPayload = "<html><body>Error</body></html>".toByteArray(StandardCharsets.UTF_8)

        assertTrue(LocalBookStorageManager.isValidEpubOrPdfHeader(validZipHeader, validZipHeader.size))
        assertFalse(LocalBookStorageManager.isValidEpubOrPdfHeader(weakTwoBytePk, weakTwoBytePk.size))
        assertTrue(LocalBookStorageManager.isValidEpubOrPdfHeader(validPdfHeader, validPdfHeader.size))
        assertFalse(LocalBookStorageManager.isValidEpubOrPdfHeader(incompletePdfHeader, incompletePdfHeader.size))
        assertFalse(LocalBookStorageManager.isValidEpubOrPdfHeader(htmlPayload, htmlPayload.size))
        assertFalse(LocalBookStorageManager.isValidEpubOrPdfHeader(byteArrayOf(0x50, 0x4B, 0x03), 3))
    }

    @Test
    fun isValidEpubArchive_requiresContainerOrOpfInsideZip() {
        val validEpub = Files.createTempFile("hipatia_valid_", ".epub").toFile()
        val nonEpubZip = Files.createTempFile("hipatia_plain_", ".zip").toFile()
        val fakeTextFile = Files.createTempFile("hipatia_fake_", ".epub").toFile()
        try {
            val book = BookUiModel(
                id = "test_book",
                title = "Prueba",
                author = "Autor",
                genre = "Novela",
                synopsis = "Sinopsis de prueba suficientemente larga para validación.",
                pages = 10,
                chapters = listOf(BookChapterContent("c1", "Cap 1", listOf("Contenido de prueba.")))
            )
            FileOutputStream(validEpub).use { out -> writeValidEpubStream(book, out) }
            assertTrue(LocalBookStorageManager.isValidEpubArchive(validEpub))

            ZipOutputStream(FileOutputStream(nonEpubZip)).use { zip ->
                zip.putNextEntry(ZipEntry("readme.txt"))
                zip.write("A".repeat(256).toByteArray(StandardCharsets.UTF_8))
                zip.closeEntry()
            }
            assertFalse(LocalBookStorageManager.isValidEpubArchive(nonEpubZip))

            fakeTextFile.writeText("<html>not a zip archive at all</html>".repeat(10))
            assertFalse(LocalBookStorageManager.isValidEpubArchive(fakeTextFile))
        } finally {
            validEpub.delete()
            nonEpubZip.delete()
            fakeTextFile.delete()
        }
    }

    @Test
    fun verifyFileMd5_checksRealDigestAndAllowsMissingOrPlaceholderMd5() {
        val tempFile = Files.createTempFile("hipatia_md5_", ".bin").toFile()
        try {
            val content = "Contenido determinista para verificar MD5 en Hipatia".toByteArray(StandardCharsets.UTF_8)
            tempFile.writeBytes(content)

            val realMd5 = MessageDigest.getInstance("MD5")
                .digest(content)
                .joinToString("") { "%02x".format(it) }

            assertTrue(LocalBookStorageManager.verifyFileMd5(tempFile, realMd5.uppercase()))
            assertFalse(LocalBookStorageManager.verifyFileMd5(tempFile, "0123456789abcdef0123456789abcdef"))
            assertTrue(LocalBookStorageManager.verifyFileMd5(tempFile, "11112222333344445555666677770000"))
            assertTrue(LocalBookStorageManager.verifyFileMd5(tempFile, "1111222233334444555566667777aaaa"))
            assertTrue(LocalBookStorageManager.verifyFileMd5(tempFile, null))
            assertFalse(LocalBookStorageManager.verifyFileMd5(File(tempFile.parentFile, "missing_12345.bin"), realMd5))
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun detectZLibraryRefusalMessage_identifiesIpLimitAndSignInPrompts() {
        val ipLimitMsg = LocalBookStorageManager.detectZLibraryRefusalMessage(
            "<div class='alert'>Too many downloads from your IP address today.</div>"
        )
        assertNotNull(ipLimitMsg)
        assertTrue(ipLimitMsg!!.contains("límite diario"))

        val signInMsg = LocalBookStorageManager.detectZLibraryRefusalMessage(
            "<p>Please sign in to your account to download this book.</p>"
        )
        assertNotNull(signInMsg)
        assertTrue(signInMsg!!.contains("iniciar sesión"))

        assertNull(LocalBookStorageManager.detectZLibraryRefusalMessage("<html><body>Normal page</body></html>"))
    }

    @Test
    fun buildDownloadSourceOrder_prioritizesZLibraryAndKeepsInternetArchiveAsFallback() {
        val zLibEapiBook = BookUiModel(
            id = "zlib-12345-abcdef",
            title = "El gigante enterrado",
            author = "Kazuo Ishiguro",
            genre = "Catálogo Z-Library",
            synopsis = "Edición de prueba en Z-Library.",
            pages = 350,
            mirrorUrls = listOf("zlibrary://book/12345/abcdef")
        )
        val eapiOrder = LocalBookStorageManager.buildDownloadSourceOrder(zLibEapiBook, hasZLibSession = true)
        assertTrue(eapiOrder.indexOf(DownloadSourceStep.ZLIBRARY_EAPI) < eapiOrder.indexOf(DownloadSourceStep.INTERNET_ARCHIVE_FALLBACK))
        assertFalse(eapiOrder.contains(DownloadSourceStep.INTERNET_ARCHIVE_EXPLICIT))
        assertEquals(DownloadSourceStep.INTERNET_ARCHIVE_FALLBACK, eapiOrder.last())

        val zLibWebBook = BookUiModel(
            id = "zlib_web_999",
            title = "El gigante enterrado",
            author = "Kazuo Ishiguro",
            genre = "Catálogo Z-Library",
            synopsis = "Edición web de prueba en Z-Library.",
            pages = 350,
            mirrorUrls = listOf("https://z-lib.gl/book/999/abc/el-gigante-enterrado.html")
        )
        val webOrder = LocalBookStorageManager.buildDownloadSourceOrder(zLibWebBook, hasZLibSession = false)
        assertTrue(webOrder.indexOf(DownloadSourceStep.ZLIBRARY_WEB) < webOrder.indexOf(DownloadSourceStep.LIBGEN))
        assertTrue(webOrder.indexOf(DownloadSourceStep.ZLIBRARY_WEB) < webOrder.indexOf(DownloadSourceStep.INTERNET_ARCHIVE_FALLBACK))
        assertFalse(webOrder.contains(DownloadSourceStep.OTHER_WEB_PROVIDERS))

        val archiveBook = BookUiModel(
            id = "ia_elgiganteenterrado",
            title = "El gigante enterrado",
            author = "Kazuo Ishiguro",
            genre = "Internet Archive",
            synopsis = "Edición de Internet Archive.",
            pages = 350,
            mirrorUrls = listOf("https://archive.org/metadata/elgiganteenterrado")
        )
        val archiveOrder = LocalBookStorageManager.buildDownloadSourceOrder(archiveBook, hasZLibSession = true)
        assertTrue(archiveOrder.indexOf(DownloadSourceStep.INTERNET_ARCHIVE_EXPLICIT) < archiveOrder.indexOf(DownloadSourceStep.ZLIBRARY_EAPI))
        assertFalse(archiveOrder.contains(DownloadSourceStep.INTERNET_ARCHIVE_FALLBACK))

        val libgenBook = BookUiModel(
            id = "lg_11223344",
            title = "El gigante enterrado",
            author = "Kazuo Ishiguro",
            genre = "LibGen",
            synopsis = "Edición de LibGen.",
            pages = 350,
            sourceLabel = "LibGen",
            mirrorUrls = listOf("https://libgen.li/ads.php?md5=11223344556677889900aabbccddeeff")
        )
        val libgenOrder = LocalBookStorageManager.buildDownloadSourceOrder(libgenBook, hasZLibSession = true)
        assertTrue(libgenOrder.indexOf(DownloadSourceStep.LIBGEN) < libgenOrder.indexOf(DownloadSourceStep.ZLIBRARY_EAPI))
        assertTrue(libgenOrder.indexOf(DownloadSourceStep.LIBGEN) < libgenOrder.indexOf(DownloadSourceStep.INTERNET_ARCHIVE_FALLBACK))

        val welibBook = BookUiModel(
            id = "wl_aabbccdd",
            title = "El gigante enterrado",
            author = "Kazuo Ishiguro",
            genre = "WeLib",
            synopsis = "Edición de WeLib.",
            pages = 350,
            sourceLabel = "WeLib",
            mirrorUrls = listOf("https://welib.org/md5/11223344556677889900aabbccdd0011")
        )
        val welibOrder = LocalBookStorageManager.buildDownloadSourceOrder(welibBook, hasZLibSession = true)
        assertTrue(welibOrder.indexOf(DownloadSourceStep.OTHER_WEB_PROVIDERS) < welibOrder.indexOf(DownloadSourceStep.ZLIBRARY_EAPI))
        assertTrue(welibOrder.indexOf(DownloadSourceStep.OTHER_WEB_PROVIDERS) < welibOrder.indexOf(DownloadSourceStep.LIBGEN))
        assertTrue(welibOrder.indexOf(DownloadSourceStep.OTHER_WEB_PROVIDERS) < welibOrder.indexOf(DownloadSourceStep.INTERNET_ARCHIVE_FALLBACK))

        val webWithSessionOrder = LocalBookStorageManager.buildDownloadSourceOrder(zLibWebBook, hasZLibSession = true)
        assertTrue(webWithSessionOrder.indexOf(DownloadSourceStep.ZLIBRARY_WEB) < webWithSessionOrder.indexOf(DownloadSourceStep.ZLIBRARY_EAPI))
    }
}
