// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.concat.editor.concat
import app.concat.editor.material.DownloadJob
import app.concat.editor.material.MaterialFilterState
import app.concat.editor.material.MaterialItem
import app.concat.editor.ui.components.ConcatIcon
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import app.concat.editor.ui.theme.Radii
import app.concat.editor.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.util.UUID

/**
 * 1:1 port of material-library-android 0.9.26 WorkBoard top rows
 * (quick scope chips incl. BK CUT "已分离音频" + "待解析", and count / sort / search-filter / multi-select bar).
 */
@Composable
internal fun MaterialWorkBoardHeader(
    filter: MaterialFilterState,
    resultCount: Int,
    pendingLinkCount: Int,
    selecting: Boolean,
    onSelectQuick: (Int) -> Unit,
    onOpenPendingLinks: () -> Unit,
    onResetAll: () -> Unit,
    onOpenSort: () -> Unit,
    onOpenFilter: () -> Unit,
    onEnterSelection: () -> Unit,
) {
    val activeFilters = filter.activeFilterCount()
    Column(Modifier.fillMaxWidth()) {
        // Row 1: Quick scope chips + 待解析
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MaterialFilterState.QUICK_SCOPES.forEachIndexed { idx, label ->
                val selected = filter.quick == idx
                Box(
                    Modifier
                        .heightIn(min = 36.dp)
                        .clip(RoundedCornerShape(Radii.md))
                        .background(if (selected) ConcatColors.accentSoft else Color.Transparent)
                        .clickable { onSelectQuick(idx) }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        label,
                        style = ConcatType.label.copy(
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = if (selected) ConcatColors.accent else ConcatColors.fgMuted,
                        maxLines = 1,
                    )
                }
            }
            Box(
                Modifier
                    .heightIn(min = 36.dp)
                    .clip(RoundedCornerShape(Radii.md))
                    .background(if (pendingLinkCount > 0) ConcatColors.launchRaised else Color.Transparent)
                    .clickable(onClick = onOpenPendingLinks)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (pendingLinkCount > 0) "待解析 $pendingLinkCount" else "待解析",
                    style = ConcatType.label.copy(fontSize = 13.sp),
                    color = if (pendingLinkCount > 0) ConcatColors.accent else ConcatColors.fgMuted,
                    maxLines = 1,
                )
            }
        }

        // Row 2: Count / Sort / Search-Filter / Multi-select (hidden during selection mode)
        if (!selecting) {
            val cfg = LocalConfiguration.current
            val compactLabels = cfg.screenWidthDp < (330f * cfg.fontScale)
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 40.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = if (activeFilters > 0) "$resultCount 条 ×" else "$resultCount 条",
                    style = ConcatType.label.copy(fontSize = if (compactLabels) 12.sp else 13.sp),
                    color = if (activeFilters > 0) ConcatColors.accent else ConcatColors.fgMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(Radii.sm))
                        .clickable(onClick = onResetAll)
                        .padding(vertical = 8.dp, horizontal = 4.dp),
                )
                val fullSortLabel = MaterialFilterState.SORT_LABELS.getOrElse(filter.sort) { "最近收录" } +
                    if (filter.asc) " ↑" else " ↓"
                val sortLabel = if (compactLabels) (if (filter.asc) "排序 ↑" else "排序 ↓") else fullSortLabel
                WorkBoardActionText(sortLabel, compact = compactLabels, onClick = onOpenSort)
                WorkBoardActionText(
                    when {
                        activeFilters > 0 -> "筛选 $activeFilters"
                        compactLabels -> "筛选"
                        else -> "搜索筛选"
                    },
                    compact = compactLabels,
                    highlighted = activeFilters > 0,
                    onClick = onOpenFilter,
                )
                WorkBoardActionText("多选", compact = compactLabels, onClick = onEnterSelection)
            }
        }
    }
}

