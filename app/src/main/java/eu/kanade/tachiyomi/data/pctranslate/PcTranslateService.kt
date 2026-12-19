package eu.kanade.tachiyomi.data.pctranslate

import android.content.Context
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.ChapterDownloadSizes
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.sync.LibrarySyncPreferences
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import logcat.LogPriority
import tachiyomi.core.common.storage.extension
import tachiyomi.core.common.storage.nameWithoutExtension
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.interactor.GetMangaWithChapters
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.source.local.isLocal
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class PcTransfer(val gid: Long, val chapterId: Long, val sending: Boolean, val done: Long, val total: Long) {
    val percent: Int get() = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else -1
}

@Serializable
enum class PcState {
    QUEUED,
    ON_PC,
    DONE,
    RESTORED,
    FAILED,
}

@Serializable
data class PcItem(
    val gid: Long,
    val mangaId: Long,
    val chapterId: Long,
    val sourceId: Long,
    val mangaTitle: String,
    val chapterName: String,
    val title: String,
    val folder: String,
    val state: PcState,
    val time: Long,
    val message: String? = null,
    val pages: Int = 0,
    val translated: Int = 0,
    /** Backup filename in the manga download dir (`<chapterBase>.cbz.orig` so DownloadCache ignores it). */
    val backup: String? = null,
    val sent: Boolean = false,
)

@Serializable
private data class PcData(
    val server: PcServer? = null,
    val lastFolder: String? = null,
    val lastFolderDay: String? = null,
    val keepOriginal: Boolean = true,
    val items: Map<Long, PcItem> = emptyMap(),
)

data class SendableChapter(
    val manga: Manga,
    val chapter: Chapter,
    val gid: Long,
    val displayTitle: String,
)

data class BatchSendableResult(
    val targets: List<SendableChapter>,
    val sendableMangaCount: Int,
    val skippedMangaCount: Int,
)

/**
 * Fork: 「电脑翻译」 for Mihon, matching EhViewer's `PcTranslate`:
 * sends downloaded chapters (`.cbz` or image folders packed on the fly) over LAN to EH 上传助手 (`tablet_bridge.py`),
 * tracks OCR/render/pack progress, and takes back the translated `.cbz` to replace the local chapter while keeping
 * `<chapterBase>.cbz.orig` (non-`.cbz` suffix so `DownloadCache` never double-counts it) to restore anytime.
 */
