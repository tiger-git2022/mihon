package eu.kanade.tachiyomi.data.preview

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PandaChaikaPreviewsTest {

    @Test
    fun `parses start and thumbnail urls and extension compressedSize fragment`() {
        val start = PandaChaikaPreviews.startUrl(42L, 99L)
        assertEquals(PandaChaikaPreviews.StartRef(42L, 99L), PandaChaikaPreviews.parseStartUrl(start))

        val thumb = PandaChaikaPreviews.thumbUrl(7L, 42L, 99L, 3)
        assertEquals(PandaChaikaPreviews.ThumbRef(7L, 42L, 99L, 3), PandaChaikaPreviews.parseThumbUrl(thumb))

        val extPageUrl =
            """https://127.0.0.1/#{"url":"https://panda.chaika.moe/archive/1/download/","name":"01.png","offset":0,"compressedSize":2516582,"method":8}"""
        val size = PandaChaikaPreviews.parseFragmentCompressedSize(extPageUrl)
        assertEquals(2_516_582L, size)
        assertEquals(true, size!! > PandaChaikaPreviews.MAX_AUTO_PAGE_BYTES)
    }

    @Test
    fun `indexes and reads local zip entries in case-insensitive name order`() {
        val tempZip = File.createTempFile("panda_preview_test", ".cbz")
        try {
            val payloadA = byteArrayOf(1, 2, 3, 4, 5)
            val payloadB = byteArrayOf(9, 8, 7, 6)
            ZipOutputStream(FileOutputStream(tempZip)).use { zos ->
                zos.putNextEntry(ZipEntry("002.jpg"))
                zos.write(payloadB)
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("ComicInfo.xml"))
                zos.write("<ComicInfo/>".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("001.png"))
                zos.write(payloadA)
                zos.closeEntry()
            }
            FileInputStream(tempZip).use { fis ->
                val index = PandaChaikaZip.indexLocal(fis.channel)
                assertNotNull(index)
                assertEquals(listOf("001.png", "002.jpg"), index!!.pages.map { it.name })
                assertArrayEquals(payloadA, PandaChaikaZip.readLocal(fis.channel, index.pages[0]))
                assertArrayEquals(payloadB, PandaChaikaZip.readLocal(fis.channel, index.pages[1]))
            }
        } finally {
            tempZip.delete()
        }
    }
}
