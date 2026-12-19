package eu.kanade.tachiyomi.data.preview

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import android.os.ParcelFileDescriptor
import coil3.decode.DataSource
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import coil3.request.SuccessResult
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.pandachaika.PandaChaikaSupport
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.interactor.GetMangaWithChapters
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.Inflater
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Fork: on-demand preview thumbnails for PandaChaika archives, matching EhViewer:
 * - Already-downloaded chapters (CBZ/ZIP or extracted folder) are indexed and read locally with zero network traffic.
 * - Online chapters fetch only the 64 KiB ZIP central directory regardless of archive size; pages <= 2 MiB auto-load
 *   via HTTP Range (throttled to [REMOTE_CONCURRENCY]), downsampled to 480 px JPEG and cached on disk.
 * - Online pages > [MAX_AUTO_PAGE_BYTES] (2 MiB) are auto-skipped in the UI until tapped individually or opted in.
 */
@Inject
@SingleIn(AppScope::class)
class PandaChaikaPreviews(
    private val context: Context,
    private val downloadProvider: DownloadProvider,
    private val getMangaWithChapters: GetMangaWithChapters,
) {
    private val cacheDir = File(context.cacheDir, "panda_previews")
    private val indexCache = object : LinkedHashMap<Long, ChapterIndex>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ChapterIndex>?): Boolean = size > 32
    }
    private val locks = ConcurrentHashMap<Long, Mutex>()
    private val remoteSemaphore = Semaphore(REMOTE_CONCURRENCY)

    private sealed interface ChapterIndex {
        val count: Int

        data class LocalDir(val files: List<UniFile>) : ChapterIndex {
            override val count: Int get() = files.size
        }

        data class LocalZip(val archive: UniFile, val entries: List<PandaChaikaZip.Entry>) : ChapterIndex {
            override val count: Int get() = entries.size
        }

        data class RemoteExtensionPages(val pages: List<RemotePage>) : ChapterIndex {
            override val count: Int get() = pages.size
        }

        data class RemoteZip(
            val archiveUrl: String,
            val archiveSize: Long,
            val entries: List<PandaChaikaZip.Entry>,
        ) : ChapterIndex {
            override val count: Int get() = entries.size
        }
    }

    data class RemotePage(val imageUrl: String, val compressedSize: Long)

    data class StartRef(val mangaId: Long, val chapterId: Long)
    data class ThumbRef(val sourceId: Long, val mangaId: Long, val chapterId: Long, val index: Int)

    suspend fun loadPreviewPage(source: HttpSource, startUrl: String, refresh: Boolean = false): WebsitePreviewPage =
        withContext(Dispatchers.IO) {
            val ref = parseStartUrl(startUrl) ?: return@withContext WebsitePreviewPage(emptyList(), null)
            val lock = locks.getOrPut(ref.chapterId) { Mutex() }
            lock.withLock {
                val manga = runCatching { getMangaWithChapters.awaitManga(ref.mangaId) }.getOrNull()
                    ?: return@withLock WebsitePreviewPage(emptyList(), null)
                val chapter = runCatching { getMangaWithChapters.awaitChapters(ref.mangaId) }.getOrNull()
                    ?.firstOrNull { it.id == ref.chapterId }
                    ?: return@withLock WebsitePreviewPage(emptyList(), null)

                val localIndex = resolveLocalIndex(manga.title, chapter, source)
                if (localIndex != null && localIndex.count > 0) {
                    synchronized(indexCache) { indexCache[chapter.id] = localIndex }
                    val thumbs = List(localIndex.count) { index ->
                        val url = thumbUrl(source.id, manga.id, chapter.id, index)
                        WebsiteThumbnail(imageUrl = url, pageUrl = "$url#local", oversizedBytes = 0L)
                    }
                    return@withLock WebsitePreviewPage(thumbs, nextUrl = null, fromLocal = true)
                }

                if (!refresh) {
                    val cached = synchronized(indexCache) { indexCache[chapter.id] }
                    if (cached is ChapterIndex.RemoteExtensionPages || cached is ChapterIndex.RemoteZip) {
                        return@withLock buildRemotePreviewPage(source.id, manga.id, chapter.id, cached)
                    }
                }

                val remoteIndex = resolveRemoteIndex(source, chapter)
                    ?: return@withLock WebsitePreviewPage(emptyList(), null)
                synchronized(indexCache) { indexCache[chapter.id] = remoteIndex }
                buildRemotePreviewPage(source.id, manga.id, chapter.id, remoteIndex)
            }
        }

    suspend fun readPageBytes(source: HttpSource, ref: ThumbRef): ByteArray? = withContext(Dispatchers.IO) {
        var index = synchronized(indexCache) { indexCache[ref.chapterId] }
        if (index == null) {
            loadPreviewPage(source, startUrl(ref.mangaId, ref.chapterId), refresh = false)
            index = synchronized(indexCache) { indexCache[ref.chapterId] }
        }
        when (val resolved = index) {
            null -> null
            is ChapterIndex.LocalDir -> {
                val file = resolved.files.getOrNull(ref.index) ?: return@withContext null
                runCatching { file.openInputStream().use { it.readBytes() } }.getOrNull()
            }
            is ChapterIndex.LocalZip -> {
                val entry = resolved.entries.getOrNull(ref.index) ?: return@withContext null
                readLocalZipEntry(resolved.archive, entry)
            }
            is ChapterIndex.RemoteExtensionPages -> {
                val page = resolved.pages.getOrNull(ref.index) ?: return@withContext null
                remoteSemaphore.withPermit {
                    val req = Request.Builder().url(page.imageUrl).headers(source.headers).build()
                    source.client.newCall(req).awaitSuccess().use { it.body.bytes() }
                }
            }
            is ChapterIndex.RemoteZip -> {
                val entry = resolved.entries.getOrNull(ref.index) ?: return@withContext null
                remoteSemaphore.withPermit {
                    PandaChaikaZip.readRemote(
                        client = source.client,
                        headers = source.headers,
                        url = resolved.archiveUrl,
                        entry = entry,
                        fileSize = resolved.archiveSize,
                    )
                }
            }
        }
    }

    fun cachedThumbnailFile(ref: ThumbRef): File =
        File(cacheDir, "thumb_${ref.sourceId}_${ref.chapterId}_${ref.index}.jpg")

    fun saveThumbnailFile(ref: ThumbRef, bitmap: Bitmap): File? {
        cacheDir.mkdirs()
        val target = cachedThumbnailFile(ref)
        val tmp = File(cacheDir, "${target.name}.tmp")
        val ok = runCatching {
            FileOutputStream(tmp).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            }
            if (!tmp.renameTo(target)) {
                target.delete()
                tmp.renameTo(target)
            } else {
                true
            }
        }.getOrDefault(false)
        if (!ok) {
            tmp.delete()
            return null
        }
        pruneCacheIfNeeded()
        return target
    }

    private fun pruneCacheIfNeeded() {
        val files = cacheDir.listFiles()?.filter { it.isFile && it.extension == "jpg" } ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_DISK_CACHE_BYTES) return
        for (file in files.sortedBy { it.lastModified() }) {
            val len = file.length()
            if (file.delete()) total -= len
            if (total <= MAX_DISK_CACHE_BYTES * 3 / 4) break
        }
    }

    private suspend fun resolveLocalIndex(mangaTitle: String, chapter: Chapter, source: HttpSource): ChapterIndex? {
        val dir = downloadProvider.findChapterDir(
            chapterName = chapter.name,
            chapterScanlator = chapter.scanlator,
            chapterUrl = chapter.url,
            mangaTitle = mangaTitle,
            source = source,
        ) ?: return null

        if (dir.isDirectory) {
            val images = dir.listFiles().orEmpty()
                .filter { it.isFile && PandaChaikaZip.isImageName(it.name.orEmpty()) }
                .sortedWith(
                    compareBy(String.CASE_INSENSITIVE_ORDER) {
                        PandaChaikaZip.naturalSortKey(it.name.orEmpty())
                    },
                )
            return images.takeIf { it.isNotEmpty() }?.let(ChapterIndex::LocalDir)
        }

        val entries = runCatching {
            context.contentResolver.openFileDescriptor(dir.uri, "r")?.use { pfd ->
                ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                    PandaChaikaZip.indexLocal(input.channel)?.pages
                }
            }
        }.getOrNull()
        return entries?.takeIf { it.isNotEmpty() }?.let { ChapterIndex.LocalZip(dir, it) }
    }

    private fun readLocalZipEntry(archive: UniFile, entry: PandaChaikaZip.Entry): ByteArray? = runCatching {
        context.contentResolver.openFileDescriptor(archive.uri, "r")?.use { pfd ->
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                PandaChaikaZip.readLocal(input.channel, entry)
            }
        }
    }.getOrNull()

    private suspend fun resolveRemoteIndex(source: HttpSource, chapter: Chapter): ChapterIndex? {
        val extensionPages = try {
            source.getPageList(chapter.toSChapter())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        if (extensionPages.isNotEmpty()) {
            val remotePages = extensionPages.mapNotNull { page ->
                val url = page.imageUrl ?: return@mapNotNull null
                val compressed = parseFragmentCompressedSize(url) ?: 0L
                RemotePage(imageUrl = url, compressedSize = compressed)
            }
            if (remotePages.size == extensionPages.size) {
                return ChapterIndex.RemoteExtensionPages(remotePages)
            }
        }

        val downloadUrl = "${source.baseUrl.trimEnd('/')}/${chapter.url.trim('/')}/download/"
        val zip = try {
            PandaChaikaZip.indexRemote(source.client, source.headers, downloadUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return null
        return ChapterIndex.RemoteZip(downloadUrl, zip.size, zip.pages)
    }

    private fun buildRemotePreviewPage(
        sourceId: Long,
        mangaId: Long,
        chapterId: Long,
        index: ChapterIndex,
    ): WebsitePreviewPage {
        val sizes: List<Long> = when (index) {
            is ChapterIndex.RemoteExtensionPages -> index.pages.map { it.compressedSize }
            is ChapterIndex.RemoteZip -> index.entries.map { it.compressedSize }
            else -> List(index.count) { 0L }
        }
        val thumbs = sizes.mapIndexed { pageIndex, compressedSize ->
            val url = thumbUrl(sourceId, mangaId, chapterId, pageIndex)
            val oversized = if (compressedSize > MAX_AUTO_PAGE_BYTES) compressedSize else 0L
            WebsiteThumbnail(imageUrl = url, pageUrl = url, oversizedBytes = oversized)
        }
        return WebsitePreviewPage(thumbs, nextUrl = null, fromLocal = false)
    }

    companion object {
        const val START_SCHEME = "mihon-panda-preview://"
        const val THUMB_SCHEME = "mihon-panda-thumb://"

        /** Single-image online auto-preview threshold: 2 MiB (matches EhViewer). */
        const val MAX_AUTO_PAGE_BYTES = 2L * 1024 * 1024

        private const val REMOTE_CONCURRENCY = 4
        private const val JPEG_QUALITY = 85
        private const val MAX_DISK_CACHE_BYTES = 64L * 1024 * 1024

        private val fragmentJson = Json { ignoreUnknownKeys = true }

        @Serializable
        private data class ExtensionImageFragment(val compressedSize: Long = 0L)

        fun isSource(source: HttpSource): Boolean = PandaChaikaSupport.isPandaChaika(source.baseUrl, source.name)

        fun startUrl(mangaId: Long, chapterId: Long): String = "$START_SCHEME$mangaId/$chapterId"

        fun supportsStartUrl(url: String): Boolean = url.startsWith(START_SCHEME)

        fun parseStartUrl(url: String): StartRef? {
            if (!url.startsWith(START_SCHEME)) return null
            val parts = url.removePrefix(START_SCHEME).split('/')
            if (parts.size != 2) return null
            val mangaId = parts[0].toLongOrNull() ?: return null
            val chapterId = parts[1].toLongOrNull() ?: return null
            return StartRef(mangaId, chapterId)
        }

        fun thumbUrl(sourceId: Long, mangaId: Long, chapterId: Long, index: Int): String =
            "$THUMB_SCHEME$sourceId/$mangaId/$chapterId/$index.jpg"

        fun parseThumbUrl(url: String): ThumbRef? {
            if (!url.startsWith(THUMB_SCHEME)) return null
            val clean = url.substringBefore('#').removePrefix(THUMB_SCHEME).removeSuffix(".jpg")
            val parts = clean.split('/')
            if (parts.size != 4) return null
            val sourceId = parts[0].toLongOrNull() ?: return null
            val mangaId = parts[1].toLongOrNull() ?: return null
            val chapterId = parts[2].toLongOrNull() ?: return null
            val index = parts[3].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            return ThumbRef(sourceId, mangaId, chapterId, index)
        }

        internal fun parseFragmentCompressedSize(imageUrl: String): Long? {
            val rawFragment = imageUrl.toHttpUrlOrNull()?.encodedFragment
                ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
                ?: imageUrl.substringAfter('#', "").takeIf { it.isNotEmpty() }
                ?: return null
            return runCatching {
                fragmentJson.decodeFromString(ExtensionImageFragment.serializer(), rawFragment).compressedSize
            }.getOrNull()?.takeIf { it > 0L }
        }
    }
}

/** Coil interceptor that decodes and caches downsampled 480 px JPEG thumbnails for [PandaChaikaPreviews]. */
internal class PandaChaikaPreviewCoilInterceptor(
    private val source: HttpSource,
    private val previews: PandaChaikaPreviews,
) : Interceptor {

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val raw = chain.request.data?.toString() ?: return chain.proceed()
        val ref = PandaChaikaPreviews.parseThumbUrl(raw) ?: return chain.proceed()
        val req = chain.request

        val cached = previews.cachedThumbnailFile(ref)
        if (cached.exists() && cached.length() > 0L) {
            val result = chain.withRequest(req.newBuilder().data(cached).build()).proceed()
            if (result is SuccessResult) return result.copy(request = req)
        }

        val bytes = try {
            previews.readPageBytes(source, ref)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ErrorResult(null, req, e)
        } ?: return ErrorResult(null, req, IllegalStateException("Failed to read PandaChaika preview ${ref.index}"))

        val savedFile = withContext(Dispatchers.Default) {
            val bitmap = decodeDownsampled(bytes, MAX_THUMB_EDGE) ?: return@withContext null
            try {
                previews.saveThumbnailFile(ref, bitmap)
            } finally {
                bitmap.recycle()
            }
        } ?: return ErrorResult(null, req, IllegalStateException("Failed to decode PandaChaika preview ${ref.index}"))

        val result = chain.withRequest(req.newBuilder().data(savedFile).build()).proceed()
        return if (result is SuccessResult) {
            result.copy(request = req, dataSource = DataSource.NETWORK)
        } else {
            result
        }
    }

    companion object {
        private const val MAX_THUMB_EDGE = 480

        internal fun decodeDownsampled(bytes: ByteArray, maxEdge: Int): Bitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                var sample = 1
                var longest = max(bounds.outWidth, bounds.outHeight)
                while (longest / 2 >= maxEdge) {
                    sample *= 2
                    longest /= 2
                }
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                if (decoded != null) return scaleDownIfNeeded(decoded, maxEdge)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return runCatching {
                    val src = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
                    ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        val w = info.size.width
                        val h = info.size.height
                        val longest = max(w, h)
                        if (longest > maxEdge) {
                            val scale = maxEdge.toFloat() / longest
                            decoder.setTargetSize(
                                (w * scale).roundToInt().coerceAtLeast(1),
                                (h * scale).roundToInt().coerceAtLeast(1),
                            )
                        }
                    }
                }.getOrNull()
            }
            return null
        }

        private fun scaleDownIfNeeded(bitmap: Bitmap, maxEdge: Int): Bitmap {
            val longest = max(bitmap.width, bitmap.height)
            if (longest <= maxEdge) return bitmap
            val scale = maxEdge.toFloat() / longest
            val targetW = (bitmap.width * scale).roundToInt().coerceAtLeast(1)
            val targetH = (bitmap.height * scale).roundToInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
            if (scaled !== bitmap) bitmap.recycle()
            return scaled
        }
    }
}

