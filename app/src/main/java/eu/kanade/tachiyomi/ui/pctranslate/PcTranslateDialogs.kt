package eu.kanade.tachiyomi.ui.pctranslate

import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.data.pctranslate.PcAuthException
import eu.kanade.tachiyomi.data.pctranslate.PcClient
import eu.kanade.tachiyomi.data.pctranslate.PcFolders
import eu.kanade.tachiyomi.data.pctranslate.PcFound
import eu.kanade.tachiyomi.data.pctranslate.PcHttpException
import eu.kanade.tachiyomi.data.pctranslate.PcServer
import eu.kanade.tachiyomi.data.pctranslate.PcState
import eu.kanade.tachiyomi.data.pctranslate.PcTranslateWorker
import eu.kanade.tachiyomi.data.pctranslate.SendableChapter
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.launch
import mihon.app.di.appGraph
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import java.io.IOException
import java.time.LocalDate

private sealed interface PcSendStep {
    data object Preparing : PcSendStep
    data object SearchingPc : PcSendStep
    data class PickPc(val found: List<PcFound>) : PcSendStep
    data class InputAddress(val initial: String) : PcSendStep
    data class InputPairCode(val pc: PcFound, val error: String? = null) : PcSendStep
    data class PickFolder(
        val server: PcServer,
        val folders: PcFolders,
        val today: String,
        val targets: List<SendableChapter>,
        val totalBytes: Long,
    ) : PcSendStep
    data class InputCustomFolder(
        val server: PcServer,
        val today: String,
        val targets: List<SendableChapter>,
    ) : PcSendStep
}

/**
 * Fork: interactive Compose host for pairing with EH 上传助手 on PC (`forcePairOnly = true`) or sending downloaded
 * chapters of [manga] to a PC batch folder.
 */
