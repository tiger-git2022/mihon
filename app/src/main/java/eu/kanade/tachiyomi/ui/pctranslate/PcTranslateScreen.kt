package eu.kanade.tachiyomi.ui.pctranslate

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.presentation.glass.GlassScaffold
import eu.kanade.presentation.manga.components.MangaCover
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.pctranslate.PcItem
import eu.kanade.tachiyomi.data.pctranslate.PcState
import eu.kanade.tachiyomi.data.pctranslate.PcTransfer
import eu.kanade.tachiyomi.data.pctranslate.PcTranslateService
import eu.kanade.tachiyomi.data.pctranslate.PcTranslateWorker
import eu.kanade.tachiyomi.data.pctranslate.formatTransferBytes
import eu.kanade.tachiyomi.ui.manga.MangaScreen
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.launch
import mihon.app.di.appGraph
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.manga.model.Manga
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.ScrollbarLazyColumn
import tachiyomi.presentation.core.i18n.stringResource

/**
 * Fork: 「电脑翻译」 screen in Mihon, matching EhViewer's `PcTranslateScreen`:
 * manages pairing with EH 上传助手 on PC, shows queued / on-PC / failed / taken-back chapters, and lets users restore
 * or clean up `.cbz.orig` backups.
 */
object PcTranslateScreen : Screen() {

    private sealed interface ConfirmAction {
        data class RestoreOriginal(val item: PcItem) : ConfirmAction
        data class DeleteOriginal(val item: PcItem) : ConfirmAction
        data class DeleteAllOriginals(val items: List<PcItem>) : ConfirmAction
    }

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        val scope = rememberCoroutineScope()
        val service = remember { context.appGraph.pcTranslateService }

        val items by service.items.collectAsState()
        val transfer by service.transfer.collectAsState()
        var server by remember { mutableStateOf(service.server) }
        var keepOriginal by remember { mutableStateOf(service.keepOriginal) }
        var showPairDialog by remember { mutableStateOf(false) }
        var confirmAction by remember { mutableStateOf<ConfirmAction?>(null) }

        LaunchedEffect(Unit) {
            server = service.server
            PcTranslateWorker.start(context)
        }

        val sections = remember(items) {
            listOf(
                MR.strings.pc_translate_section_queued to PcState.QUEUED,
                MR.strings.pc_translate_section_on_pc to PcState.ON_PC,
                MR.strings.pc_translate_section_failed to PcState.FAILED,
                MR.strings.pc_translate_section_done to PcState.DONE,
            ).map { (titleRes, st) ->
                titleRes to items.values.filter { it.state == st }.sortedByDescending { it.time }
            }.filter { it.second.isNotEmpty() }
        }

        val findAgainText = stringResource(MR.strings.pc_translate_find_again)
        val deleteAllText = stringResource(MR.strings.pc_translate_delete_all_originals)
        val unpairText = stringResource(MR.strings.pc_translate_unpair)

