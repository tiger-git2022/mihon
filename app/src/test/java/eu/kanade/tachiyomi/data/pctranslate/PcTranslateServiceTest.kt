package eu.kanade.tachiyomi.data.pctranslate

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga

class PcTranslateServiceTest {

    @Test
    fun `uses positive E-Hentai gid for single-chapter E-Hentai galleries and negative gid otherwise`() {
        val ehManga = Manga.create().copy(
            id = 1L,
            source = 100L,
            url = "/g/3217515/abcdef0123/",
            title = "[サークル] テスト作品",
        )
        val ehChapter = Chapter.create().copy(id = 10L, url = "/g/3217515/abcdef0123/", name = "Chapter")
        assertEquals(3_217_515L, PcTranslateService.computeProtocolGid(ehManga, ehChapter, totalChaptersOfManga = 1))

        val pandaManga = Manga.create().copy(
            id = 2L,
            source = 200L,
            url = "98765",
            title = "[ミルクレープ (チビゴン)] テスト",
        )
        val pandaChapter = Chapter.create().copy(id = 20L, url = "/archive/98765", name = "Chapter")
        val negGid = PcTranslateService.computeProtocolGid(pandaManga, pandaChapter, totalChaptersOfManga = 1)
        assertTrue(negGid <= -2_000_000_000L)
        assertEquals(negGid, PcTranslateService.computeProtocolGid(pandaManga, pandaChapter, totalChaptersOfManga = 1))
    }

    @Test
    fun `formats display title and generates ComicInfo xml with Series and Web`() {
        assertEquals(
            "[作者] 单本标题",
            PcTranslateService.buildDisplayTitle("[作者] 单本标题", "Chapter", totalChaptersOfManga = 1),
        )
        assertEquals(
            "连载作品 - 第2话",
            PcTranslateService.buildDisplayTitle("连载作品", "第2话", totalChaptersOfManga = 5),
        )

        val manga = Manga.create().copy(
            title = "[サークル] タイトル & <特装>",
            author = "作者A",
            url = "/g/123456/0123456789/",
        )
        val chapter = Chapter.create().copy(name = "Chapter", url = "/g/123456/0123456789/")
        val xml = String(PcTranslateService.buildComicInfoXml(manga, chapter, 28, null), Charsets.UTF_8)
        assertTrue(xml.contains("<Series>[サークル] タイトル &amp; &lt;特装&gt;</Series>"))
        assertTrue(xml.contains("<PageCount>28</PageCount>"))
        assertTrue(xml.contains("<Web>https://e-hentai.org/g/123456/0123456789/</Web>"))
    }

    @Test
    fun `orders batch chapters in ascending reading order`() {
        val ch3 = Chapter.create().copy(id = 3L, chapterNumber = 3.0, sourceOrder = 0L, name = "Ch 3")
        val ch1 = Chapter.create().copy(id = 1L, chapterNumber = 1.0, sourceOrder = 2L, name = "Ch 1")
        val ch2 = Chapter.create().copy(id = 2L, chapterNumber = 2.0, sourceOrder = 1L, name = "Ch 2")
        val extra = Chapter.create().copy(id = 4L, chapterNumber = -1.0, sourceOrder = 0L, name = "Extra")
        val ordered = PcTranslateService.orderChaptersForBatchSend(listOf(ch3, extra, ch1, ch2))
        assertEquals(listOf(1L, 2L, 3L, 4L), ordered.map { it.id })
    }
}