/** Bottom multi-selection bar matching 0.9.26 WorkBoard.selection. */
@Composable
internal fun MaterialSelectionBar(
    totalCount: Int,
    selectedCount: Int,
    isTrash: Boolean,
    restricted: Boolean,
    onToggleSelectAll: () -> Unit,
    onOpenBatchActions: () -> Unit,
    onPrimaryAction: () -> Unit,
    onCancel: () -> Unit,
) {
    val cfg = LocalConfiguration.current
    val compactLabels = cfg.screenWidthDp < (330f * cfg.fontScale)
    val allSelected = totalCount > 0 && selectedCount == totalCount
    Row(
        Modifier
            .fillMaxWidth()
            .background(ConcatColors.launchPanel)
            .border(0.5.dp, ConcatColors.line)
            .padding(horizontal = Spacing.sm, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        WorkBoardActionText(
            if (allSelected) (if (compactLabels) "全不选" else "取消全选") else "全选",
            compact = compactLabels,
            onClick = onToggleSelectAll,
        )
        Text(
            if (compactLabels) "$selectedCount ⋯" else "已选 $selectedCount ⋯",
            style = ConcatType.label.copy(fontSize = if (compactLabels) 12.sp else 13.sp),
            color = if (selectedCount > 0) ConcatColors.accent else ConcatColors.fgDim,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(Radii.sm))
                .clickable(enabled = selectedCount > 0, onClick = onOpenBatchActions)
                .padding(horizontal = 6.dp, vertical = 8.dp),
        )
        val actionLabel = when {
            isTrash -> "管理"
            restricted -> "联网下载"
            compactLabels -> "下载"
            else -> "下载所选"
        }
        WorkBoardActionText(
            actionLabel,
            compact = compactLabels,
            enabled = selectedCount > 0,
            highlighted = selectedCount > 0,
            onClick = onPrimaryAction,
        )
        WorkBoardActionText("取消", compact = compactLabels, onClick = onCancel)
    }
}

@Composable
private fun WorkBoardActionText(
    label: String,
    compact: Boolean = false,
    enabled: Boolean = true,
    highlighted: Boolean = false,
    onClick: () -> Unit,
) {
    Text(
        label,
        style = ConcatType.label.copy(
            fontSize = if (compact) 12.sp else 13.sp,
            fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Medium,
        ),
        color = if (enabled) ConcatColors.accent else ConcatColors.fgDim,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .clip(RoundedCornerShape(Radii.sm))
            .clickable(enabled = enabled, onClick = onClick)
            .alpha(if (enabled) 1f else 0.45f)
            .padding(horizontal = if (compact) 5.dp else 8.dp, vertical = 8.dp),
    )
}

/** 1:1 port of WorkBoard.sort() bottom sheet (11 sort fields × desc/asc). */
@Composable
internal fun MaterialSortSheet(
    currentSort: Int,
    currentAsc: Boolean,
    onSelect: (sort: Int, asc: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    MaterialActionSheet(title = "排序", onDismiss = onDismiss) {
        MaterialFilterState.SORT_LABELS.forEachIndexed { idx, label ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 46.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(label, style = ConcatType.body.copy(fontSize = 15.sp), color = ConcatColors.fg, modifier = Modifier.weight(1f))
                for (asc in listOf(false, true)) {
                    val selected = idx == currentSort && asc == currentAsc
                    Box(
                        Modifier
                            .width(62.dp)
                            .height(38.dp)
                            .clip(RoundedCornerShape(Radii.md))
                            .background(if (selected) ConcatColors.accentSoft else Color.Transparent)
                            .clickable {
                                onSelect(idx, asc)
                                onDismiss()
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            if (asc) "升序" else "降序",
                            style = ConcatType.label.copy(fontSize = 13.sp),
                            color = if (selected) ConcatColors.accent else ConcatColors.fgMuted,
                        )
                    }
                }
            }
        }
    }
}

