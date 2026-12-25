package com.galiais.agent.ui

import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationSummary
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.visibleInInbox

internal const val FILTER_ALL = "all"
internal const val FILTER_ACTIVE = "active"

internal fun engineFilterKey(engineId: String): String = "engine:$engineId"

internal data class ConversationFilterChip(
    val key: String,
    val label: String,
    val count: Int,
    val emphasizeWarning: Boolean = false,
)

internal fun shouldShowConversationFilterBar(
    totalCount: Int,
    chips: List<ConversationFilterChip>,
    selectedFilter: String,
): Boolean = selectedFilter != FILTER_ALL || (totalCount >= 3 && chips.size > 1)

internal fun ensureSelectedFilterChip(
    chips: List<ConversationFilterChip>,
    selectedFilter: String,
): List<ConversationFilterChip> {
    if (selectedFilter == FILTER_ALL || chips.any { it.key == selectedFilter }) return chips

    val label = when {
        selectedFilter == FILTER_ACTIVE -> "进行中"
        selectedFilter.startsWith("engine:") -> EngineKind.of(selectedFilter.removePrefix("engine:")).label
        else -> return chips
    }
    // Keep an empty selection next to "全部" so its scope and reset remain visible.
    val selectedChip = ConversationFilterChip(selectedFilter, label, 0)
    return chips.take(1) + selectedChip + chips.drop(1)
}

internal fun buildConversationFilterChips(
    summaries: List<ConversationSummary>,
    pendingKeys: Set<ConversationKey>,
    selectedFilter: String = FILTER_ALL,
    searching: Boolean = false,
): List<ConversationFilterChip> {
    val unique = summaries.asSequence().filter { searching || it.visibleInInbox(pendingKeys) }
        .distinctBy { it.key.route }.toList()
    val activeCount = unique.count { it.running || it.key in pendingKeys }
    val pendingCount = unique.count { it.key in pendingKeys }
    val engineCounts = unique.groupingBy { it.key.engine }.eachCount()

    return buildList {
        add(ConversationFilterChip(FILTER_ALL, "全部", unique.size))
        if (activeCount > 0) {
            add(ConversationFilterChip(FILTER_ACTIVE, "进行中", activeCount, emphasizeWarning = pendingCount > 0))
        }
        // A selected engine still needs its real count when it is the only idle engine left.
        if (engineCounts.size >= 2 || activeCount > 0 || engineCounts.keys.any { engineFilterKey(it.id) == selectedFilter }) {
            val orderedEngines = engineCounts.entries.sortedWith(
                compareBy<Map.Entry<EngineKind, Int>> {
                    when (it.key.id) {
                        "codex" -> 0
                        "claude" -> 1
                        "antigravity" -> 2
                        else -> 3
                    }
                }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.key.label }.thenBy { it.key.id },
            )
            orderedEngines.forEach { (engine, count) ->
                add(ConversationFilterChip(engineFilterKey(engine.id), engine.label, count))
            }
        }
    }
}

internal fun filterConversations(
    summaries: List<ConversationSummary>,
    filterKey: String,
    query: String,
    pendingKeys: Set<ConversationKey>,
    historyResults: Boolean = false,
): List<ConversationSummary> {
    val term = query.trim()
    return summaries.distinctBy { it.key.route }.filter { summary ->
        if (!historyResults && term.isEmpty() && !summary.visibleInInbox(pendingKeys)) return@filter false
        val matchesFilter = when {
            filterKey == FILTER_ACTIVE -> summary.running || summary.key in pendingKeys
            filterKey.startsWith("engine:") -> summary.key.engine.id == filterKey.removePrefix("engine:")
            else -> true // "all" and unknown saved filters both show all conversations.
        }
        matchesFilter && (
            term.isEmpty() ||
                summary.title.contains(term, ignoreCase = true) ||
                summary.preview.contains(term, ignoreCase = true) ||
                summary.cwd?.contains(term, ignoreCase = true) == true ||
                summary.tag?.contains(term, ignoreCase = true) == true ||
                summary.gitBranch?.contains(term, ignoreCase = true) == true ||
                summary.key.engine.label.contains(term, ignoreCase = true)
            )
    }
}

internal fun groupConversationsByProject(
    filtered: List<ConversationSummary>,
    configuredProjects: List<String>,
    activeFilterOrSearch: Boolean,
    unassignedProjectKey: String,
): List<Pair<String, List<ConversationSummary>>> {
    fun normalize(cwd: String?): String = cwd?.trim()?.trimEnd('/')?.ifEmpty { "/" } ?: unassignedProjectKey

    val byDirectory = filtered.groupBy { normalize(it.cwd) }
    val orderedDirectories = linkedSetOf<String>()
    configuredProjects.forEach { orderedDirectories += normalize(it) }
    orderedDirectories += byDirectory.keys
    return orderedDirectories.mapNotNull { directory ->
        val sessions = byDirectory[directory].orEmpty()
        if (sessions.isEmpty() && (activeFilterOrSearch || directory == unassignedProjectKey)) null
        else directory to sessions
    }
}

@androidx.compose.runtime.Immutable
internal data class ConversationListProjection(
    val filtered: List<ConversationSummary> = emptyList(),
    val projectGroups: List<Pair<String, List<ConversationSummary>>> = emptyList(),
)

/** 单次原子计算过滤结果与项目分组，消除删除会话时多级异步状态分帧提交造成的列表撕裂。 */
internal fun buildConversationListProjection(
    scopedSummaries: List<ConversationSummary>,
    filterKey: String,
    query: String,
    pendingKeys: Set<ConversationKey>,
    configuredProjects: List<String>,
    activeFilterOrSearch: Boolean,
    unassignedProjectKey: String,
): ConversationListProjection {
    val filtered = filterConversations(scopedSummaries, filterKey, query, pendingKeys)
    val groups = groupConversationsByProject(filtered, configuredProjects, activeFilterOrSearch, unassignedProjectKey)
    return ConversationListProjection(filtered = filtered, projectGroups = groups)
}

internal fun shouldComputeConversationProjectionSync(
    itemCount: Int,
    query: String,
): Boolean = if (query.isBlank()) itemCount <= 2_000 else itemCount <= 600

/**
 * 仅在稳态列表增删/折叠时开启临界阻尼位移动效；
 * 冷启动首屏、系统减弱动效、输入搜索词以及切换筛选/工作区范围的当帧保持零延迟直切，防止整屏卡片乱飞。
 */
internal fun shouldAnimateConversationListPlacement(
    initialSyncDone: Boolean,
    reducedMotion: Boolean,
    query: String,
    filterChangedThisFrame: Boolean,
): Boolean = initialSyncDone && !reducedMotion && query.isBlank() && !filterChangedThisFrame