@Composable
fun PcTranslateDialogHost(
    manga: Manga? = null,
    chaptersToSend: List<Chapter> = emptyList(),
    totalChaptersOfManga: Int = 1,
    mangasToSend: List<Manga> = emptyList(),
    forcePairOnly: Boolean = false,
    onPaired: (PcServer) -> Unit = {},
    onQueued: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val service = remember { context.appGraph.pcTranslateService }
    val scope = rememberCoroutineScope()
    var step by remember { mutableStateOf<PcSendStep>(PcSendStep.Preparing) }
    var sendables by remember { mutableStateOf<List<SendableChapter>>(emptyList()) }
    var sendableMangaCount by remember { mutableIntStateOf(0) }
    var skippedCount by remember { mutableIntStateOf(0) }
    val isBatchMangaMode = mangasToSend.isNotEmpty()

    suspend fun proceedWithServer(server: PcServer) {
        if (forcePairOnly || (manga == null && !isBatchMangaMode)) {
            onPaired(server)
            PcTranslateWorker.start(context)
            onDismiss()
            return
        }
        try {
            val folders = PcClient.folders(server)
            val bytes = service.sizeOf(sendables)
            val today = folders.suggest.ifEmpty { LocalDate.now().toString() }
            step = PcSendStep.PickFolder(server, folders, today, sendables, bytes)
        } catch (_: PcAuthException) {
            service.setServer(null)
            step = PcSendStep.SearchingPc
            val found = runCatching { PcClient.discover() }.getOrDefault(emptyList())
            step = when (found.size) {
                0 -> PcSendStep.InputAddress("${server.host}:${server.port}")
                1 -> PcSendStep.InputPairCode(found.single())
                else -> PcSendStep.PickPc(found)
            }
        } catch (e: IOException) {
            context.toast(context.stringResource(MR.strings.pc_translate_unreachable, e.message ?: "IO error"))
            onDismiss()
        }
    }

    suspend fun startDiscovery() {
        step = PcSendStep.SearchingPc
        val found = runCatching { PcClient.discover() }.getOrDefault(emptyList())
        val known = service.server
        when (found.size) {
            0 -> step = PcSendStep.InputAddress(known?.let { "${it.host}:${it.port}" }.orEmpty())
            1 -> {
                val pc = found.single()
                if (known != null && known.id.isNotEmpty() && known.id == pc.id) {
                    val moved = known.copy(host = pc.host, port = pc.port)
                    service.setServer(moved)
                    proceedWithServer(moved)
                } else {
                    step = PcSendStep.InputPairCode(pc)
                }
            }
            else -> step = PcSendStep.PickPc(found)
        }
    }

    LaunchedEffect(Unit) {
        if (!forcePairOnly) {
            if (isBatchMangaMode) {
                val batch = service.filterSendableMangas(mangasToSend)
                if (batch.targets.isEmpty()) {
                    context.toast(context.stringResource(MR.strings.pc_translate_none_sendable))
                    onDismiss()
                    return@LaunchedEffect
                }
                sendables = batch.targets
                sendableMangaCount = batch.sendableMangaCount
                skippedCount = batch.skippedMangaCount
            } else if (manga != null) {
                val filtered = service.filterSendable(manga, chaptersToSend, totalChaptersOfManga)
                if (filtered.isEmpty()) {
                    context.toast(context.stringResource(MR.strings.pc_translate_none_sendable))
                    onDismiss()
                    return@LaunchedEffect
                }
                sendables = filtered
                sendableMangaCount = 1
                skippedCount = chaptersToSend.size - filtered.size
            }
        }
        val currentServer = service.server
        if (!forcePairOnly && currentServer != null) {
            proceedWithServer(currentServer)
        } else {
            startDiscovery()
        }
    }

    when (val current = step) {
        PcSendStep.Preparing, PcSendStep.SearchingPc -> {
            AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text(stringResource(MR.strings.pc_translate)) },
                text = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.padding(end = 16.dp))
                        Text(stringResource(MR.strings.pc_translate_searching))
                    }
                },
                confirmButton = {
                    TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) }
                },
            )
        }

        is PcSendStep.PickPc -> {
            var selected by remember { mutableIntStateOf(0) }
            AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text(stringResource(MR.strings.pc_translate_pick_pc)) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        current.found.forEachIndexed { idx, pc ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { selected = idx }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = selected == idx, onClick = { selected = idx })
                                Text("${pc.name}（${pc.host}）")
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val pc = current.found[selected]
                            val known = service.server
                            if (known != null && known.id.isNotEmpty() && known.id == pc.id) {
                                scope.launch {
                                    val moved = known.copy(host = pc.host, port = pc.port)
                                    service.setServer(moved)
                                    proceedWithServer(moved)
                                }
                            } else {
                                step = PcSendStep.InputPairCode(pc)
                            }
                        },
                    ) {
                        Text(stringResource(MR.strings.action_ok))
                    }
                },
                dismissButton = {
                    TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) }
                },
            )
        }

        is PcSendStep.InputAddress -> {
            var text by remember { mutableStateOf(current.initial) }
            AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text(stringResource(MR.strings.pc_translate_not_found)) },
                text = {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        label = { Text(stringResource(MR.strings.pc_translate_address)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val address = text.trim()
                            if (address.isEmpty()) {
                                onDismiss()
                            } else {
                                val colon = address.lastIndexOf(':')
                                val port = address.substring(colon + 1).toIntOrNull()
                                    ?.takeIf { colon > 0 && address.count { ch -> ch == ':' } == 1 }
                                val host = if (port != null) address.substring(0, colon) else address
                                step = PcSendStep.InputPairCode(
                                    PcFound(name = host, host = host, port = port ?: PcClient.DEFAULT_PORT, id = ""),
                                )
                            }
                        },
                    ) {
                        Text(stringResource(MR.strings.action_ok))
                    }
                },
                dismissButton = {
                    TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) }
                },
            )
        }

        is PcSendStep.InputPairCode -> {
            var code by remember(current.pc, current.error) { mutableStateOf("") }
            var pairing by remember { mutableStateOf(false) }
            AlertDialog(
                onDismissRequest = { if (!pairing) onDismiss() },
                title = { Text(stringResource(MR.strings.pc_translate_pair_title, current.pc.name)) },
                text = {
                    Column {
                        if (current.error != null) {
                            Text(
                                text = current.error,
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Spacer(Modifier.height(8.dp))
                        }
                        OutlinedTextField(
                            value = code,
                            onValueChange = { code = it },
                            label = { Text(stringResource(MR.strings.pc_translate_pair_hint)) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = !pairing && code.isNotBlank(),
                        onClick = {
                            pairing = true
                            scope.launch {
                                try {
                                    val srv = PcClient.pair(
                                        current.pc.host,
                                        current.pc.port,
                                        code,
                                        service.deviceName(),
                                    )
                                    service.setServer(srv)
                                    context.toast(context.stringResource(MR.strings.pc_translate_paired_with, srv.name))
                                    proceedWithServer(srv)
                                } catch (e: PcHttpException) {
                                    pairing = false
                                    step = PcSendStep.InputPairCode(
                                        current.pc,
                                        context.stringResource(MR.strings.pc_translate_pair_failed, e.message ?: "403"),
                                    )
                                } catch (e: IOException) {
                                    pairing = false
                                    context.toast(
                                        context.stringResource(MR.strings.pc_translate_unreachable, e.message ?: "IO"),
                                    )
                                    onDismiss()
                                }
                            }
                        },
                    ) {
                        Text(stringResource(MR.strings.action_ok))
                    }
                },
                dismissButton = {
                    TextButton(enabled = !pairing, onClick = onDismiss) {
                        Text(stringResource(MR.strings.action_cancel))
                    }
                },
            )
        }

        is PcSendStep.PickFolder -> {
            val names = remember(current.folders) { current.folders.folders.map { it.name } }
            val otherLabel = stringResource(MR.strings.pc_translate_other_folder)
            val newFolderLabel = stringResource(MR.strings.pc_translate_new_folder, current.today)
            val newFolderSub = stringResource(MR.strings.pc_translate_new_folder_default)
            val rows = remember(current.folders, current.today) {
                buildList {
                    if (current.today !in names) add(Triple(current.today, newFolderLabel, newFolderSub))
                    current.folders.folders.forEach { f ->
                        val sub = if (f.untranslated > 0) {
                            context.stringResource(MR.strings.pc_translate_folder_untranslated, f.count, f.untranslated)
                        } else {
                            context.stringResource(MR.strings.pc_translate_folder_count, f.count)
                        }
                        add(Triple(f.name, f.name, sub))
                    }
                    add(Triple("", otherLabel, ""))
                }
            }
            val initial = remember(rows) {
                val last = service.lastFolder(current.today)
                rows.indexOfFirst { it.first == last }.takeIf { it >= 0 } ?: 0
            }
            var selected by remember { mutableIntStateOf(initial) }
            val formattedBytes = Formatter.formatShortFileSize(context, current.totalBytes)
            val summary = if (isBatchMangaMode) {
                stringResource(
                    MR.strings.pc_translate_send_manga_summary,
                    current.server.name,
                    sendableMangaCount,
                    current.targets.size,
                    formattedBytes,
                ) + if (skippedCount > 0) {
                    stringResource(MR.strings.pc_translate_send_manga_skipped_hint, skippedCount)
                } else {
                    ""
                }
            } else {
                stringResource(
                    MR.strings.pc_translate_send_summary,
                    current.server.name,
                    current.targets.size,
                    formattedBytes,
                )
            }
            AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text(stringResource(MR.strings.pc_translate_send_title)) },
                text = {
                    Column {
                        Text(
                            text = summary,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(bottom = 8.dp),
                        )
                        Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                            rows.forEachIndexed { idx, (_, title, sub) ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { selected = idx }
                                        .padding(vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    RadioButton(selected = selected == idx, onClick = { selected = idx })
                                    Column {
                                        Text(text = title, style = MaterialTheme.typography.bodyLarge)
                                        if (sub.isNotEmpty()) {
                                            Text(text = sub, style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val chosen = rows[selected].first
                            if (chosen.isEmpty()) {
                                step = PcSendStep.InputCustomFolder(current.server, current.today, current.targets)
                            } else {
                                scope.launch {
                                    service.enqueue(current.targets, chosen, current.today)
                                    val msg = if (isBatchMangaMode) {
                                        context.stringResource(
                                            MR.strings.pc_translate_queued_mangas,
                                            sendableMangaCount,
                                            current.targets.size,
                                            chosen,
                                        ) + if (skippedCount > 0) {
                                            context.stringResource(MR.strings.pc_translate_skipped_mangas, skippedCount)
                                        } else {
                                            ""
                                        }
                                    } else {
                                        context.stringResource(
                                            MR.strings.pc_translate_queued,
                                            current.targets.size,
                                            chosen,
                                        ) + if (skippedCount > 0) {
                                            context.stringResource(MR.strings.pc_translate_skipped, skippedCount)
                                        } else {
                                            ""
                                        }
                                    }
                                    context.toast(msg)
                                    onQueued()
                                    onDismiss()
                                }
                            }
                        },
                    ) {
                        Text(stringResource(MR.strings.pc_translate_send_button))
                    }
                },
                dismissButton = {
                    TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) }
                },
            )
        }

        is PcSendStep.InputCustomFolder -> {
            var folderName by remember { mutableStateOf(current.today) }
            AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text(stringResource(MR.strings.pc_translate_other_folder)) },
                text = {
                    OutlinedTextField(
                        value = folderName,
                        onValueChange = { folderName = it },
                        label = { Text(stringResource(MR.strings.pc_translate_folder_name)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val finalFolder = folderName.trim().ifEmpty { current.today }
                            scope.launch {
                                service.enqueue(current.targets, finalFolder, current.today)
                                val msg = if (isBatchMangaMode) {
                                    context.stringResource(
                                        MR.strings.pc_translate_queued_mangas,
                                        sendableMangaCount,
                                        current.targets.size,
                                        finalFolder,
                                    ) + if (skippedCount > 0) {
                                        context.stringResource(MR.strings.pc_translate_skipped_mangas, skippedCount)
                                    } else {
                                        ""
                                    }
                                } else {
                                    context.stringResource(
                                        MR.strings.pc_translate_queued,
                                        current.targets.size,
                                        finalFolder,
                                    ) + if (skippedCount > 0) {
                                        context.stringResource(MR.strings.pc_translate_skipped, skippedCount)
                                    } else {
                                        ""
                                    }
                                }
                                context.toast(msg)
                                onQueued()
                                onDismiss()
                            }
                        },
                    ) {
                        Text(stringResource(MR.strings.pc_translate_send_button))
                    }
                },
                dismissButton = {
                    TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) }
                },
            )
        }
    }
}