/** ZIP central-directory and HTTP Range entry reader matching Keiyoushi's PandaChaika page ordering. */
internal object PandaChaikaZip {
    data class Entry(val name: String, val method: Int, val compressedSize: Long, val offset: Long)
    data class ZipIndex(val size: Long, val pages: List<Entry>)

    private const val TAIL_BYTES = 65_536L
    private const val LOCAL_HEADER = 30
    private const val MAX_LOCAL_EXTRA = 1024
    private val IMAGE_EXT = Regex("""\.(jpe?g|png|webp|gif|avif)$""", RegexOption.IGNORE_CASE)
    private val DIGITS = Regex("""\d+""")

    fun isImageName(name: String): Boolean =
        IMAGE_EXT.containsMatchIn(name) && !name.startsWith("__MACOSX") && !name.substringAfterLast('/').startsWith(".")

    fun naturalSortKey(name: String): String =
        name.replace(DIGITS) { it.value.trimStart('0').padStart(12, '0') }

    fun centralDirectory(tail: ByteArray): Pair<Long, Int>? {
        for (i in tail.size - 22 downTo 0) {
            if (tail[i] == 0x50.toByte() &&
                tail[i + 1] == 0x4b.toByte() &&
                tail[i + 2] == 5.toByte() &&
                tail[i + 3] == 6.toByte()
            ) {
                val buf = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
                val size = buf.getInt(i + 12).toLong() and 0xffffffffL
                val offset = buf.getInt(i + 16).toLong() and 0xffffffffL
                if (size == 0xffffffffL || offset == 0xffffffffL) return null
                return offset to size.toInt()
            }
        }
        return null
    }

