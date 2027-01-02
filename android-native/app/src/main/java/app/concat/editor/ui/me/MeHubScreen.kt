// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.me

import android.content.ClipData
import android.content.ClipboardManager
import android.text.format.Formatter
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.concat.editor.api.ProjectInfo
import app.concat.editor.api.ProjectTemplate
import app.concat.editor.api.TemplateLibrary
import app.concat.editor.concat
import app.concat.editor.material.MaterialSite
import app.concat.editor.material.PlatformSession
import app.concat.editor.quickcut.TransparentTextPreset
import app.concat.editor.settings.LocalMobileLocale
import app.concat.editor.settings.SubtitleRules
import app.concat.editor.ui.components.ChoiceChip
import app.concat.editor.ui.components.ConcatIcon
import app.concat.editor.ui.components.IconAction
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.material.MaterialRoute
import app.concat.editor.ui.material.decodeBoundedImageBitmap
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import app.concat.editor.ui.theme.Radii
import app.concat.editor.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Tab 4 ("我"): Personal Assets Hub aggregating Favorites, Native Templates (shared data source with Tab 1),
 * Copy Library (imported 人设.txt + Material Study Drafts), Material Library summary, Edit Projects list,
 * Work Table & Platform Accounts, plus the unchanged original SettingsScreen entry at top-right.
 */