/** Query local speech index for multi-word required (AND across terms) and excluded (OR across terms). */
internal suspend fun querySpeechFilterMatches(
    api: app.concat.editor.api.ConcatApi,
    works: List<MaterialItem>,
    requiredText: String,
    excludedText: String,
): Triple<Map<String, Triple<String, Long, String>>, Set<String>, Set<String>> = withContext(Dispatchers.IO) {
    val reqTerms = requiredText.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.distinct()
    val excTerms = excludedText.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.distinct()
    if (reqTerms.isEmpty() && excTerms.isEmpty()) {
        return@withContext Triple(emptyMap(), emptySet(), emptySet())
    }
    val sources = JSONArray()
    works.filter { it.downloaded && !it.isAlbum }.forEach { m ->
        val file = m.primaryMediaPath ?: return@forEach
        sources.put(JSONObject().put("key", m.key).put("path", file).put("title", m.title))
    }
    if (sources.length() == 0) return@withContext Triple(emptyMap(), emptySet(), emptySet())

    suspend fun searchOne(term: String): Map<String, Triple<String, Long, String>> = runCatching {
        val response = api.request(
            JSONObject()
                .put("method", "material.analyze")
                .put("action", "search")
                .put("task", UUID.randomUUID().toString())
                .put("text", term)
                .put("sources", sources),
        ) as JSONObject
        val arr = response.optJSONArray("hits") ?: return@runCatching emptyMap()
        val out = linkedMapOf<String, Triple<String, Long, String>>()
        for (i in 0 until arr.length()) {
            val h = arr.getJSONObject(i)
            val k = h.getString("key")
            if (k !in out) {
                val line = h.getJSONObject("line")
                out[k] = Triple(h.optString("model"), line.optLong("start", -1L), line.optString("text"))
            }
        }
        out
    }.getOrDefault(emptyMap())

    val snippets = linkedMapOf<String, Triple<String, Long, String>>()
    var matchedKeys: Set<String>? = null
    for (term in reqTerms) {
        val hitMap = searchOne(term)
        for ((k, v) in hitMap) if (k !in snippets) snippets[k] = v
        matchedKeys = if (matchedKeys == null) hitMap.keys else matchedKeys.intersect(hitMap.keys)
    }
    val excludedKeys = hashSetOf<String>()
    for (term in excTerms) {
        excludedKeys.addAll(searchOne(term).keys)
    }
    val finalMatched = (matchedKeys ?: emptySet()) - excludedKeys
    Triple(snippets.filterKeys { it in finalMatched }, finalMatched, excludedKeys)
}

/**
 * 1:1 port of material-library-android 0.9.26 FilterPanel with live match count (including debounced speech search),
 * visual pickers, collapsible advanced sections, and speech-text search indicator.
 */