@Inject
@SingleIn(AppScope::class)
class PcTranslateService(
    private val context: Context,
    private val downloadProvider: DownloadProvider,
    private val downloadCache: DownloadCache,
    private val chapterDownloadSizes: ChapterDownloadSizes,
    private val getMangaWithChapters: GetMangaWithChapters,
    private val sourceManager: SourceManager,
    private val storageManager: StorageManager,
    private val librarySyncPreferences: LibrarySyncPreferences,
) {
    private val file = File(context.filesDir, "tiger/pc_translate.json")
    private val workTempDir = File(context.cacheDir, "pc_translate_tmp")
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val mutex = Mutex()
    private val data = MutableStateFlow(load())

    private val _items = MutableStateFlow(data.value.items)
    private val _transfer = MutableStateFlow<PcTransfer?>(null)

    /** Sent items keyed by [PcItem.gid]. */
    val items: StateFlow<Map<Long, PcItem>> = _items.asStateFlow()

    val transfer: StateFlow<PcTransfer?> = _transfer.asStateFlow()

    val server: PcServer? get() = data.value.server
    val keepOriginal: Boolean get() = data.value.keepOriginal

    private fun load(): PcData = runCatching { json.decodeFromString<PcData>(file.readText()) }
        .onFailure { if (file.exists()) logcat(LogPriority.WARN, it) { "Failed to read pc_translate.json" } }
        .getOrDefault(PcData())

    private suspend fun edit(block: (PcData) -> PcData) = mutex.withLock {
        val next = block(data.value)
        data.value = next
        _items.value = next.items
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.path + ".tmp")
            tmp.writeText(json.encodeToString(PcData.serializer(), next))
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        }.onFailure { logcat(LogPriority.WARN, it) { "Failed to save pc_translate.json" } }
    }

    suspend fun setServer(server: PcServer?) = edit { it.copy(server = server) }

    suspend fun setKeepOriginal(keep: Boolean) = edit { it.copy(keepOriginal = keep) }

    fun lastFolder(today: String): String? = data.value.takeIf { it.lastFolderDay == today }?.lastFolder

    fun deviceName(): String = librarySyncPreferences.currentDevice().name.ifBlank { "Mihon" }

    fun itemForChapter(chapterId: Long): PcItem? = _items.value.values.firstOrNull { it.chapterId == chapterId }

    fun hasWork(): Boolean = _items.value.values.any { it.state == PcState.QUEUED || it.state == PcState.ON_PC }

    private suspend fun findMangaDirFor(manga: Manga): UniFile? {
        return if (manga.isLocal()) {
            storageManager.getLocalSourceDirectory()?.findFile(manga.url)
        } else {
            val source = sourceManager.getOrStub(manga.source)
            downloadProvider.findMangaDir(manga.title, source)
        }
    }

    private suspend fun findChapterFileOrDir(manga: Manga, chapter: Chapter): UniFile? {
        if (manga.isLocal()) {
            val mangaDir = findMangaDirFor(manga) ?: return null
            val childName = chapter.url.substringAfter('/', chapter.url)
            return mangaDir.findFile(childName)
                ?: mangaDir.findFile("$childName.cbz")
                ?: mangaDir.findFile(chapter.name)
                ?: mangaDir.findFile("${chapter.name}.cbz")
        }
        val source = sourceManager.getOrStub(manga.source)
        return downloadProvider.findChapterDir(
            chapterName = chapter.name,
            chapterScanlator = chapter.scanlator,
            chapterUrl = chapter.url,
            mangaTitle = manga.title,
            source = source,
        )
    }

    /** Resolves which of [chapters] are downloaded locally and builds their [SendableChapter] descriptors. */
    suspend fun filterSendable(
        manga: Manga,
        chapters: List<Chapter>,
        totalChaptersOfManga: Int,
    ): List<SendableChapter> =
        withContext(Dispatchers.IO) {
            chapters.mapNotNull { chapter ->
                val dir = findChapterFileOrDir(manga, chapter) ?: return@mapNotNull null
                if (dir.isDirectory && dir.listFiles().orEmpty().none { it.isFile && isImageFile(it.name.orEmpty()) }) {
                    return@mapNotNull null
                }
                val gid = computeProtocolGid(manga, chapter, totalChaptersOfManga)
                val displayTitle = buildDisplayTitle(manga.title, chapter.name, totalChaptersOfManga)
                SendableChapter(manga = manga, chapter = chapter, gid = gid, displayTitle = displayTitle)
            }
        }

    /**
     * Resolves all downloaded (or local-source) chapters across multiple selected library [mangas]
     * (including selections spanning different library categories).
     */
    suspend fun filterSendableMangas(mangas: Collection<Manga>): BatchSendableResult =
        withContext(Dispatchers.IO) {
            val distinctMangas = mangas.distinctBy { it.id }
            val allTargets = ArrayList<SendableChapter>()
            var sendableMangas = 0
            var skippedMangas = 0
            for (manga in distinctMangas) {
                val chapters = runCatching { getMangaWithChapters.awaitChapters(manga.id) }
                    .getOrDefault(emptyList())
                    .let(::orderChaptersForBatchSend)
                val found = if (chapters.isEmpty()) {
                    emptyList()
                } else {
                    filterSendable(manga, chapters, chapters.size)
                }
                if (found.isEmpty()) {
                    skippedMangas++
                } else {
                    sendableMangas++
                    allTargets += found
                }
            }
            BatchSendableResult(
                targets = allTargets,
                sendableMangaCount = sendableMangas,
                skippedMangaCount = skippedMangas,
            )
        }

    suspend fun sizeOf(targets: Collection<SendableChapter>): Long = withContext(Dispatchers.IO) {
        targets.sumOf { target ->
            val dir = findChapterFileOrDir(target.manga, target.chapter)
            when {
                dir == null -> 0L
                dir.isDirectory -> dir.listFiles().orEmpty().sumOf { it.length().coerceAtLeast(0L) }
                else -> dir.length().coerceAtLeast(0L)
            }
        }
    }

    suspend fun enqueue(targets: Collection<SendableChapter>, folder: String, today: String) {
        val now = System.currentTimeMillis()
        edit { d ->
            val existing = d.items
            val additions = targets.associate { t ->
                val prevBackup = existing[t.gid]?.backup
                t.gid to PcItem(
                    gid = t.gid,
                    mangaId = t.manga.id,
                    chapterId = t.chapter.id,
                    sourceId = t.manga.source,
                    mangaTitle = t.manga.title,
                    chapterName = t.chapter.name,
                    title = t.displayTitle,
                    folder = folder,
                    state = PcState.QUEUED,
                    time = now,
                    backup = prevBackup,
                )
            }
            d.copy(
                lastFolder = folder,
                lastFolderDay = today,
                items = existing + additions,
            )
        }
        PcTranslateWorker.start(context)
    }

    suspend fun remove(gid: Long) {
        val item = items.value[gid] ?: return
        val srv = server
        if (item.state == PcState.ON_PC && srv != null) {
            runCatching { PcClient.cancel(srv, gid) }.onFailure { logcat(LogPriority.WARN, it) }
        }
        edit { d -> d.copy(items = d.items - gid) }
    }

    suspend fun retry(gid: Long) {
        update(gid) { it.copy(state = if (it.sent) PcState.ON_PC else PcState.QUEUED, message = null) }
        PcTranslateWorker.start(context)
    }

    private suspend fun update(gid: Long, block: (PcItem) -> PcItem) = edit { d ->
        val item = d.items[gid] ?: return@edit d
        d.copy(items = d.items + (gid to block(item)))
    }

    private fun progress(gid: Long, chapterId: Long, sending: Boolean, done: Long, total: Long) {
        val old = _transfer.value
        val next = PcTransfer(gid, chapterId, sending, done, total)
        if (old == null || old.gid != gid || old.sending != sending || old.percent != next.percent ||
            (next.percent < 0 && done - old.done >= 1L shl 20) || done == total
        ) {
            _transfer.value = next
        }
    }

    /** Executes one send + poll + take-back round. Returns true if the PC answered. */
    suspend fun runOnce(onStatus: suspend (String?) -> Unit): Boolean {
        var srv = server ?: return false
        var reached = false
        val tried = HashSet<Long>()
        while (true) {
            val item = items.value.values
                .filter { it.state == PcState.QUEUED && it.gid !in tried }
                .minByOrNull { it.time }
                ?: break
            tried += item.gid

            val resolved = resolveChapterFiles(item)
            if (resolved == null) {
                update(item.gid) { it.copy(state = PcState.FAILED, message = "本地下载不在了，或还没下载完") }
                continue
            }
            onStatus(item.title)
            try {
                sendOne(srv, item, resolved)
                reached = true
                update(item.gid) { it.copy(state = PcState.ON_PC, message = "已发到电脑", sent = true) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: PcAuthException) {
                throw e
            } catch (e: PcHttpException) {
                reached = true
                update(item.gid) { it.copy(state = PcState.FAILED, message = "电脑没收下：${e.message}") }
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e)
                val reason = e.message ?: e.javaClass.simpleName
                if (e.isNetwork()) {
                    update(item.gid) { it.copy(message = "连不上电脑（$reason），稍后自动重试") }
                    srv = relocate(srv) ?: return reached
                } else {
                    update(item.gid) { it.copy(state = PcState.FAILED, message = "发送失败：$reason") }
                }
            } finally {
                _transfer.value = null
            }
        }

        val onPc = items.value.values.filter { it.state == PcState.ON_PC }
        if (onPc.isEmpty()) return true
        val remote = try {
            PcClient.status(srv, onPc.map { it.gid })
        } catch (e: PcAuthException) {
            throw e
        } catch (e: IOException) {
            logcat(LogPriority.WARN, e)
            val moved = relocate(srv) ?: return reached
            srv = moved
            runCatching { PcClient.status(srv, onPc.map { it.gid }) }.getOrElse { return reached }
        }
        for (r in remote) {
            val item = items.value[r.gid] ?: continue
            when (r.state) {
                "gone" -> update(r.gid) {
                    it.copy(state = PcState.FAILED, message = "电脑上没有这一本了（被移出列表？）", sent = false)
                }
                "ready", "taken" -> {
                    onStatus(item.title)
                    try {
                        takeBack(srv, item)
                    } catch (e: PcAuthException) {
                        throw e
                    } catch (e: Exception) {
                        logcat(LogPriority.WARN, e)
                        update(r.gid) { it.copy(message = "取回失败，稍后再试：${e.message}") }
                        runCatching { PcClient.takeFailed(srv, r.gid, e.message ?: e.javaClass.simpleName) }
                    } finally {
                        _transfer.value = null
                    }
                }
                else -> update(r.gid) {
                    it.copy(
                        message = r.message,
                        pages = r.pages ?: it.pages,
                        translated = r.translatedNow ?: r.translated ?: it.translated,
                    )
                }
            }
        }
        return true
    }

    private suspend fun relocate(srv: PcServer): PcServer? {
        val found = runCatching { PcClient.discover(srv.port) }.getOrDefault(emptyList())
            .firstOrNull { srv.id.isNotEmpty() && it.id == srv.id && it.host != srv.host }
            ?: return null
        val moved = srv.copy(host = found.host, port = found.port)
        setServer(moved)
        return moved
    }

    private data class ResolvedChapter(
        val manga: Manga,
        val chapter: Chapter,
        val mangaDir: UniFile,
        val chapterFileOrDir: UniFile,
    )

    private suspend fun resolveChapterFiles(item: PcItem): ResolvedChapter? {
        val manga = runCatching { getMangaWithChapters.awaitManga(item.mangaId) }.getOrNull() ?: return null
        val chapter = runCatching { getMangaWithChapters.awaitChapters(item.mangaId) }.getOrNull()
            ?.firstOrNull { it.id == item.chapterId } ?: return null
        val mangaDir = findMangaDirFor(manga) ?: return null
        val chapterDir = findChapterFileOrDir(manga, chapter) ?: return null
        return ResolvedChapter(manga, chapter, mangaDir, chapterDir)
    }

    private suspend fun sendOne(server: PcServer, item: PcItem, resolved: ResolvedChapter) {
        workTempDir.mkdirs()
        val tempCbz = File(workTempDir, "send_${item.gid}.cbz")
        try {
            val comicInfoBytes = prepareUploadFiles(resolved, tempCbz)
            val cbzFile: File?
            val cbzSize: Long
            val openCbz: () -> java.io.InputStream
            if (tempCbz.exists()) {
                cbzFile = tempCbz
                cbzSize = tempCbz.length()
                openCbz = { FileInputStream(cbzFile) }
            } else {
                cbzFile = null
                cbzSize = exactUniFileSize(resolved.chapterFileOrDir)
                openCbz = { resolved.chapterFileOrDir.openInputStream() }
            }
            if (cbzSize <= 0L) throw IOException("章节文件为空")

            val total = cbzSize + comicInfoBytes.size
            val dirLabel = sanitizeDirSuffix(item.title)
            _transfer.value = PcTransfer(item.gid, item.chapterId, true, 0L, total)

            PcClient.upload(
                server = server,
                gid = item.gid,
                name = "${item.gid}.cbz",
                folder = item.folder,
                dir = "${item.gid}-$dirLabel",
                title = item.title,
                size = cbzSize,
                openStream = openCbz,
            ) { done ->
                progress(item.gid, item.chapterId, true, done, total)
            }

            PcClient.upload(
                server = server,
                gid = item.gid,
                name = COMIC_INFO_FILE,
                folder = item.folder,
                dir = "${item.gid}-$dirLabel",
                title = item.title,
                size = comicInfoBytes.size.toLong(),
                openStream = { ByteArrayInputStream(comicInfoBytes) },
            ) { done ->
                progress(item.gid, item.chapterId, true, cbzSize + done, total)
            }

            PcClient.received(server, item.gid, item.title)
        } finally {
            tempCbz.delete()
        }
    }

    /**
     * If [resolved.chapterFileOrDir] is an extracted folder, packs it into [tempCbz].
     * Also extracts or synthesizes `ComicInfo.xml` bytes (with `<Series>` and E-Hentai `<Web>` if known) so PC-side
     * `eh_upload.py` can match the original gallery automatically.
     */
    private fun prepareUploadFiles(resolved: ResolvedChapter, tempCbz: File): ByteArray {
        val dirOrFile = resolved.chapterFileOrDir
        val source = runCatching {
            kotlinx.coroutines.runBlocking { sourceManager.getOrStub(resolved.manga.source) }
        }.getOrNull()
        val webUrl = (source as? HttpSource)?.let {
            runCatching {
                val url = resolved.manga.url
                if (url.startsWith("http")) url else "${it.baseUrl.trimEnd('/')}/${url.trimStart('/')}"
            }.getOrNull()
        }

        if (dirOrFile.isDirectory) {
            val children = dirOrFile.listFiles().orEmpty().filter { it.isFile && it.name != null }
            val images = children.filter { isImageFile(it.name!!) }.sortedBy { naturalKey(it.name!!) }
            if (images.isEmpty()) throw IOException("章节目录里没有图片")
            val existingComicInfo = children.firstOrNull { it.name.equals(COMIC_INFO_FILE, ignoreCase = true) }
                ?.let { runCatching { it.openInputStream().use { s -> s.readBytes() } }.getOrNull() }
            val comicInfo =
                existingComicInfo ?: buildComicInfoXml(resolved.manga, resolved.chapter, images.size, webUrl)
            ZipOutputStream(FileOutputStream(tempCbz)).use { zos ->
                zos.setMethod(ZipOutputStream.DEFLATED)
                zos.setLevel(0)
                zos.putNextEntry(ZipEntry(COMIC_INFO_FILE))
                zos.write(comicInfo)
                zos.closeEntry()
                for (img in images) {
                    zos.putNextEntry(ZipEntry(img.name!!))
                    img.openInputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
            return comicInfo
        }

        var existingXml: ByteArray? = null
        var pageCount = 0
        runCatching {
            ZipInputStream(dirOrFile.openInputStream()).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (!entry.isDirectory) {
                        if (entry.name.substringAfterLast('/').equals(COMIC_INFO_FILE, ignoreCase = true)) {
                            existingXml = zis.readBytes()
                        } else if (isImageFile(entry.name)) {
                            pageCount++
                        }
                    }
                    zis.closeEntry()
                }
            }
        }
        return existingXml ?: buildComicInfoXml(resolved.manga, resolved.chapter, pageCount, webUrl)
    }

    private suspend fun takeBack(server: PcServer, item: PcItem) = withContext(Dispatchers.IO) {
        val manga = runCatching { getMangaWithChapters.awaitManga(item.mangaId) }.getOrNull()
        val chapter = runCatching { getMangaWithChapters.awaitChapters(item.mangaId) }.getOrNull()
            ?.firstOrNull { it.id == item.chapterId }
        if (manga == null || chapter == null) {
            update(item.gid) { it.copy(state = PcState.FAILED, message = "漫画或章节已不在库中，没有取回") }
            return@withContext
        }
        val mangaDir = findMangaDirFor(manga)
        val currentChapter = findChapterFileOrDir(manga, chapter)
        if (mangaDir == null || currentChapter == null) {
            update(item.gid) { it.copy(state = PcState.FAILED, message = "本地下载已经删了，没有取回") }
            return@withContext
        }

        workTempDir.mkdirs()
        val tempDownload = File(workTempDir, "take_${item.gid}.cbz")
        try {
            tempDownload.delete()
            _transfer.value = PcTransfer(item.gid, item.chapterId, false, 0L, -1L)
            PcClient.download(server, item.gid, tempDownload) { done, total ->
                progress(item.gid, item.chapterId, false, done, total)
            }
            val pages = countZipImages(tempDownload)
            if (pages <= 0) throw IOException("取回的文件打不开，或里面没有图片")

            val baseName = if (currentChapter.isDirectory) {
                currentChapter.name ?: downloadProvider.getChapterDirName(chapter.name, chapter.scanlator, chapter.url)
            } else {
                currentChapter.nameWithoutExtension
                    ?: downloadProvider.getChapterDirName(chapter.name, chapter.scanlator, chapter.url)
            }
            val targetCbzName = "$baseName.cbz"
            val backupName = "$baseName.cbz.orig"

            var savedBackup = item.backup
            val existingBackup = mangaDir.findFile(backupName) ?: item.backup?.let(mangaDir::findFile)
            if (keepOriginal && existingBackup == null) {
                val backupFile = mangaDir.createFile(backupName)
                    ?: throw IOException("无法创建原版备份文件 $backupName")
                if (currentChapter.isDirectory) {
                    packDirectoryToUniFile(currentChapter, backupFile)
                } else {
                    copyUniFileToUniFile(currentChapter, backupFile)
                }
                savedBackup = backupName
            }

            if (manga.isLocal() && currentChapter.isDirectory) {
                unpackZipToDirectory(tempDownload, currentChapter)
            } else {
                if (currentChapter.isDirectory) {
                    currentChapter.delete()
                } else if (currentChapter.name != targetCbzName) {
                    currentChapter.delete()
                }

                val destFile = mangaDir.findFile(targetCbzName) ?: mangaDir.createFile(targetCbzName)
                    ?: throw IOException("无法写入章节文件 $targetCbzName")
                destFile.openOutputStream().use { out ->
                    FileInputStream(tempDownload).use { it.copyTo(out) }
                }
            }

            chapterDownloadSizes.forget(chapter.id)
            if (!manga.isLocal()) {
                downloadCache.addChapter(baseName, mangaDir, manga)
            }

            update(item.gid) {
                it.copy(
                    state = PcState.DONE,
                    message = null,
                    pages = pages,
                    backup = savedBackup ?: it.backup?.takeIf { b -> mangaDir.findFile(b) != null },
                )
            }
        } finally {
            tempDownload.delete()
        }
        runCatching { PcClient.taken(server, item.gid) }.onFailure { logcat(LogPriority.WARN, it) }
    }

    /** Restores `<chapterBase>.cbz.orig` back over `<chapterBase>.cbz` (or local folder). */
    suspend fun restore(gid: Long): Boolean = withContext(Dispatchers.IO) {
        val item = items.value[gid] ?: return@withContext false
        val backupName = item.backup ?: return@withContext false
        val manga =
            runCatching { getMangaWithChapters.awaitManga(item.mangaId) }.getOrNull() ?: return@withContext false
        val chapter = runCatching { getMangaWithChapters.awaitChapters(item.mangaId) }.getOrNull()
            ?.firstOrNull { it.id == item.chapterId } ?: return@withContext false
        val mangaDir = findMangaDirFor(manga) ?: return@withContext false
        val backupFile = mangaDir.findFile(backupName) ?: return@withContext false

        val baseName = backupName.removeSuffix(".cbz.orig").removeSuffix(".orig.cbz")
        val existingFolder = if (manga.isLocal()) mangaDir.findFile(baseName)?.takeIf { it.isDirectory } else null
        if (existingFolder != null) {
            unpackUniFileZipToDirectory(backupFile, existingFolder)
        } else {
            val targetCbzName = "$baseName.cbz"
            val destFile =
                mangaDir.findFile(targetCbzName) ?: mangaDir.createFile(targetCbzName) ?: return@withContext false
            copyUniFileToUniFile(backupFile, destFile)
        }
        backupFile.delete()

        chapterDownloadSizes.forget(chapter.id)
        if (!manga.isLocal()) {
            downloadCache.addChapter(baseName, mangaDir, manga)
        }
        update(gid) { it.copy(state = PcState.RESTORED, backup = null) }
        true
    }

    suspend fun deleteBackup(gid: Long): Boolean = withContext(Dispatchers.IO) {
        val item = items.value[gid] ?: return@withContext false
        val backupName = item.backup ?: return@withContext false
        val manga =
            runCatching { getMangaWithChapters.awaitManga(item.mangaId) }.getOrNull() ?: return@withContext false
        val mangaDir = findMangaDirFor(manga) ?: return@withContext false
        val backupFile = mangaDir.findFile(backupName) ?: return@withContext false
        if (!backupFile.delete()) return@withContext false
        update(gid) { it.copy(backup = null) }
        true
    }

    suspend fun hasBackup(item: PcItem): Boolean = withContext(Dispatchers.IO) {
        val backupName = item.backup ?: return@withContext false
        val manga =
            runCatching { getMangaWithChapters.awaitManga(item.mangaId) }.getOrNull() ?: return@withContext false
        val mangaDir = findMangaDirFor(manga) ?: return@withContext false
        mangaDir.findFile(backupName) != null
    }

    suspend fun itemsWithBackup(): List<PcItem> = withContext(Dispatchers.IO) {
        items.value.values.filter { hasBackup(it) }
    }

    companion object {
        private const val COMIC_INFO_FILE = "ComicInfo.xml"
        private const val MIHON_NEGATIVE_GID_BASE = -2_000_000_000L
        private val EH_GALLERY_REGEX = Regex("""(?:/g/|gid=)(\d+)/?([0-9a-f]{10})?""", RegexOption.IGNORE_CASE)
        private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "avif", "jxl")
        private val GENERIC_CHAPTER_NAMES = setOf("chapter", "ch. 1", "ch.1", "oneshot", "单行本", "全一话", "第1话")

        fun isImageFile(name: String): Boolean {
            val clean = name.replace('\\', '/').substringAfterLast('/')
            if (clean.startsWith(".")) return false
            val ext = clean.substringAfterLast('.', "").lowercase()
            return ext in IMAGE_EXTS
        }

        /**
         * Computes the `tablet_bridge.py` protocol `gid`:
         * - Real positive E-Hentai `gid` when the manga/chapter URL carries `/g/<gid>/<token>` and is a single-chapter gallery.
         * - Deterministic negative `Long` (`-2_000_000_000 - crc31`) for all other Mihon chapters so it never collides
         *   with E-Hentai positive gids or EhViewer's WNACG negative gids.
         */
        fun computeProtocolGid(manga: Manga, chapter: Chapter, totalChaptersOfManga: Int): Long {
            if (totalChaptersOfManga <= 1) {
                val match = EH_GALLERY_REGEX.find(chapter.url) ?: EH_GALLERY_REGEX.find(manga.url)
                val positiveGid = match?.groupValues?.get(1)?.toLongOrNull()
                if (positiveGid != null && positiveGid > 0L) {
                    return positiveGid
                }
            }
            val crc = CRC32().apply {
                update("${manga.source}|${manga.url}|${chapter.url}".toByteArray(Charsets.UTF_8))
            }.value and 0x7fff_ffffL
            return MIHON_NEGATIVE_GID_BASE - crc
        }

        fun buildDisplayTitle(mangaTitle: String, chapterName: String, totalChaptersOfManga: Int): String {
            val trimmedChapter = chapterName.trim()
            if (totalChaptersOfManga <= 1 &&
                (
                    trimmedChapter.isEmpty() || trimmedChapter.lowercase() in GENERIC_CHAPTER_NAMES ||
                        trimmedChapter == mangaTitle
                    )
            ) {
                return mangaTitle
            }
            return if (trimmedChapter.isEmpty() || trimmedChapter == mangaTitle) {
                mangaTitle
            } else {
                "$mangaTitle - $trimmedChapter"
            }
        }

        internal fun buildComicInfoXml(manga: Manga, chapter: Chapter, pageCount: Int, webUrl: String?): ByteArray {
            fun esc(s: String) = s
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
            val xml = buildString {
                append("<?xml version='1.0' encoding='UTF-8'?>\n")
                append("<ComicInfo>\n")
                append("  <Series>").append(esc(manga.title)).append("</Series>\n")
                if (chapter.name.isNotBlank()) {
                    append("  <Title>").append(esc(chapter.name)).append("</Title>\n")
                }
                if (!manga.author.isNullOrBlank()) {
                    append("  <Writer>").append(esc(manga.author!!)).append("</Writer>\n")
                }
                if (!manga.artist.isNullOrBlank()) {
                    append("  <Penciller>").append(esc(manga.artist!!)).append("</Penciller>\n")
                }
                if (!manga.genre.isNullOrEmpty()) {
                    append("  <Genre>").append(esc(manga.genre!!.joinToString(", "))).append("</Genre>\n")
                }
                if (pageCount > 0) {
                    append("  <PageCount>").append(pageCount).append("</PageCount>\n")
                }
                val ehMatch = EH_GALLERY_REGEX.find(chapter.url) ?: EH_GALLERY_REGEX.find(manga.url)
                val resolvedWeb = if (ehMatch != null && ehMatch.groupValues[2].isNotEmpty()) {
                    "https://e-hentai.org/g/${ehMatch.groupValues[1]}/${ehMatch.groupValues[2]}/"
                } else {
                    webUrl
                }
                if (!resolvedWeb.isNullOrBlank()) {
                    append("  <Web>").append(esc(resolvedWeb)).append("</Web>\n")
                }
                append("</ComicInfo>\n")
            }
            return xml.toByteArray(Charsets.UTF_8)
        }

        private fun sanitizeDirSuffix(title: String): String =
            title.replace(Regex("""[<>:"/\\|?*\x00-\x1f]"""), "_").trim().trimEnd('.', ' ').take(120).ifEmpty {
                "manga"
            }

        private fun naturalKey(name: String): String =
            name.lowercase().replace(Regex("""\d+""")) { it.value.trimStart('0').padStart(12, '0') }

        private fun countZipImages(file: File): Int = runCatching {
            ZipFile(file).use { zip ->
                zip.entries().asSequence().count { !it.isDirectory && isImageFile(it.name) }
            }
        }.getOrDefault(0)

        private fun exactUniFileSize(file: UniFile): Long {
            val len = file.length()
            if (len > 0L) return len
            return runCatching {
                file.openInputStream().use { input ->
                    val buf = ByteArray(256 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                    }
                    total
                }
            }.getOrDefault(0L)
        }

        private fun copyUniFileToUniFile(src: UniFile, dst: UniFile) {
            src.openInputStream().use { input ->
                dst.openOutputStream().use { output ->
                    input.copyTo(output)
                }
            }
        }

        private fun packDirectoryToUniFile(dir: UniFile, dst: UniFile) {
            val files = dir.listFiles().orEmpty().filter { it.isFile && it.name != null }
            ZipOutputStream(dst.openOutputStream()).use { zos ->
                zos.setLevel(0)
                for (f in files) {
                    zos.putNextEntry(ZipEntry(f.name!!))
                    f.openInputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
        }

        internal fun orderChaptersForBatchSend(chapters: List<Chapter>): List<Chapter> {
            return chapters.sortedWith(
                compareBy<Chapter> { it.chapterNumber.takeIf { n -> n >= 0.0 } ?: Double.MAX_VALUE }
                    .thenByDescending { it.sourceOrder },
            )
        }

        private fun unpackZipToDirectory(zipFile: File, targetDir: UniFile) {
            targetDir.listFiles().orEmpty()
                .filter { it.isFile && isImageFile(it.name.orEmpty()) }
                .forEach(UniFile::delete)
            ZipFile(zipFile).use { zip ->
                for (entry in zip.entries()) {
                    if (entry.isDirectory) continue
                    val fileName = entry.name.replace('\\', '/').substringAfterLast('/').takeIf { it.isNotEmpty() }
                        ?: continue
                    val out = targetDir.findFile(fileName) ?: targetDir.createFile(fileName) ?: continue
                    zip.getInputStream(entry).use { input ->
                        out.openOutputStream().use { output -> input.copyTo(output) }
                    }
                }
            }
        }

        private fun unpackUniFileZipToDirectory(zipUniFile: UniFile, targetDir: UniFile) {
            targetDir.listFiles().orEmpty()
                .filter { it.isFile && isImageFile(it.name.orEmpty()) }
                .forEach(UniFile::delete)
            ZipInputStream(zipUniFile.openInputStream()).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (!entry.isDirectory) {
                        val fileName = entry.name.replace('\\', '/').substringAfterLast('/').takeIf { it.isNotEmpty() }
                        if (fileName != null) {
                            val out = targetDir.findFile(fileName) ?: targetDir.createFile(fileName)
                            out?.openOutputStream()?.use { output -> zis.copyTo(output) }
                        }
                    }
                    zis.closeEntry()
                }
            }
        }

        private fun Exception.isNetwork(): Boolean =
            this is SocketException || this is InterruptedIOException || this is UnknownHostException
    }
}