@Composable
fun MeHubScreen(
    onOpenSettings: () -> Unit,
    onOpenTemplates: () -> Unit,
    onOpenProject: (String) -> Unit,
    onJumpToMaterials: () -> Unit,
    onJumpToEdit: () -> Unit,
    onSendToQuickCut: (List<String>, String?, String?, String?) -> Unit,
    onOpenBgmLibrary: () -> Unit,
    onOpenMaterialRoute: (MaterialRoute) -> Unit,
) {
    val context = LocalContext.current
    val app = context.concat
    val locale = LocalMobileLocale.current
    var librariesReady by remember(app) { mutableStateOf(false) }
    var filter by rememberSaveable { mutableStateOf("all") } // all, fav, templates, copies, materials, projects
    var templates by remember { mutableStateOf<List<ProjectTemplate>>(emptyList()) }
    var projects by remember { mutableStateOf<List<ProjectInfo>>(emptyList()) }
    var rules by remember(app) { mutableStateOf(SubtitleRules.read(app)) }
    var rulesOpen by rememberSaveable { mutableStateOf(false) }
    var accountDialog by remember { mutableStateOf(false) }
    var signedIn by remember { mutableStateOf<Set<MaterialSite>?>(null) }

    // CookieManager can bootstrap Chromium. Opening Settings must never require it.
    LaunchedEffect(accountDialog) {
        if (accountDialog) {
            signedIn = withContext(Dispatchers.IO) {
                MaterialSite.entries.filterTo(linkedSetOf()) {
                    it != MaterialSite.LOCAL && PlatformSession.hasSession(it)
                }
            }
        }
    }

    LaunchedEffect(app) {
        // First access also constructs the lazy stores and parses their indexes.
        withContext(Dispatchers.IO) {
            app.materials.reload()
            app.copyLibrary.reload()
            app.bgmLibrary.reload()
        }
        librariesReady = true
        val loadedTemplates = withContext(Dispatchers.IO) { runCatching { TemplateLibrary(app.api).list() }.getOrDefault(emptyList()) }
        val loadedProjects = withContext(Dispatchers.IO) { runCatching { app.api.listProjects() }.getOrDefault(emptyList()) }
        templates = loadedTemplates
        projects = loadedProjects
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(ConcatColors.page)
            .padding(horizontal = Spacing.lg),
    ) {
        // Top Header: "我" + exact original BK CUT Settings icon (opens unchanged SettingsScreen)
        Row(
            Modifier.fillMaxWidth().padding(top = Spacing.md, bottom = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                locale.text("bkcut.me.title"),
                style = ConcatType.display,
                color = ConcatColors.fg,
                modifier = Modifier.weight(1f),
            )
            IconAction(ConcatIcons.Settings, locale.text("common.settings"), onClick = onOpenSettings)
        }

        // Filter capsules
        val tabs = remember(locale.code) {
            listOf(
                "all" to locale.text("bkcut.me.all"),
                "fav" to locale.text("bkcut.me.favorites"),
                "templates" to locale.text("bkcut.me.templates"),
                "copies" to locale.text("bkcut.me.copies"),
                "materials" to locale.text("bkcut.me.materials"),
                "projects" to locale.text("bkcut.me.projects"),
            )
        }
        LazyRow(
            Modifier.fillMaxWidth().padding(bottom = Spacing.md),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            items(tabs, key = { it.first }) { (code, label) ->
                ChoiceChip(label, selected = filter == code, onClick = { filter = code })
            }
        }

        if (!librariesReady) {
            EmptyGroupNote("正在加载…")
            return@Column
        }
        val materialUi by app.materials.state.collectAsStateWithLifecycle()
        val copyPacks by app.copyLibrary.packs.collectAsStateWithLifecycle()
        val favPresets by app.copyLibrary.favoritePresets.collectAsStateWithLifecycle()
        val bgmTracks by app.bgmLibrary.tracks.collectAsStateWithLifecycle()
        val studyDrafts = remember(materialUi.allWorks) { app.materials.allStudyDrafts() }
        val materialCount = locale.text("bkcut.me.countItems", materialUi.downloadedWorks.size.toString())
        val materialSummary = "$materialCount · ${Formatter.formatShortFileSize(context, materialUi.totalBytes)}"
        val totalCopyCount = copyPacks.sumOf { it.lines.size } + studyDrafts.size
        val favBgms = remember(bgmTracks) { bgmTracks.filter { it.favorite || it.pinned } }
        val favPacks = remember(copyPacks) { copyPacks.filter { it.favorite || it.pinned } }
        val favCount = materialUi.favorites.size + favPresets.size + favBgms.size + favPacks.size

        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(bottom = Spacing.xxl),
            verticalArrangement = Arrangement.spacedBy(Spacing.md),
        ) {
            // Favorites strip
            if (filter == "all" || filter == "fav") {
                item {
                    SectionTitle(locale.text("bkcut.me.favorites"), favCount.toString())
                }
                item {
                    if (favCount == 0) {
                        EmptyGroupNote("暂无收藏")
                    } else {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                            items(materialUi.favorites, key = { "m:${it.key}" }) { item ->
                                Column(
                                    Modifier
                                        .width(118.dp)
                                        .clip(RoundedCornerShape(Radii.md))
                                        .background(ConcatColors.launchPanel)
                                        .border(1.dp, ConcatColors.line, RoundedCornerShape(Radii.md))
                                        .clickable { onOpenMaterialRoute(MaterialRoute.Feed(item.key)) }
                                        .padding(8.dp),
                                ) {
                                    Box(
                                        Modifier.fillMaxWidth().height(74.dp).clip(RoundedCornerShape(Radii.sm)).background(ConcatColors.launchRaised),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        val path = item.thumbFile?.absolutePath
                                        key(path) {
                                            val bmp by produceState<ImageBitmap?>(null) {
                                                if (path != null) value = withContext(Dispatchers.IO) {
                                                    decodeBoundedImageBitmap(path, maxDim = 512)
                                                }
                                            }
                                            bmp?.let { Image(it, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
                                                ?: ConcatIcon(ConcatIcons.Film, tint = ConcatColors.fgDim, size = 20.dp)
                                        }
                                    }
                                    Spacer(Modifier.height(6.dp))
                                    Text(item.title, style = ConcatType.label, color = ConcatColors.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(item.site.labelZh, style = ConcatType.badge, color = ConcatColors.fgDim)
                                }
                            }
                            items(TransparentTextPreset.entries.filter { it.id in favPresets }, key = { "p:${it.id}" }) { preset ->
                                Column(
                                    Modifier
                                        .width(118.dp)
                                        .clip(RoundedCornerShape(Radii.md))
                                        .background(ConcatColors.launchPanel)
                                        .border(1.dp, ConcatColors.line, RoundedCornerShape(Radii.md))
                                        .clickable { onSendToQuickCut(emptyList(), null, preset.id, null) }
                                        .padding(8.dp),
                                ) {
                                    Box(
                                        Modifier.fillMaxWidth().height(74.dp).clip(RoundedCornerShape(Radii.sm)).background(ConcatColors.launchRaised),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text("Aa", fontSize = 24.sp, color = ConcatColors.accent, style = ConcatType.display)
                                    }
                                    Spacer(Modifier.height(6.dp))
                                    Text(locale.text(preset.nameKey), style = ConcatType.label, color = ConcatColors.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("样式", style = ConcatType.badge, color = ConcatColors.fgDim)
                                }
                            }
                            items(favBgms, key = { "b:${it.id}" }) { bgm ->
                                Column(
                                    Modifier
                                        .width(118.dp)
                                        .clip(RoundedCornerShape(Radii.md))
                                        .background(ConcatColors.launchPanel)
                                        .border(1.dp, ConcatColors.line, RoundedCornerShape(Radii.md))
                                        .clickable { onSendToQuickCut(emptyList(), null, null, bgm.path) }
                                        .padding(8.dp),
                                ) {
                                    Box(
                                        Modifier.fillMaxWidth().height(74.dp).clip(RoundedCornerShape(Radii.sm)).background(ConcatColors.launchRaised),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        ConcatIcon(ConcatIcons.Music, tint = ConcatColors.accent, size = 26.dp)
                                    }
                                    Spacer(Modifier.height(6.dp))
                                    Text(bgm.name, style = ConcatType.label, color = ConcatColors.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(if (bgm.pinned) "置顶 · ${bgm.durationLabel}" else bgm.durationLabel, style = ConcatType.badge, color = ConcatColors.fgDim)
                                }
                            }
                            items(favPacks, key = { "cp:${it.id}" }) { pack ->
                                Column(
                                    Modifier
                                        .width(118.dp)
                                        .clip(RoundedCornerShape(Radii.md))
                                        .background(ConcatColors.launchPanel)
                                        .border(1.dp, ConcatColors.line, RoundedCornerShape(Radii.md))
                                        .clickable { onSendToQuickCut(emptyList(), pack.lines.firstOrNull(), null, null) }
                                        .padding(8.dp),
                                ) {
                                    Box(
                                        Modifier.fillMaxWidth().height(74.dp).clip(RoundedCornerShape(Radii.sm)).background(ConcatColors.launchRaised),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        ConcatIcon(ConcatIcons.Book, tint = ConcatColors.accent, size = 24.dp)
                                    }
                                    Spacer(Modifier.height(6.dp))
                                    Text(pack.name, style = ConcatType.label, color = ConcatColors.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(if (pack.pinned) "置顶 · ${pack.lines.size} 条" else "${pack.lines.size} 条", style = ConcatType.badge, color = ConcatColors.fgDim)
                                }
                            }
                        }
                    }
                }
            }

            // Overview Apple-Notes-style grouped card
            if (filter == "all") {
                item { SectionTitle(locale.text("bkcut.me.assetsGroup"), "") }
                item {
                    MeCardGroup {
                        MeRow(
                            icon = ConcatIcons.Slot,
                            title = locale.text("bkcut.me.templates"),
                            value = locale.text("bkcut.me.countTemplates", templates.size.toString()),
                            onClick = onOpenTemplates,
                        )
                        HorizontalDivider(Modifier.padding(start = 48.dp), color = ConcatColors.line)
                        MeRow(
                            icon = ConcatIcons.Book,
                            title = locale.text("bkcut.me.copies"),
                            value = "${copyPacks.size} 份 · $totalCopyCount 条",
                            onClick = { filter = "copies" },
                        )
                        HorizontalDivider(Modifier.padding(start = 48.dp), color = ConcatColors.line)
                        MeRow(
                            icon = ConcatIcons.Import,
                            title = locale.text("bkcut.me.materials"),
                            value = materialSummary,
                            onClick = onJumpToMaterials,
                        )
                        HorizontalDivider(Modifier.padding(start = 48.dp), color = ConcatColors.line)
                        MeRow(
                            icon = ConcatIcons.Music,
                            title = locale.text("bkcut.quickcut.bgmLibrary"),
                            value = "${bgmTracks.size} 首",
                            onClick = onOpenBgmLibrary,
                        )
                        HorizontalDivider(Modifier.padding(start = 48.dp), color = ConcatColors.line)
                        MeRow(
                            icon = ConcatIcons.Film,
                            title = locale.text("bkcut.me.projects"),
                            value = locale.text("bkcut.me.countProjects", projects.size.toString()),
                            onClick = onJumpToEdit,
                        )
                        HorizontalDivider(Modifier.padding(start = 48.dp), color = ConcatColors.line)
                        MeRow(
                            icon = ConcatIcons.TextMark,
                            title = "字幕违禁词",
                            value = if (rules.enabled) "${rules.pairs.size} 条" else "已关闭",
                            onClick = { rulesOpen = true },
                        )
                    }
                }

                item { SectionTitle(locale.text("bkcut.me.tools"), "") }
                item {
                    val activeAccounts = signedIn?.joinToString(" · ") { it.labelZh }
                    MeCardGroup {
                        MeRow(
                            icon = ConcatIcons.Dopesheet,
                            title = locale.text("bkcut.me.tableAndLists"),
                            value = "CSV / ZIP",
                            onClick = { onOpenMaterialRoute(MaterialRoute.WorkTable()) },
                        )
                        HorizontalDivider(Modifier.padding(start = 48.dp), color = ConcatColors.line)
                        MeRow(
                            icon = ConcatIcons.Lock,
                            title = locale.text("bkcut.me.platformAccounts"),
                            value = activeAccounts?.ifEmpty { "去登录" } ?: "查看登录状态",
                            onClick = { accountDialog = true },
                        )
                    }
                }
            }

            // Expanded single-category views
            if (filter == "templates") {
                item {
                    MeCardGroup {
                        MeRow(ConcatIcons.Slot, locale.text("mediaPane.templates"), locale.text("bkcut.me.countTemplates", templates.size.toString()), onClick = onOpenTemplates)
                    }
                }
                items(templates, key = { it.path }) { tpl ->
                    MeCardGroup {
                        MeRow(ConcatIcons.Slot, tpl.name, "${tpl.width}×${tpl.height} · ${tpl.slots.size} 槽", onClick = onOpenTemplates)
                    }
                }
            }

            if (filter == "copies") {
                if (copyPacks.isEmpty() && studyDrafts.isEmpty()) {
                    item { EmptyGroupNote("暂无文案，可在快剪导入 人设.txt 或在刷片页写学习稿") }
                }
                items(copyPacks, key = { "pack:${it.id}" }) { pack ->
                    MeCardGroup {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { onSendToQuickCut(emptyList(), pack.lines.firstOrNull(), null, null) }
                                .padding(Spacing.md),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    (if (pack.pinned) "[置顶] " else "") + pack.name,
                                    style = ConcatType.heading,
                                    color = if (pack.pinned) ConcatColors.accent else ConcatColors.fg,
                                )
                                Text(pack.lines.firstOrNull().orEmpty(), style = ConcatType.caption, color = ConcatColors.fgMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            Spacer(Modifier.width(Spacing.sm))
                            Text("${pack.lines.size} 条 ›", style = ConcatType.label, color = ConcatColors.accent)
                        }
                    }
                }
                items(studyDrafts, key = { "study:${it.first.key}" }) { (item, draft) ->
                    MeCardGroup {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("学习稿", draft))
                                    Toast.makeText(context, "已复制学习稿，可送入快剪", Toast.LENGTH_SHORT).show()
                                    onSendToQuickCut(item.editableMediaPaths, draft, null, null)
                                }
                                .padding(Spacing.md),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("学习稿 · ${item.title}", style = ConcatType.heading, color = ConcatColors.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(draft, style = ConcatType.caption, color = ConcatColors.fgMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            Spacer(Modifier.width(Spacing.sm))
                            Text("快剪 ›", style = ConcatType.label, color = ConcatColors.accent)
                        }
                    }
                }
            }

            if (filter == "materials") {
                item {
                    MeCardGroup {
                        MeRow(
                            ConcatIcons.Import,
                            locale.text("bkcut.material.title"),
                            materialSummary,
                            onClick = onJumpToMaterials,
                        )
                    }
                }
            }

            if (filter == "projects") {
                if (projects.isEmpty()) {
                    item { EmptyGroupNote(locale.text("bkcut.mobile.noProjectsYet")) }
                } else {
                    items(projects, key = { it.path }) { proj ->
                        MeCardGroup {
                            MeRow(ConcatIcons.Film, proj.name, "${proj.width}×${proj.height}", onClick = { onOpenProject(proj.path) })
                        }
                    }
                }
            }
        }
    }

    if (rulesOpen) {
        SubtitleRulesDialog(rules, { rulesOpen = false }) {
            it.save(app)
            rules = it
            rulesOpen = false
        }
    }
    if (accountDialog) {
        AlertDialog(
            onDismissRequest = { accountDialog = false },
            containerColor = ConcatColors.launchRaised,
            title = { Text(locale.text("bkcut.me.platformAccounts"), style = ConcatType.title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (site in MaterialSite.entries.filterNot { it == MaterialSite.LOCAL }) {
                        val ok = signedIn?.contains(site)
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(Radii.md))
                                .clickable {
                                    accountDialog = false
                                    onOpenMaterialRoute(MaterialRoute.Login(site))
                                }
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(site.labelZh, style = ConcatType.body, color = ConcatColors.fg, modifier = Modifier.weight(1f))
                            Text(when (ok) { true -> "已登录"; false -> "登录"; null -> "查询中…" },
                                style = ConcatType.label, color = if (ok == true) ConcatColors.accent else ConcatColors.fgDim)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { accountDialog = false }) { Text(locale.text("common.cancel")) } },
        )
    }
}

@Composable
private fun SectionTitle(title: String, count: String) {
    Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = ConcatType.heading, color = ConcatColors.fgMuted)
        if (count.isNotEmpty()) {
            Text("  $count", style = ConcatType.label, color = ConcatColors.fgDim)
        }
    }
}

@Composable
private fun MeCardGroup(content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radii.lg))
            .background(ConcatColors.launchPanel)
            .border(1.dp, ConcatColors.line, RoundedCornerShape(Radii.lg)),
    ) {
        content()
    }
}

@Composable
private fun MeRow(icon: ImageVector, title: String, value: String, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.md, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ConcatIcon(icon, tint = ConcatColors.accent, size = 19.dp)
        Spacer(Modifier.width(Spacing.md))
        Text(title, style = ConcatType.body, color = ConcatColors.fg, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (value.isNotEmpty()) {
            Text(value, style = ConcatType.label, color = ConcatColors.fgMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.width(6.dp))
        }
        ConcatIcon(ConcatIcons.ChevronRight, tint = ConcatColors.fgDim, size = 15.dp)
    }
}

@Composable
private fun EmptyGroupNote(text: String) {
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radii.lg))
            .background(ConcatColors.launchPanel)
            .border(1.dp, ConcatColors.line, RoundedCornerShape(Radii.lg))
            .padding(Spacing.lg),
    ) {
        Text(text, style = ConcatType.label, color = ConcatColors.fgDim)
    }
}
