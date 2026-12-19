package eu.kanade.tachiyomi.data.pandachaika

import eu.kanade.tachiyomi.source.model.FilterList
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PandaChaikaSupportTest {

    @Test
    fun `promotes Japanese title from description and preserves romanized title`() {
        val desc = "Uploader: Someone\n\nJapanese Title: [ミルクレープ (チビゴン)] 地味少女×僕は彼女の性欲処理係\nPages: 34\n"
        val (title, newDesc) = PandaChaikaSupport.preferJapaneseTitle(
            currentTitle = "[Mille-Crepe (Chibigon)] Jimi Shoujo x Boku wa Kanojo no Seiyoku Shori Gakari",
            description = desc,
        )
        assertEquals("[ミルクレープ (チビゴン)] 地味少女×僕は彼女の性欲処理係", title)
        assertTrue(
            newDesc!!.contains(
                "Romanized Title: [Mille-Crepe (Chibigon)] Jimi Shoujo x Boku wa Kanojo no Seiyoku Shori Gakari",
            ),
        )
        assertTrue(newDesc.contains("Japanese Title: [ミルクレープ (チビゴン)] 地味少女×僕は彼女の性欲処理係"))

        // Idempotent when called again on already-upgraded manga
        val (secondTitle, secondDesc) = PandaChaikaSupport.preferJapaneseTitle(title, newDesc)
        assertEquals(title, secondTitle)
        assertEquals(newDesc, secondDesc)
    }

    @Test
    fun `falls back to EhViewer favorite Japanese title when archive has no title_jpn`() {
        val (title, newDesc) = PandaChaikaSupport.preferJapaneseTitle(
            currentTitle = "[Circle] Romaji Only",
            description = "Pages: 24",
            fallbackJapaneseTitle = "[サークル] 日本語タイトル",
        )
        assertEquals("[サークル] 日本語タイトル", title)
        assertTrue(newDesc!!.contains("Romanized Title: [Circle] Romaji Only"))
        assertTrue(newDesc.contains("Japanese Title: [サークル] 日本語タイトル"))
    }

    @Test
    fun `parses E-Hentai namespaces quotes exclusions and uploader`() {
        val parsed = PandaChaikaSupport.parseQuery("""a:Chibigon -f:"mind control$" uploader:tester 地味少女""")
        assertEquals("地味少女", parsed.title)
        assertEquals(listOf("artist:chibigon", "-female:mind_control"), parsed.tags)
        assertEquals("tester", parsed.uploader)
        assertFalse(parsed.hasExplicitLanguage)
    }

    @Test
    fun `builds dual title and tag specs plus bracket kanji censor and alias fallbacks`() {
        val asciiSpecs = PandaChaikaSupport.buildSearchSpecs("mind control")
        assertTrue(asciiSpecs.first().mergeNextOnFirstPage)
        assertEquals("mind control", asciiSpecs[0].title)
        assertEquals(listOf("mind_control"), asciiSpecs[1].extraTags)

        val cjkSpecs = PandaChaikaSupport.buildSearchSpecs(
            rawQuery = "[社团 (チビゴン)] 催眠学园樱花姐妹",
            alternativeSpelling = "Chibigon",
        )
        val titles = cjkSpecs.mapNotNull { it.title }
        assertTrue("催眠学园樱花姐妹" in titles)
        assertTrue("催●学园樱花姐妹" in titles)
        assertTrue("催眠学園桜花姉妹" in titles)
        assertTrue("Chibigon" in titles)
        assertTrue(cjkSpecs.any { it.title == null && "chibigon" in it.extraTags })
    }

    @Test
    fun `ja sub-source does not lock search to tags=japanese`() {
        assertEquals(emptyList<String>(), PandaChaikaSupport.defaultLanguageTags("ja", forSearch = true))
        assertEquals(
            listOf("-english", "-chinese", "-indonesian"),
            PandaChaikaSupport.defaultLanguageTags("ja", forSearch = false),
        )
        val url = PandaChaikaSupport.buildSearchUrl(
            baseUrl = "https://panda.chaika.moe",
            page = 1,
            spec = PandaChaikaSupport.SearchSpec(title = "chibigon"),
            filters = FilterList(),
            languageTags = PandaChaikaSupport.defaultLanguageTags("ja", forSearch = true),
        )
        assertEquals("chibigon", url.queryParameter("title"))
        assertEquals("", url.queryParameter("tags"))
    }
}
