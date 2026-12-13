package eu.kanade.tachiyomi.ui.more

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import eu.kanade.domain.base.BasePreferences
import eu.kanade.tachiyomi.extension.util.ExtensionInstaller
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.util.storage.getUriCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@AssistedInject
class NewUpdateScreenModel(
    @Assisted changelogInfo: String,
    @Assisted private val downloadLink: String,
    private val context: Context,
    private val network: NetworkHelper,
    private val preferences: BasePreferences,
) : ViewModel() {

    val state: StateFlow<NewUpdateScreenModel.State>
        field = MutableStateFlow<NewUpdateScreenModel.State>(State(changelogInfo = changelogInfo))

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(changelogInfo: String, downloadLink: String): NewUpdateScreenModel
    }

    private val apkFile: File
        get() = File(context.externalCacheDir, "update.apk")

    private var downloadJob: Job? = null

    fun startDownload() {
        if (downloadJob?.isActive == true) return

        downloadJob = viewModelScope.launch {
            state.update { it.copy(downloadProgress = 0, stage = Stage.Downloading) }
            try {
                withContext(Dispatchers.IO) { downloadApk() }
                state.update { it.copy(downloadProgress = 100, stage = Stage.Downloaded) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e)
                apkFile.delete()
                state.update { it.copy(stage = Stage.Failed) }
            }
        }
    }

    private suspend fun downloadApk() {
        apkFile.parentFile?.mkdirs()
        apkFile.delete()

        val directLink = UpdateSpeedPolicy.toDirectGithubUrl(downloadLink)
        if (directLink == null) {
            downloadFrom(downloadLink, abortIfSlowProxy = false, directProbe = false)
            return
        }

        try {
            downloadFrom(downloadLink, abortIfSlowProxy = true, directProbe = false)
        } catch (e: CancellationException) {
            throw e
        } catch (_: ProxySlowException) {
            // Keep already-downloaded bytes and resume from GitHub directly; if GitHub is unreachable (no VPN),
            // return to the proxy without the slow-proxy speed floor so the download still finishes.
            try {
                downloadFrom(directLink, abortIfSlowProxy = false, directProbe = true)
            } catch (directError: CancellationException) {
                throw directError
            } catch (_: Exception) {
                downloadFrom(downloadLink, abortIfSlowProxy = false, directProbe = false)
            }
        } catch (_: Exception) {
            apkFile.delete()
            state.update { it.copy(downloadProgress = 0) }
            downloadFrom(directLink, abortIfSlowProxy = false, directProbe = false)
        }
    }

    private suspend fun downloadFrom(
        url: String,
        abortIfSlowProxy: Boolean,
        directProbe: Boolean,
    ) {
        var retriedAfterRangeError = false
        while (true) {
            val saved = if (apkFile.isFile) apkFile.length() else 0L
            val retryFromStart = downloadOnce(
                url = url,
                saved = saved,
                abortIfSlowProxy = abortIfSlowProxy,
                directProbe = directProbe,
            )
            if (!retryFromStart) return
            if (retriedAfterRangeError) throw IOException("HTTP 416")
            retriedAfterRangeError = true
            apkFile.delete()
            state.update { it.copy(downloadProgress = 0) }
        }
    }

    private suspend fun downloadOnce(
        url: String,
        saved: Long,
        abortIfSlowProxy: Boolean,
        directProbe: Boolean,
    ): Boolean = coroutineScope {
        val client = network.client.newBuilder()
            .cache(null)
            .apply {
                if (directProbe) {
                    connectTimeout(UpdateSpeedPolicy.DIRECT_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    readTimeout(UpdateSpeedPolicy.DIRECT_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                } else {
                    connectTimeout(15, TimeUnit.SECONDS)
                    readTimeout(30, TimeUnit.SECONDS)
                }
            }
            .build()
        val request = GET(url).newBuilder()
            .apply {
                if (saved > 0) header("Range", "bytes=$saved-")
            }
            .build()
        val call = client.newCall(request)
        val bytesThisAttempt = AtomicLong(0L)
        val abortedForSlowProxy = AtomicBoolean(false)
        val slowAbortSpeed = AtomicLong(0L)
        val cancelHandle = coroutineContext.job.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        val slowWatchdog = if (abortIfSlowProxy) {
            launch {
                val samples = ArrayDeque<Long>()
                var seconds = 0
                while (true) {
                    delay(1_000L)
                    seconds++
                    samples.addLast(bytesThisAttempt.get())
                    if (samples.size > UpdateSpeedPolicy.SPEED_WINDOW_SECONDS + 1) {
                        samples.removeFirst()
                    }
                    if (samples.size <= UpdateSpeedPolicy.SPEED_WINDOW_SECONDS) continue
                    val speed = (samples.last() - samples.first()) / UpdateSpeedPolicy.SPEED_WINDOW_SECONDS
                    if (UpdateSpeedPolicy.shouldAbortSlowProxy(seconds, speed)) {
                        slowAbortSpeed.set(speed)
                        abortedForSlowProxy.set(true)
                        call.cancel()
                        break
                    }
                }
            }
        } else {
            null
        }

        try {
            var lastReportedProgress = -1
            var lastTick = 0L
            call.execute().use { response ->
                if (response.code == 416 && saved > 0) {
                    return@coroutineScope true
                }
                val append = saved > 0 && response.code == 206
                if (response.code != 200 && !append) {
                    throw IOException("HTTP ${response.code}")
                }
                val startOffset = if (append) saved else 0L
                val body = response.body
                val contentLength = body.contentLength()
                val totalLength = if (contentLength > 0) startOffset + contentLength else -1L
                body.byteStream().use { input ->
                    FileOutputStream(apkFile, append).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            ensureActive()
                            if (abortedForSlowProxy.get()) {
                                throw ProxySlowException(slowAbortSpeed.get())
                            }
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            val received = bytesThisAttempt.addAndGet(read.toLong())
                            if (totalLength > 0) {
                                val progress = (100L * (startOffset + received) / totalLength)
                                    .toInt()
                                    .coerceIn(0, 100)
                                val now = System.currentTimeMillis()
                                if (progress != lastReportedProgress && (now - lastTick >= 200L || progress == 100)) {
                                    lastReportedProgress = progress
                                    lastTick = now
                                    state.update { it.copy(downloadProgress = progress) }
                                }
                            }
                        }
                    }
                }
                if (contentLength > 0 && bytesThisAttempt.get() != contentLength) {
                    if (abortedForSlowProxy.get()) {
                        throw ProxySlowException(slowAbortSpeed.get())
                    }
                    throw IOException("Incomplete download (${bytesThisAttempt.get()} / $contentLength)")
                }
            }
            false
        } catch (e: IOException) {
            ensureActive()
            if (abortedForSlowProxy.get()) {
                throw ProxySlowException(slowAbortSpeed.get())
            }
            throw e
        } finally {
            slowWatchdog?.cancel()
            cancelHandle.dispose()
        }
    }

    fun skipUpdate(versionName: String) {
        downloadJob?.cancel()
        preferences.skippedAppUpdate.set(versionName)
    }

    fun installUpdate() {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkFile.getUriCompat(context), ExtensionInstaller.APK_MIME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION
        }
        context.startActivity(intent)
    }

    @Immutable
    data class State(
        val changelogInfo: String,
        val downloadProgress: Int = 0,
        val stage: Stage = Stage.Available,
    )

    internal object UpdateSpeedPolicy {
        const val PROXY_GITHUB_PREFIX = "https://gh.19890704.xyz/github/"
        const val PROXY_MIN_SPEED_BYTES_PER_SEC = 200L * 1024
        const val PROXY_SLOW_WARMUP_SECONDS = 8
        const val SPEED_WINDOW_SECONDS = 5
        const val DIRECT_PROBE_TIMEOUT_SECONDS = 10L

        fun toDirectGithubUrl(url: String): String? =
            if (url.startsWith(PROXY_GITHUB_PREFIX)) {
                "https://github.com/" + url.removePrefix(PROXY_GITHUB_PREFIX)
            } else {
                null
            }

        fun shouldAbortSlowProxy(seconds: Int, speedBytesPerSec: Long): Boolean =
            seconds >= PROXY_SLOW_WARMUP_SECONDS && speedBytesPerSec < PROXY_MIN_SPEED_BYTES_PER_SEC
    }

    private class ProxySlowException(speed: Long) : IOException("Proxy download too slow ($speed B/s)")

    enum class Stage {
        Available,
        Downloading,
        Downloaded,
        Failed,
    }
}