@Composable
internal fun MaterialFilterSheet(
    current: MaterialFilterState,
    allWorks: List<MaterialItem>,
    trash: List<MaterialItem>,
    jobsByKey: Map<String, DownloadJob>,
    speechMatchedKeys: Set<String>,
    onApply: (MaterialFilterState) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val api = context.concat.api
    var draft by remember(current) { mutableStateOf(current) }
    var multiPicker by remember { mutableStateOf<Triple<String, List<String>, Set<String>>?>(null) }
    var multiTarget by remember { mutableStateOf("") }
    var dateQuickKey by remember { mutableStateOf<Pair<String, String>?>(null) }

    var draftSpeechMatched by remember(current) { mutableStateOf(speechMatchedKeys) }
    var draftSpeechExcluded by remember(current) { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(draft.q, draft.include, draft.exclude, allWorks.size) {
        if (!draft.searchesSpeech) {
            draftSpeechMatched = emptySet()
            draftSpeechExcluded = emptySet()
            return@LaunchedEffect
        }
        delay(280)
        val (_, matched, excluded) = querySpeechFilterMatches(api, allWorks, "${draft.q} ${draft.include}", draft.exclude)
        draftSpeechMatched = matched
        draftSpeechExcluded = excluded
    }

    val valid = remember(draft) { draft.isValid() }
    val previewCount = remember(draft, allWorks, trash, jobsByKey, draftSpeechMatched, draftSpeechExcluded, valid) {
        if (!valid) -1 else draft.apply(allWorks, trash, jobsByKey, draftSpeechMatched, draftSpeechExcluded).size
    }
    val sheetTitle = if (!valid) "请检查范围或日期" else "搜索筛选 · $previewCount 条"

    MaterialActionSheet(
        title = sheetTitle,
        subtitle = if (draft.searchesSpeech) "同时检索作品资料与本机已提取口播" else null,
        onDismiss = onDismiss,
        footer = {
            SheetConfirmFooter(
                cancelLabel = "重置",
                confirmLabel = "应用",
                confirmEnabled = valid,
                onCancel = {
                    onReset()
                    onDismiss()
                },
                onConfirm = {
                    if (!valid) {
                        Toast.makeText(context, "请检查范围和日期", Toast.LENGTH_SHORT).show()
                        return@SheetConfirmFooter
                    }
                    onApply(draft)
                    onDismiss()
                },
            )
        },
    ) {
        FilterField("搜索作品、博主或文案", draft.q) { draft = draft.copy(q = it) }
        FilterField("同时包含，空格分隔", draft.include) { draft = draft.copy(include = it) }
        FilterField("排除词", draft.exclude) { draft = draft.copy(exclude = it) }

        FilterMultiRow("平台", draft.sites) {
            multiTarget = "sites"
            multiPicker = Triple("平台", MaterialFilterState.SITE_LABELS, draft.sites)
        }
        FilterMultiRow("作品类型", draft.types) {
            multiTarget = "types"
            multiPicker = Triple("作品类型", MaterialFilterState.TYPE_LABELS, draft.types)
        }
        FilterMultiRow("状态", draft.statuses) {
            multiTarget = "statuses"
            multiPicker = Triple("状态", MaterialFilterState.STATUS_LABELS, draft.statuses)
        }
        FilterMultiRow("画面", draft.aspects) {
            multiTarget = "aspects"
            multiPicker = Triple("画面", MaterialFilterState.ASPECT_LABELS, draft.aspects)
        }

        // Collapsible Section 1: 本机资源 (12 three-state toggles)
        FilterSection("本机资源", initiallyExpanded = draft.flags.isNotEmpty()) {
            MaterialFilterState.FLAG_LABELS.forEachIndexed { idx, label ->
                val state = draft.flags[idx]
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .clip(RoundedCornerShape(Radii.sm))
                        .clickable {
                            val next = draft.flags.toMutableMap()
                            when (state) {
                                null -> next[idx] = true
                                true -> next[idx] = false
                                false -> next.remove(idx)
                            }
                            draft = draft.copy(flags = next)
                        }
                        .padding(horizontal = 4.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(label, style = ConcatType.body, color = if (state != null) ConcatColors.accent else ConcatColors.fg, modifier = Modifier.weight(1f))
                    Text(
                        when (state) {
                            true -> "是"
                            false -> "否"
                            null -> "不限"
                        },
                        style = ConcatType.label,
                        color = if (state != null) ConcatColors.accent else ConcatColors.fgDim,
                    )
                }
            }
        }

        // Collapsible Section 2: 博主与标签
        val hasAuthorOrTag = draft.author.isNotBlank() || draft.authorId.isNotBlank() ||
            draft.category.isNotBlank() || draft.label.isNotBlank() || draft.tags.isNotBlank()
        FilterSection("博主与标签", initiallyExpanded = hasAuthorOrTag) {
            FilterField("博主", draft.author) { draft = draft.copy(author = it) }
            FilterField("博主编号", draft.authorId) { draft = draft.copy(authorId = it) }
            FilterField("分类", draft.category) { draft = draft.copy(category = it) }
            FilterField("个人标签", draft.label) { draft = draft.copy(label = it) }
            FilterField("话题", draft.tags) { draft = draft.copy(tags = it) }
        }

        // Collapsible Section 3: 导入来源
        val hasSource = draft.fileBatch.isNotBlank() || draft.recommendation.isNotEmpty() ||
            draft.batch.isNotBlank() || draft.keyword.isNotBlank() || draft.order.isNotBlank() ||
            draft.plan.isNotBlank() || draft.task.isNotBlank()
        FilterSection("导入来源", initiallyExpanded = hasSource) {
            if (draft.fileBatch.isNotBlank()) {
                SheetOptionRow("仅本次导入  ×", accent = true) { draft = draft.copy(fileBatch = "") }
            }
            FilterMultiRow("来源推荐", draft.recommendation) {
                multiTarget = "recommendation"
                multiPicker = Triple("来源推荐", MaterialFilterState.RECOMMENDATION_LABELS, draft.recommendation)
            }
            FilterField("批次", draft.batch) { draft = draft.copy(batch = it) }
            FilterField("来源关键词", draft.keyword) { draft = draft.copy(keyword = it) }
            FilterField("来源排序", draft.order) { draft = draft.copy(order = it) }
            FilterField("方案", draft.plan) { draft = draft.copy(plan = it) }
            FilterField("任务", draft.task) { draft = draft.copy(task = it) }
        }

        // Collapsible Section 4: 日期
        val hasDate = draft.sourceAt.isNotBlank() || draft.added.isNotBlank() ||
            draft.published.isNotBlank() || draft.time.isNotBlank()
        FilterSection("日期", initiallyExpanded = hasDate) {
            FilterDateField("来源采集时间", draft.sourceAt, { draft = draft.copy(sourceAt = it) }) {
                dateQuickKey = "sourceAt" to "来源采集时间"
            }
            FilterDateField("收录日期", draft.added, { draft = draft.copy(added = it) }) {
                dateQuickKey = "added" to "收录日期"
            }
            FilterDateField("发布日期", draft.published, { draft = draft.copy(published = it) }) {
                dateQuickKey = "published" to "发布日期"
            }
            FilterDateField("下载日期", draft.time, { draft = draft.copy(time = it) }) {
                dateQuickKey = "time" to "下载日期"
            }
        }

        // Collapsible Section 5: 数据与尺寸
        val hasMetrics = draft.metrics.values.any { it.isNotBlank() }
        FilterSection("数据与尺寸", initiallyExpanded = hasMetrics) {
            SheetNote("范围用 ~ 分隔（例如 100~5000），? 表示未知。")
            MaterialFilterState.METRIC_KEYS.forEachIndexed { idx, key ->
                val label = MaterialFilterState.METRIC_NAMES[idx]
                FilterField(label, draft.metrics[key].orEmpty()) { v ->
                    val next = draft.metrics.toMutableMap()
                    if (v.isBlank()) next.remove(key) else next[key] = v
                    draft = draft.copy(metrics = next)
                }
            }
        }
    }

    // Multi-select picker sub-sheet
    multiPicker?.let { (title, choices, currentSel) ->
        var picked by remember(title, currentSel) { mutableStateOf(currentSel) }
        MaterialActionSheet(
            title = title,
            onDismiss = { multiPicker = null },
            footer = {
                SheetConfirmFooter(
                    confirmLabel = "确定",
                    onCancel = { multiPicker = null },
                    onConfirm = {
                        draft = when (multiTarget) {
                            "sites" -> draft.copy(sites = picked, site = if (picked.isNotEmpty()) "" else draft.site)
                            "types" -> draft.copy(types = picked)
                            "statuses" -> draft.copy(statuses = picked)
                            "aspects" -> draft.copy(aspects = picked)
                            "recommendation" -> draft.copy(recommendation = picked)
                            else -> draft
                        }
                        multiPicker = null
                    },
                )
            },
        ) {
            choices.forEach { choice ->
                val isChecked = choice in picked
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 46.dp)
                        .clip(RoundedCornerShape(Radii.sm))
                        .clickable { picked = if (isChecked) picked - choice else picked + choice }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = isChecked, onCheckedChange = { picked = if (it) picked + choice else picked - choice })
                    Spacer(Modifier.width(6.dp))
                    Text(choice, style = ConcatType.body, color = ConcatColors.fg)
                }
            }
        }
    }

    // Date quick-range sub-sheet
    dateQuickKey?.let { (fieldKey, title) ->
        val today = LocalDate.now()
        val choices = listOf(
            "今天" to "$today~$today",
            "近 7 天" to "${today.minusDays(6)}~$today",
            "近 30 天" to "${today.minusDays(29)}~$today",
            "不限" to "",
        )
        MaterialActionSheet(title = title, onDismiss = { dateQuickKey = null }) {
            for ((label, value) in choices) {
                SheetOptionRow(label) {
                    draft = when (fieldKey) {
                        "sourceAt" -> draft.copy(sourceAt = value)
                        "added" -> draft.copy(added = value)
                        "published" -> draft.copy(published = value)
                        "time" -> draft.copy(time = value)
                        else -> draft
                    }
                    dateQuickKey = null
                }
            }
        }
    }
}