    fun entries(cd: ByteArray): List<Entry> {
        val buf = ByteBuffer.wrap(cd).order(ByteOrder.LITTLE_ENDIAN)
        val out = ArrayList<Entry>()
        var p = 0
        while (p + 46 <= cd.size && buf.getInt(p) == 0x02014b50) {
            val method = buf.getShort(p + 10).toInt() and 0xffff
            val compressed = buf.getInt(p + 20).toLong() and 0xffffffffL
            val nameLen = buf.getShort(p + 28).toInt() and 0xffff
            val extraLen = buf.getShort(p + 30).toInt() and 0xffff
            val commentLen = buf.getShort(p + 32).toInt() and 0xffff
            val offset = buf.getInt(p + 42).toLong() and 0xffffffffL
            if (p + 46 + nameLen > cd.size) break
            val name = String(cd, p + 46, nameLen, Charsets.UTF_8)
            out += Entry(name, method, compressed, offset)
            p += 46 + nameLen + extraLen + commentLen
        }
        return out
    }

    /** Matches Keiyoushi `PandaChaika.getPageList` ordering (`CASE_INSENSITIVE_ORDER` on entry `name`). */
    fun orderedPages(entries: List<Entry>): List<Entry> =
        entries.filter { isImageName(it.name) }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })

    fun indexLocal(channel: FileChannel): ZipIndex? {
        val size = channel.size()
        if (size < 22L) return null
        val tailSize = minOf(size, TAIL_BYTES).toInt()
        val tail = readChannelBytes(channel, size - tailSize, tailSize)
        val (cdOffset, cdSize) = centralDirectory(tail) ?: return null
        if (cdOffset < 0 || cdSize <= 0 || cdOffset + cdSize > size) return null
        val cd = readChannelBytes(channel, cdOffset, cdSize)
        val pages = orderedPages(entries(cd))
        return if (pages.isEmpty()) null else ZipIndex(size, pages)
    }

    fun readLocal(channel: FileChannel, entry: Entry): ByteArray? {
        val headerBytes = readChannelBytes(channel, entry.offset, LOCAL_HEADER)
        val dataStart = parseLocalHeaderDataStart(headerBytes) ?: return null
        val compressedSize = entry.compressedSize.toInt()
        if (compressedSize <= 0) return null
        val payload = readChannelBytes(channel, entry.offset + dataStart, compressedSize)
        if (payload.size < compressedSize) return null
        return decompress(entry.method, payload)
    }

    suspend fun indexRemote(client: OkHttpClient, headers: Headers, url: String): ZipIndex? {
        val (tail, size) = rangeRequest(client, headers, url, "-$TAIL_BYTES")
        size ?: return null
        val (cdOffset, cdSize) = centralDirectory(tail) ?: return null
        if (cdOffset < 0 || cdSize <= 0 || cdOffset + cdSize > size) return null
        val tailStart = size - tail.size
        val cd = if (cdOffset >= tailStart) {
            val start = (cdOffset - tailStart).toInt()
            if (start + cdSize > tail.size) return null
            tail.copyOfRange(start, start + cdSize)
        } else {
            rangeRequest(client, headers, url, "$cdOffset-${cdOffset + cdSize - 1}").first
        }
        val pages = orderedPages(entries(cd))
        return if (pages.isEmpty()) null else ZipIndex(size, pages)
    }

    suspend fun readRemote(
        client: OkHttpClient,
        headers: Headers,
        url: String,
        entry: Entry,
        fileSize: Long,
    ): ByteArray? {
        val rawEnd =
            entry.offset + LOCAL_HEADER + entry.name.toByteArray().size + MAX_LOCAL_EXTRA + entry.compressedSize - 1
        val end = if (fileSize > 0) rawEnd.coerceAtMost(fileSize - 1) else rawEnd
        if (end < entry.offset) return null
        val (bytes, _) = rangeRequest(client, headers, url, "${entry.offset}-$end")
        val dataStart = parseLocalHeaderDataStart(bytes) ?: return null
        val stop = dataStart + entry.compressedSize.toInt()
        val payload = if (stop <= bytes.size) {
            bytes.copyOfRange(dataStart, stop)
        } else {
            val payloadStart = entry.offset + dataStart
            val payloadEnd = payloadStart + entry.compressedSize - 1
            val exact = rangeRequest(client, headers, url, "$payloadStart-$payloadEnd").first
            if (exact.size < entry.compressedSize.toInt()) return null
            exact.copyOfRange(0, entry.compressedSize.toInt())
        }
        return decompress(entry.method, payload)
    }

    private suspend fun rangeRequest(
        client: OkHttpClient,
        headers: Headers,
        url: String,
        spec: String,
    ): Pair<ByteArray, Long?> {
        val req = Request.Builder()
            .url(url)
            .headers(headers)
            .header("Range", "bytes=$spec")
            .build()
        return client.newCall(req).awaitSuccess().use { response ->
            val bytes = response.body.bytes()
            val total = response.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                ?: if (response.code == 200) bytes.size.toLong() else null
            bytes to total
        }
    }

    private fun parseLocalHeaderDataStart(bytes: ByteArray): Int? {
        if (bytes.size < LOCAL_HEADER) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buf.getInt(0) != 0x04034b50) return null
        val nameLen = buf.getShort(26).toInt() and 0xffff
        val extraLen = buf.getShort(28).toInt() and 0xffff
        return LOCAL_HEADER + nameLen + extraLen
    }

    private fun decompress(method: Int, data: ByteArray): ByteArray? = when (method) {
        0 -> data
        8 -> inflate(data)
        else -> null
    }

    private fun readChannelBytes(channel: FileChannel, position: Long, length: Int): ByteArray {
        val buffer = ByteBuffer.allocate(length)
        var offset = position
        while (buffer.hasRemaining()) {
            val read = channel.read(buffer, offset)
            if (read <= 0) break
            offset += read
        }
        return if (buffer.position() == length) buffer.array() else buffer.array().copyOf(buffer.position())
    }

    private fun inflate(data: ByteArray): ByteArray {
        val inflater = Inflater(true)
        try {
            inflater.setInput(data)
            val out = ByteArrayOutputStream(data.size * 2)
            val chunk = ByteArray(64 * 1024)
            while (!inflater.finished()) {
                val n = inflater.inflate(chunk)
                if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                out.write(chunk, 0, n)
            }
            return out.toByteArray()
        } finally {
            inflater.end()
        }
    }
}
