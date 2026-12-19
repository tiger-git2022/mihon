package eu.kanade.tachiyomi.data.pctranslate

import android.app.PendingIntent
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.text.format.Formatter
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkerParameters
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.app.di.appGraph
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR

private const val WORK_NAME = "PcTranslateWork"
private const val CHANNEL_ID = "pc_translate"
private const val NOTIFICATION_ID = 0x0D61
private const val RESULT_NOTIFICATION_ID = 0x0D62
private const val MAX_ROUNDS = 20

/**
 * Fork: sends queued downloaded chapters to the PC and takes back packed translated CBZs.
 * Enters foreground notification ONLY while a file transfer is actively moving, so no sticky notification lingers while
 * waiting for OCR/translation on the PC; checks again whenever the app enters the foreground or `PcTranslateScreen` opens.
 */
class PcTranslateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val service = applicationContext.appGraph.pcTranslateService
        var status: String? = null
        var shown: PcTransfer? = null
        var inForeground = false

        suspend fun updateForeground() {
            if (status == null && !inForeground) return
            inForeground = true
            runCatching {
                shown = service.transfer.value
                setForeground(buildForegroundInfo(applicationContext, service, status, shown))
            }.onFailure { logcat(LogPriority.WARN, it) }
        }

        val ticker = launch {
            while (isActive) {
                delay(1000)
                if (inForeground && service.transfer.value != shown) updateForeground()
            }
        }

        val doneBefore = service.items.value.values.count { it.state == PcState.DONE }
        var rounds = 0
        while (rounds++ < MAX_ROUNDS) {
            val roundStart = System.currentTimeMillis()
            val reached = try {
                service.runOnce { title ->
                    status = title
                    updateForeground()
                }
            } catch (e: PcAuthException) {
                logcat(LogPriority.WARN, e)
                service.setServer(null)
                notifyResult(applicationContext, applicationContext.stringResource(MR.strings.pc_translate_unpaired))
                break
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e)
                false
            }
            status = null
            if (inForeground) updateForeground()
            val queuedMeanwhile = service.items.value.values.any {
                it.state == PcState.QUEUED && it.message == null && it.time >= roundStart
            }
            if (!reached || !queuedMeanwhile) break
        }
        ticker.cancel()
        val taken = service.items.value.values.count { it.state == PcState.DONE } - doneBefore
        if (taken > 0) {
            notifyResult(
                applicationContext,
                applicationContext.stringResource(MR.strings.pc_translate_taken_back, taken),
            )
        }
        Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo =
        buildForegroundInfo(applicationContext, applicationContext.appGraph.pcTranslateService, null, null)

    companion object {
        fun start(context: Context) {
            val service = context.appGraph.pcTranslateService
            if (service.server == null || !service.hasWork()) return
            context.workManager.enqueueUniqueWork(
                WORK_NAME,
                ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<PcTranslateWorker>().build(),
            )
        }

        fun init(context: Context) {
            val appContext = context.applicationContext
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_START) {
                        runCatching { start(appContext) }.onFailure { logcat(LogPriority.WARN, it) }
                    }
                },
            )
        }
    }
}

private fun ensureChannel(context: Context) {
    NotificationManagerCompat.from(context).createNotificationChannel(
        NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(context.stringResource(MR.strings.pc_translate))
            .build(),
    )
}

private fun openAppIntent(context: Context): PendingIntent? =
    context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
        PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE)
    }

private fun buildForegroundInfo(
    context: Context,
    service: PcTranslateService,
    movingTitle: String?,
    transfer: PcTransfer?,
): ForegroundInfo {
    ensureChannel(context)
    val items = service.items.value.values
    val queued = items.count { it.state == PcState.QUEUED }
    val onPc = items.count { it.state == PcState.ON_PC }
    val text = movingTitle?.let {
        when (transfer?.sending) {
            true -> context.stringResource(MR.strings.pc_translate_sending, it)
            false -> context.stringResource(MR.strings.pc_translate_taking, it)
            null -> it
        }
    } ?: context.stringResource(MR.strings.pc_translate_notification, queued, onPc)

    val notification = NotificationCompat.Builder(context, CHANNEL_ID)
        .setSmallIcon(android.R.drawable.stat_notify_sync)
        .setContentTitle(context.stringResource(MR.strings.pc_translate))
        .setContentText(text)
        .apply {
            if (movingTitle != null && transfer != null) {
                setProgress(100, transfer.percent.coerceAtLeast(0), transfer.percent < 0)
                setSubText(formatTransferBytes(context, transfer))
            }
        }
        .setContentIntent(openAppIntent(context))
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setSilent(true)
        .setCategory(NotificationCompat.CATEGORY_PROGRESS)
        .build()

    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    } else {
        ForegroundInfo(NOTIFICATION_ID, notification)
    }
}

fun formatTransferBytes(context: Context, transfer: PcTransfer): String {
    val done = Formatter.formatShortFileSize(context, transfer.done)
    return if (transfer.total > 0) {
        context.stringResource(
            MR.strings.pc_translate_progress,
            done,
            Formatter.formatShortFileSize(context, transfer.total),
            transfer.percent,
        )
    } else {
        done
    }
}

@Suppress("MissingPermission")
private fun notifyResult(context: Context, message: String) {
    if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
    ensureChannel(context)
    val notification = NotificationCompat.Builder(context, CHANNEL_ID)
        .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
        .setContentTitle(context.stringResource(MR.strings.pc_translate))
        .setContentText(message)
        .setContentIntent(openAppIntent(context))
        .setAutoCancel(true)
        .build()
    NotificationManagerCompat.from(context).notify(RESULT_NOTIFICATION_ID, notification)
}
