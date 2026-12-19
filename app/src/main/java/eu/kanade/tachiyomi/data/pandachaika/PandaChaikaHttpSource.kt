package eu.kanade.tachiyomi.data.pandachaika

import eu.kanade.tachiyomi.data.sync.EhFavoritesStore
import eu.kanade.tachiyomi.data.sync.KanaRomaji
import eu.kanade.tachiyomi.data.sync.LibrarySyncPreferences
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.source.online.ResolvableSource
import eu.kanade.tachiyomi.source.online.UriType
import mihon.app.di.AppGraph
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Fork: wraps the installed Keiyoushi PandaChaika `HttpSource` so that:
 * 1. Popular, Latest, Search, Deep-link and Details prefer `title_jpn` (Japanese title) over the romanized title.
 * 2. `PandaChaika (JA)` no longer sends `tags=japanese` (which excluded ~90% of untagged raw Japanese galleries).
 * 3. Search parses E-Hentai syntax (`artist:`, `a:`, `f:`, `g:`, `uploader:`, quotes, `$`, `-tag`), searches both
 *    titles and tags, strips brackets, converts Chinese kanji to Japanese Shinjitai, tries censor variants (`催●`),
 *    and retries with EhViewer Japanese <-> Romanized name aliases.
 */
class PandaChaikaHttpSource(
    val delegate: HttpSource,
    private val ehFavoritesStore: EhFavoritesStore,
    private val librarySyncPreferences: LibrarySyncPreferences,
) : HttpSource(), ResolvableSource {

    override val id: Long get() = delegate.id
    override val name: String get() = delegate.name
    override val lang: String get() = delegate.lang
    override val baseUrl: String get() = delegate.baseUrl
    override val supportsLatest: Boolean get() = delegate.supportsLatest
    override val versionId: Int get() = delegate.versionId
    override val client: OkHttpClient get() = delegate.client

    override fun headersBuilder(): Headers.Builder = delegate.headers.newBuilder()

    override fun getHomeUrl(): String = delegate.getHomeUrl()

    override fun getFilterList(): FilterList = delegate.getFilterList()

    override fun getMangaUrl(manga: SManga): String = delegate.getMangaUrl(manga)

    override fun getChapterUrl(chapter: SChapter): String = delegate.getChapterUrl(chapter)

    override suspend fun getPageList(chapter: SChapter): List<Page> = delegate.getPageList(chapter)

    override suspend fun getImageUrl(page: Page): String = delegate.getImageUrl(page)

    private data class ResolvedSearch(
        val spec: PandaChaikaSupport.SearchSpec,
        val languageTags: List<String>,
    )

    private val resolvedSearches = object : LinkedHashMap<String, ResolvedSearch>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ResolvedSearch>?): Boolean = size > 32
    }

    override suspend fun getPopularManga(page: Int): MangasPage {
        val url = PandaChaikaSupport.buildListingUrl(
            baseUrl = baseUrl,
            page = page,
            sort = "rating",
            languageTags = PandaChaikaSupport.defaultLanguageTags(lang, forSearch = false),
        )
        return fetchArchivePage(url)
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage {
        val url = PandaChaikaSupport.buildListingUrl(
            baseUrl = baseUrl,
            page = page,
            sort = "public_date",
            languageTags = PandaChaikaSupport.defaultLanguageTags(lang, forSearch = false),
        )
        return fetchArchivePage(url)
    }

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage {
        val trimmed = query.trim()
        if (PandaChaikaSupport.isSpecialPrefixQuery(trimmed)) {
            val res = delegate.getSearchManga(page, trimmed, filters)
            return MangasPage(res.mangas.map(::promoteTitle), res.hasNextPage)
        }

        val cacheKey = "$trimmed|${filtersKey(filters)}"
        if (page > 1) {
            val cached = synchronized(resolvedSearches) { resolvedSearches[cacheKey] }
            if (cached != null) {
                val url = PandaChaikaSupport.buildSearchUrl(baseUrl, page, cached.spec, filters, cached.languageTags)
                return fetchArchivePage(url)
            }
        }

        val alt = alternativeSpelling(trimmed)
        val specs = PandaChaikaSupport.buildSearchSpecs(trimmed, alt)
        val parsed = PandaChaikaSupport.parseQuery(trimmed)
        val defaultLangTags = PandaChaikaSupport.defaultLanguageTags(lang, forSearch = true)

        val languageAttempts = buildList {
            add(defaultLangTags)
            // If a language-specific sub-source (e.g. ZH/EN) finds 0 results and the user did not explicitly filter
            // `l:...`, fall back to all languages on panda.chaika.moe instead of returning empty.
            if (defaultLangTags.isNotEmpty() && !parsed.hasExplicitLanguage) {
                add(emptyList())
            }
        }

        for (langTags in languageAttempts) {
            var index = 0
            while (index < specs.size) {
                val spec = specs[index]
                val firstPage = fetchArchivePage(
                    PandaChaikaSupport.buildSearchUrl(baseUrl, page, spec, filters, langTags),
                )
                if (page == 1 && spec.mergeNextOnFirstPage && index + 1 < specs.size) {
                    val tagSpec = specs[index + 1]
                    val secondPage = runCatching {
                        fetchArchivePage(PandaChaikaSupport.buildSearchUrl(baseUrl, 1, tagSpec, filters, langTags))
                    }.getOrNull()
                    val merged = LinkedHashMap<String, SManga>()
                    firstPage.mangas.forEach { merged[it.url] = it }
                    secondPage?.mangas?.forEach { merged.putIfAbsent(it.url, it) }
                    if (merged.isNotEmpty()) {
                        val nextSpec = when {
                            secondPage != null && secondPage.hasNextPage && !firstPage.hasNextPage -> tagSpec
                            firstPage.mangas.isEmpty() && secondPage != null -> tagSpec
                            secondPage != null && secondPage.mangas.size > firstPage.mangas.size -> tagSpec
                            else -> spec
                        }
                        synchronized(resolvedSearches) {
                            resolvedSearches[cacheKey] = ResolvedSearch(nextSpec, langTags)
                        }
                        return MangasPage(
                            merged.values.toList(),
                            firstPage.hasNextPage || (secondPage?.hasNextPage == true),
                        )
                    }
                    index += 2
                    continue
                }

                if (firstPage.mangas.isNotEmpty()) {
                    synchronized(resolvedSearches) {
                        resolvedSearches[cacheKey] = ResolvedSearch(spec, langTags)
                    }
                    return firstPage
                }
                index++
            }
        }

        return MangasPage(emptyList(), false)
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val updated = delegate.getMangaUpdate(manga, chapters, fetchDetails, fetchChapters)
        promoteTitle(updated.manga)
        return updated
    }

    override fun getUriType(uri: String): UriType {
        return (delegate as? ResolvableSource)?.getUriType(uri) ?: UriType.Unknown
    }

    override suspend fun getManga(uri: String): SManga? {
        return (delegate as? ResolvableSource)?.getManga(uri)?.let(::promoteTitle)
    }

    override suspend fun getChapter(uri: String): SChapter? {
        return (delegate as? ResolvableSource)?.getChapter(uri)
    }

    private suspend fun fetchArchivePage(url: okhttp3.HttpUrl): MangasPage {
        val req = Request.Builder()
            .url(url)
            .headers(delegate.headers)
            .header("X-Requested-With", "XMLHttpRequest")
            .build()
        val parsed = delegate.client.newCall(req).awaitSuccess().use { response ->
            PandaChaikaSupport.decodeSearchResponse(response.body.string())
        }
        val mangas = parsed.archives.map { dto ->
            dto.toSManga(baseUrl) { romajiTitle, authors ->
                lookupEhFavoriteJapaneseTitle(dto.id.toString(), romajiTitle, authors)
            }
        }
        return MangasPage(mangas, parsed.hasNext)
    }

    private fun promoteTitle(manga: SManga): SManga {
        val rawTitle = runCatching { manga.title }.getOrDefault("")
        val fallback = if (rawTitle.isNotBlank() &&
            PandaChaikaSupport.extractJapaneseTitle(manga.description) == null
        ) {
            val authors = listOfNotNull(manga.artist, manga.author)
            val url = runCatching { manga.url }.getOrDefault("")
            lookupEhFavoriteJapaneseTitle(url, rawTitle, authors)
        } else {
            null
        }
        return PandaChaikaSupport.applyPreferredTitle(manga, fallback)
    }

    private fun lookupEhFavoriteJapaneseTitle(mangaUrl: String, title: String, authors: List<String>): String? {
        if (!librarySyncPreferences.showEhViewerFavorites.get()) return null
        val index = ehFavoritesStore.index.value
        if (index.isEmpty) return null
        return index.find(mangaUrl, title, authors)
            ?.galleries
            ?.firstNotNullOfOrNull { it.titleJpn?.trim()?.takeIf(String::isNotEmpty) }
    }

    private suspend fun alternativeSpelling(query: String): String? {
        if (query.isEmpty()) return null
        val aliases = if (librarySyncPreferences.showEhViewerFavorites.get()) {
            ehFavoritesStore.awaitLoaded()
            ehFavoritesStore.index.value.aliases
        } else {
            null
        }
        return aliases?.alternative(query) ?: KanaRomaji.romanize(query)
    }

    private fun filtersKey(filters: FilterList): String = buildString {
        filters.forEach { filter ->
            when (filter) {
                is Filter.Sort -> append(
                    filter.name,
                ).append('=').append(filter.state?.index).append(':').append(filter.state?.ascending).append(';')
                is Filter.Select<*> -> append(filter.name).append('=').append(filter.state).append(';')
                is Filter.Text -> if (filter.state.isNotEmpty()) {
                    append(
                        filter.name,
                    ).append('=').append(filter.state).append(';')
                }
                else -> Unit
            }
        }
    }

    companion object {
        fun wrapIfNeeded(source: Source, graph: AppGraph): Source {
            if (source is PandaChaikaHttpSource) return source
            val http = source as? HttpSource ?: return source
            if (!PandaChaikaSupport.isPandaChaika(http.baseUrl, http.name)) return source
            return PandaChaikaHttpSource(
                delegate = http,
                ehFavoritesStore = graph.ehFavoritesStore,
                librarySyncPreferences = graph.librarySyncPreferences,
            )
        }
    }
}
