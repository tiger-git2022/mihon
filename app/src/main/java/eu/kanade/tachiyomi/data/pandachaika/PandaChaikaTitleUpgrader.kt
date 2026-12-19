package eu.kanade.tachiyomi.data.pandachaika

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.sync.EhFavoritesStore
import eu.kanade.tachiyomi.data.sync.LibrarySyncPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.manga.interactor.GetFavorites
import tachiyomi.domain.manga.model.MangaRemoteUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager

/**
 * Fork: upgrades existing PandaChaika library entries whose stored title is romanized when a Japanese title is
 * available in their stored `description` (`Japanese Title: ...`) or in [EhFavoritesStore], renaming any downloaded
 * manga folder alongside the database update so downloaded chapters stay linked.
 */
@Inject
@SingleIn(AppScope::class)
class PandaChaikaTitleUpgrader(
    @AppCoroutineScope private val scope: CoroutineScope,
    private val sourceManager: SourceManager,
    private val getFavorites: GetFavorites,
    private val mangaRepository: MangaRepository,
    private val downloadManager: DownloadManager,
    private val ehFavoritesStore: EhFavoritesStore,
    private val librarySyncPreferences: LibrarySyncPreferences,
) {
    fun init() {
        scope.launch(Dispatchers.IO) {
            combine(sourceManager.sources, ehFavoritesStore.index) { sources, index ->
                sources.filterIsInstance<PandaChaikaHttpSource>().map { it.id }.toSet() to index
            }.collect { (pandaSourceIds, index) ->
                if (pandaSourceIds.isEmpty()) return@collect
                val favorites = runCatching { getFavorites.await() }.getOrDefault(emptyList())
                val useEhIndex = librarySyncPreferences.showEhViewerFavorites.get() && !index.isEmpty
                for (manga in favorites) {
                    if (manga.source !in pandaSourceIds) continue
                    val fallback = if (useEhIndex &&
                        PandaChaikaSupport.extractJapaneseTitle(manga.description) == null
                    ) {
                        val authors = listOfNotNull(manga.artist, manga.author)
                        index.find(manga.url, manga.title, authors)
                            ?.galleries
                            ?.firstNotNullOfOrNull { it.titleJpn?.trim()?.takeIf(String::isNotEmpty) }
                    } else {
                        null
                    }
                    val (newTitle, newDesc) = PandaChaikaSupport.preferJapaneseTitle(
                        manga.title,
                        manga.description,
                        fallback,
                    )
                    if (newTitle != manga.title) {
                        runCatching {
                            val ok = mangaRepository.updateRemote(
                                MangaRemoteUpdate(
                                    id = manga.id,
                                    title = newTitle,
                                    coverLastModified = null,
                                    author = manga.author,
                                    artist = manga.artist,
                                    description = newDesc,
                                    genre = manga.genre,
                                    thumbnailUrl = manga.thumbnailUrl,
                                    status = manga.status,
                                    updateStrategy = manga.updateStrategy,
                                    initialized = manga.initialized,
                                    memo = manga.memo,
                                ),
                            )
                            if (ok) {
                                downloadManager.renameManga(manga, newTitle)
                            }
                        }.onFailure {
                            logcat(LogPriority.WARN, it) { "Failed to upgrade PandaChaika title for ${manga.id}" }
                        }
                    }
                }
            }
        }
    }
}