/** Compact chapter-row badge showing PC translation status and live transfer percentage. */
@Composable
fun PcTranslateChapterBadge(chapterId: Long, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val service = remember { context.appGraph.pcTranslateService }
    val items by service.items.collectAsState()
    val transfer by service.transfer.collectAsState()
    val item = remember(items, chapterId) { items.values.firstOrNull { it.chapterId == chapterId } } ?: return
    val moving = transfer?.takeIf { it.gid == item.gid }
    val colors = MaterialTheme.colorScheme
    val (text, container, content) = when {
        moving != null -> Triple(
            stringResource(
                if (moving.sending) MR.strings.pc_translate_badge_sending else MR.strings.pc_translate_badge_taking,
                moving.percent.coerceAtLeast(0),
            ),
            colors.primaryContainer,
            colors.onPrimaryContainer,
        )
        item.state == PcState.QUEUED && item.message != null ->
            Triple(
                stringResource(MR.strings.pc_translate_badge_retrying),
                colors.errorContainer,
                colors.onErrorContainer,
            )
        item.state == PcState.QUEUED ->
            Triple(
                stringResource(MR.strings.pc_translate_badge_queued),
                colors.secondaryContainer,
                colors.onSecondaryContainer,
            )
        item.state == PcState.ON_PC ->
            Triple(
                stringResource(MR.strings.pc_translate_badge_on_pc),
                colors.primaryContainer,
                colors.onPrimaryContainer,
            )
        item.state == PcState.DONE ->
            Triple(
                stringResource(MR.strings.pc_translate_badge_done),
                colors.tertiaryContainer,
                colors.onTertiaryContainer,
            )
        item.state == PcState.FAILED ->
            Triple(stringResource(MR.strings.pc_translate_badge_failed), colors.errorContainer, colors.onErrorContainer)
        else -> return
    }
    Text(
        text = text,
        modifier = modifier
            .clip(RoundedCornerShape(4.dp))
            .background(container)
            .padding(vertical = 1.dp, horizontal = 6.dp),
        color = content,
        style = MaterialTheme.typography.labelSmall,
        maxLines = 1,
    )
}