@Composable
private fun FilterSection(
    title: String,
    initiallyExpanded: Boolean,
    content: @Composable () -> Unit,
) {
    var open by remember { mutableStateOf(initiallyExpanded) }
    SheetDivider()
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 46.dp)
            .clip(RoundedCornerShape(Radii.sm))
            .clickable { open = !open }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = ConcatType.heading, color = ConcatColors.fg, modifier = Modifier.weight(1f))
        ConcatIcon(
            ConcatIcons.ChevronRight,
            tint = ConcatColors.fgMuted,
            size = 16.dp,
            modifier = Modifier.rotate(if (open) 90f else 0f),
        )
    }
    if (open) {
        Column(Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
            content()
        }
    }
}

@Composable
private fun FilterField(hint: String, value: String, onValueChange: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        if (value.isNotEmpty()) {
            Text(hint, style = ConcatType.caption, color = ConcatColors.fgDim, modifier = Modifier.padding(bottom = 3.dp))
        }
        BasicTextField(
            value = value,
            onValueChange = { onValueChange(it.take(256)) },
            singleLine = true,
            textStyle = ConcatType.body.copy(color = ConcatColors.fg),
            cursorBrush = SolidColor(ConcatColors.accent),
            modifier = Modifier.fillMaxWidth(),
            decorationBox = { inner ->
                Box(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 42.dp)
                        .clip(RoundedCornerShape(Radii.md))
                        .background(ConcatColors.launchField)
                        .border(1.dp, ConcatColors.line, RoundedCornerShape(Radii.md))
                        .padding(horizontal = Spacing.md, vertical = 10.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (value.isEmpty()) Text(hint, style = ConcatType.body, color = ConcatColors.fgDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    inner()
                }
            },
        )
    }
}

@Composable
private fun FilterMultiRow(label: String, selected: Set<String>, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 46.dp)
            .clip(RoundedCornerShape(Radii.sm))
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = ConcatType.body,
            color = if (selected.isNotEmpty()) ConcatColors.accent else ConcatColors.fg,
            modifier = Modifier.width(88.dp),
        )
        Text(
            if (selected.isEmpty()) "不限" else selected.joinToString("、"),
            style = ConcatType.body,
            color = if (selected.isNotEmpty()) ConcatColors.accent else ConcatColors.fgDim,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(6.dp))
        Text("▾", style = ConcatType.label, color = ConcatColors.fgDim)
    }
}

@Composable
private fun FilterDateField(label: String, value: String, onValueChange: (String) -> Unit, onQuickPick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .clip(RoundedCornerShape(Radii.sm))
            .clickable(onClick = onQuickPick)
            .padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = ConcatType.body, color = if (value.isNotBlank()) ConcatColors.accent else ConcatColors.fg, modifier = Modifier.weight(1f))
        Text("快捷选择 ▾", style = ConcatType.label, color = ConcatColors.accent)
    }
    FilterField("2026-01-01~2026-12-31", value, onValueChange)
}