        GlassScaffold(
            topBar = {
                AppBar(
                    title = stringResource(MR.strings.pc_translate),
                    navigateUp = navigator::pop,
                    actions = {
                        AppBarActions(
                            actions = buildList {
                                add(
                                    AppBar.OverflowAction(
                                        title = findAgainText,
                                        onClick = { showPairDialog = true },
                                    ),
                                )
                                add(
                                    AppBar.OverflowAction(
                                        title = deleteAllText,
                                        onClick = {
                                            scope.launch {
                                                val kept = service.itemsWithBackup()
                                                if (kept.isEmpty()) {
                                                    context.toast(
                                                        context.stringResource(MR.strings.pc_translate_no_originals),
                                                    )
                                                } else {
                                                    confirmAction = ConfirmAction.DeleteAllOriginals(kept)
                                                }
                                            }
                                        },
                                    ),
                                )
                                if (server != null) {
                                    add(
                                        AppBar.OverflowAction(
                                            title = unpairText,
                                            onClick = {
                                                scope.launch {
                                                    service.setServer(null)
                                                    server = null
                                                }
                                            },
                                        ),
                                    )
                                }
                            }.toImmutableList(),
                        )
                    },
                )
            },
        ) { paddingValues ->
            ScrollbarLazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = paddingValues,
            ) {
                item(key = "pc_server") {
                    val pc = server
                    ListItem(
                        headlineContent = { Text(stringResource(MR.strings.pc_translate_pc)) },
                        supportingContent = {
                            Text(
                                pc?.let { "${it.name} · ${it.host}:${it.port}" }
                                    ?: stringResource(MR.strings.pc_translate_no_pc),
                            )
                        },
                        modifier = Modifier.clickable {
                            if (pc == null) {
                                showPairDialog = true
                            } else {
                                PcTranslateWorker.start(context)
                            }
                        },
                    )
                }
                item(key = "keep_original") {
                    ListItem(
                        headlineContent = { Text(stringResource(MR.strings.pc_translate_keep_original)) },
                        supportingContent = { Text(stringResource(MR.strings.pc_translate_keep_original_summary)) },
                        trailingContent = {
                            Switch(
                                checked = keepOriginal,
                                onCheckedChange = {
                                    keepOriginal = it
                                    scope.launch { service.setKeepOriginal(it) }
                                },
                            )
                        },
                    )
                }
                if (sections.isEmpty()) {
                    item(key = "empty") {
                        Text(
                            text = stringResource(MR.strings.pc_translate_empty),
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 24.dp),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                sections.forEach { (sectionTitle, list) ->
                    item(key = "header_${sectionTitle.resourceId}") {
                        Text(
                            text = stringResource(sectionTitle, list.size),
                            modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                    items(list, key = { it.gid }) { item ->
                        val moving = transfer?.takeIf { it.gid == item.gid }
                        PcTranslateItemRow(
                            item = item,
                            moving = moving,
                            service = service,
                            onOpenManga = { navigator.push(MangaScreen(item.mangaId)) },
                            onRestoreClick = { confirmAction = ConfirmAction.RestoreOriginal(item) },
                            onDeleteBackupClick = { confirmAction = ConfirmAction.DeleteOriginal(item) },
                        )
                    }
                }
            }
        }

        if (showPairDialog) {
            PcTranslateDialogHost(
                forcePairOnly = true,
                onPaired = { srv -> server = srv },
                onDismiss = { showPairDialog = false },
            )
        }

        when (val action = confirmAction) {
            null -> Unit
            is ConfirmAction.RestoreOriginal -> {
                AlertDialog(
                    onDismissRequest = { confirmAction = null },
                    title = { Text(stringResource(MR.strings.pc_translate_restore)) },
                    text = { Text(stringResource(MR.strings.pc_translate_restore_confirm)) },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                confirmAction = null
                                scope.launch {
                                    if (service.restore(action.item.gid)) {
                                        context.toast(context.stringResource(MR.strings.pc_translate_restored))
                                    }
                                }
                            },
                        ) {
                            Text(stringResource(MR.strings.pc_translate_restore))
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmAction = null }) {
                            Text(stringResource(MR.strings.action_cancel))
                        }
                    },
                )
            }
            is ConfirmAction.DeleteOriginal -> {
                AlertDialog(
                    onDismissRequest = { confirmAction = null },
                    title = { Text(stringResource(MR.strings.pc_translate_delete_original)) },
                    text = { Text(stringResource(MR.strings.pc_translate_delete_original_confirm)) },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                confirmAction = null
                                scope.launch {
                                    if (service.deleteBackup(action.item.gid)) {
                                        context.toast(context.stringResource(MR.strings.pc_translate_deleted_original))
                                    }
                                }
                            },
                        ) {
                            Text(stringResource(MR.strings.pc_translate_delete_original))
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmAction = null }) {
                            Text(stringResource(MR.strings.action_cancel))
                        }
                    },
                )
            }
            is ConfirmAction.DeleteAllOriginals -> {
                AlertDialog(
                    onDismissRequest = { confirmAction = null },
                    title = { Text(stringResource(MR.strings.pc_translate_delete_original)) },
                    text = {
                        Text(stringResource(MR.strings.pc_translate_delete_all_originals_confirm, action.items.size))
                    },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                confirmAction = null
                                scope.launch {
                                    action.items.forEach { service.deleteBackup(it.gid) }
                                    context.toast(context.stringResource(MR.strings.pc_translate_deleted_original))
                                }
                            },
                        ) {
                            Text(stringResource(MR.strings.pc_translate_delete_original))
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmAction = null }) {
                            Text(stringResource(MR.strings.action_cancel))
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun PcTranslateItemRow(
    item: PcItem,
    moving: PcTransfer?,
    service: PcTranslateService,
    onOpenManga: () -> Unit,
    onRestoreClick: () -> Unit,
    onDeleteBackupClick: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val manga by produceState<Manga?>(null, item.mangaId) {
        value = runCatching { context.appGraph.getMangaWithChapters.awaitManga(item.mangaId) }.getOrNull()
    }
    val hasBackup by produceState(false, item.gid, item.backup, item.state) {
        value = item.backup != null && service.hasBackup(item)
    }

    Column {
        ListItem(
            leadingContent = {
                val m = manga
                val mod = Modifier.width(56.dp).aspectRatio(0.7f)
                if (m != null) {
                    MangaCover.Book(
                        data = m,
                        modifier = mod,
                        onClick = onOpenManga,
                    )
                } else {
                    Card(modifier = mod) {}
                }
            },
            headlineContent = { Text(text = item.title, maxLines = 2) },
            supportingContent = {
                val parts = buildList {
                    add("→ ${item.folder}")
                    if (moving != null) {
                        val bytes = formatTransferBytes(context, moving)
                        add(
                            stringResource(
                                if (moving.sending) MR.strings.pc_translate_sending else MR.strings.pc_translate_taking,
                                bytes,
                            ),
                        )
                    }
                    if (item.pages > 0 && item.state == PcState.ON_PC) {
                        add(stringResource(MR.strings.pc_translate_translated_of, item.translated, item.pages))
                    }
                    if (item.state == PcState.DONE && item.pages > 0) {
                        add(stringResource(MR.strings.pc_translate_pages, item.pages))
                    }
                    item.message?.let { add(it) }
                    if (item.state == PcState.DONE && hasBackup) {
                        add(stringResource(MR.strings.pc_translate_has_backup))
                    }
                }
                Text(text = parts.joinToString(" · "))
            },
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    when (item.state) {
                        PcState.FAILED -> {
                            TextButton(onClick = { scope.launch { service.retry(item.gid) } }) {
                                Text(stringResource(MR.strings.pc_translate_retry))
                            }
                        }
                        PcState.ON_PC -> if (item.message?.startsWith("取回失败") == true) {
                            TextButton(onClick = { scope.launch { service.retry(item.gid) } }) {
                                Text(stringResource(MR.strings.pc_translate_retry))
                            }
                        }
                        PcState.DONE -> if (hasBackup) {
                            TextButton(onClick = onDeleteBackupClick) {
                                Text(stringResource(MR.strings.pc_translate_delete_original))
                            }
                            TextButton(onClick = onRestoreClick) {
                                Text(stringResource(MR.strings.pc_translate_restore))
                            }
                        }
                        else -> Unit
                    }
                    TextButton(onClick = { scope.launch { service.remove(item.gid) } }) {
                        Text(
                            stringResource(
                                if (item.state == PcState.QUEUED || item.state == PcState.ON_PC) {
                                    MR.strings.pc_translate_cancel
                                } else {
                                    MR.strings.pc_translate_remove
                                },
                            ),
                        )
                    }
                }
            },
        )
        if (moving != null) {
            if (moving.total > 0) {
                LinearProgressIndicator(
                    progress = { moving.done.toFloat() / moving.total },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
            }
        }
    }
}
