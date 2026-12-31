package me.rerere.rikkahub.data.ai.tools.selector

import android.content.Context
import android.util.Log
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.ai.mcp.McpDegradedEvent
import me.rerere.rikkahub.data.ai.mcp.McpRecoveredEvent
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.uuid.Uuid

/**
 * R38 本地 JSONL 埋点：`filesDir/tool_router/events.jsonl`。
 * 记录每次注入模式、候选分数、截断标记、router_miss 与自愈分类；文件超过 2MB 轮转一份 `.1`。
 *
 * [recordUserText] 为 false 时事件里不写用户消息，导出时也去掉旧事件里已有的
 */
class ToolRouterLogger(
    context: Context,
    private val recordUserText: () -> Boolean,
) {
    private val directory = File(context.filesDir, "tool_router")
    private val file = File(directory, "events.jsonl")
    private val eventsFiles: List<File>
        get() = listOf(File(directory, "events.jsonl.1"), file)
    private val appVersion: String = "${BuildConfig.VERSION_NAME}/${BuildConfig.VERSION_CODE}"

    fun logSelection(
        conversationId: String,
        snapshot: ConversationRoutingSnapshot?,
        result: ToolSelectionResult,
        command: ExplicitToolCommand?,
        availableCount: Int,
        manifest: ToolManifest = ToolManifest.EMPTY,
        injectedSchemaTokens: Int = 0,
        fullBaselineTokens: Int = 0,
        fullEscapeExtraTokens: Int? = null,
        fallbackBaselineTokens: Int? = null,
        skillMapping: SkillMappingReport? = null,
        toolsJsonBaselineChars: Map<String, Int> = emptyMap(),
    ) {
        val json = baseEvent("selection", conversationId, snapshot).apply {
            put("mode", result.mode.name.lowercase())
            put("full_escape_reason", result.fullEscapeReason?.wireName ?: JSONObject.NULL)
            put("fallback_sources", JSONArray(result.fallbackSources))
            put("command", command?.let { it::class.simpleName } ?: JSONObject.NULL)
            put("over_k", result.overK)
            put("named_servers", JSONArray(result.namedServers.toList()))
            put("available_count", availableCount)
            put("injected", JSONArray(result.selectedNames))
            put("tools_changed", result.toolListChanged ?: JSONObject.NULL)
            put("matched_keywords", mapToJson(result.matchedKeywords.mapValues { it.value }))
            put("scores", mapToJson(result.scores))
            put("truncated_by_domain", JSONArray(result.truncatedByDomain))
            put("truncated_by_k", JSONArray(result.truncatedByK))
            put("truncated_domains", JSONArray(result.truncatedDomains.toList()))
            put("no_keyword_tool", JSONArray(result.noKeywordTools))
            put("expanded_families", JSONArray(result.expandedFamilies.toList()))
            put("intent_packages", JSONArray(result.matchedIntentPackages))
            put("source_counts", mapToJson(result.selectedBySource.map { it.key.name to it.value.size }.toMap()))
            // R38.6 ① 清单成本与 ④ fallback 成本分账字段
            put("manifest_injected", manifest.injected)
            put("manifest_tool_count", manifest.toolCount)
            put("manifest_chars", manifest.chars)
            put("manifest_token_est", manifest.tokenEst)
            put("manifest_prompt_token_est", manifest.promptTokenEst)
            put("request_tools_token_est", manifest.requestToolsTokenEst)
            put("estimator_version", ToolRouterCost.VERSION)
            put("injected_schema_token_est", injectedSchemaTokens)
            put("full_baseline_token_est", fullBaselineTokens)
            put("full_escape_extra_tokens_est", fullEscapeExtraTokens ?: JSONObject.NULL)
            put("fallback_baseline_token_est", fallbackBaselineTokens ?: JSONObject.NULL)
            // R38.7 #4：五后端完整 tools JSON 字符基线（字段级长度换算，不重新序列化 schema）
            if (toolsJsonBaselineChars.isNotEmpty()) {
                put("tools_json_baseline_chars", mapToJson(toolsJsonBaselineChars))
            }
            // R38.7：技能→工具映射核对结果（无声明技能 / 声明了不可用或不存在工具名）
            if (skillMapping != null) {
                put("skill_mapping_status", mapToJson(skillMapping.statusBySkill))
                put("skill_resolved_tools", JSONArray(skillMapping.resolvedToolNames.toList()))
                put("skill_unavailable_tools", JSONArray(skillMapping.unavailableTools))
                put("skill_unknown_tools", JSONArray(skillMapping.unknownTools))
                put("skill_unmapped", JSONArray(skillMapping.unmappedSkills))
            }
        }
        append(json)
    }

    /** R38.6 ① 点菜协议：模型调用 request_tools 时记录请求与补入结果。 */
    fun logToolRequest(
        conversationId: String,
        snapshot: ConversationRoutingSnapshot?,
        request: ToolRequest,
        added: List<String>,
        skipped: List<String>,
    ) {
        val json = baseEvent("tool_request", conversationId, snapshot).apply {
            put("requested_tools", JSONArray(request.tools))
            put("requested_servers", JSONArray(request.servers))
            put("requested_domains", JSONArray(request.domains))
            put("added", JSONArray(added))
            put("added_count", added.size)
            put("skipped", JSONArray(skipped))
        }
        append(json)
    }

    fun logRouterMiss(
        conversationId: String,
        snapshot: ConversationRoutingSnapshot?,
        result: ToolSelectionResult,
        classification: ToolSelectionSessionState.MissClassification,
        activeToolNames: List<String>,
        selfHealAttempted: Boolean,
        attemptedTools: List<String> = emptyList(),
    ) {
        val kinds = classification.kinds.map { it.name }
        val json = baseEvent("router_miss", conversationId, snapshot).apply {
            put("mode", result.mode.name.lowercase())
            put("full_escape_reason", result.fullEscapeReason?.wireName ?: JSONObject.NULL)
            put("injected", JSONArray(activeToolNames))
            put("matched_keywords", mapToJson(result.matchedKeywords))
            put("candidate_scores", mapToJson(result.scores))
            put("truncated_by_domain", JSONArray(result.truncatedByDomain))
            put("truncated_by_k", JSONArray(result.truncatedByK))
            put("truncated_domains", JSONArray(result.truncatedDomains.toList()))
            put("kinds", JSONArray(kinds))
            put("attempted_tools", JSONArray(attemptedTools))
            put("missing_tools", JSONArray(classification.missingTools))
            // R38.7：② 前置数据——把“存在且可用但本轮未注入”的 miss 单列埋点，供后续判断是否值得做自动补入
            put("not_injected", RouterMissKind.MISSING_INJECTED_TOOL in classification.kinds)
            put("not_injected_tools", JSONArray(classification.missingTools))
            put("unavailable_tool", RouterMissKind.UNAVAILABLE_TOOL in classification.kinds)
            put("hallucinated_tool", RouterMissKind.HALLUCINATED_TOOL in classification.kinds)
            put("invalid_params", RouterMissKind.INVALID_PARAMS in classification.kinds)
            put("no_tool_text", RouterMissKind.NO_TOOL_TEXT in classification.kinds)
            put("counted", classification.counted)
            put("self_heal_attempted", selfHealAttempted)
        }
        append(json)
    }

    fun readStats(appVersion: String? = null): ToolRouterStats.Summary =
        ToolRouterStats.read(eventsFiles, appVersion)

    fun listEventVersions(): List<ToolRouterExport.EventVersionInfo> =
        ToolRouterExport.scan(eventsFiles).versions

    /** 删除全部工具路由事件日志（含轮转文件），返回是否删除成功。 */
    @Synchronized
    fun clearLogs(): Boolean = runCatching {
        eventsFiles.forEach { file ->
            if (file.exists() && !file.delete()) {
                // 删除失败时直接抛出让界面能提示，不能假装清理成功
                error("无法删除 ${file.name}")
            }
        }
        eventsFiles.none { it.exists() }
    }.getOrElse { error ->
        Log.w(TAG, "clear tool_router logs failed", error)
        false
    }

    fun exportEvents(
        outputDir: File,
        selectedVersions: Set<String>? = null,
        includeLegacy: Boolean = true,
        exportedAt: Long = System.currentTimeMillis(),
    ): ToolRouterExport.ExportResult =
        ToolRouterExport.export(
            files = eventsFiles,
            outputDir = outputDir,
            selectedVersions = selectedVersions,
            includeLegacy = includeLegacy,
            exportedAt = exportedAt,
            includeUserText = recordUserText(),
        )

    fun logSelfHeal(
        conversationId: String,
        snapshot: ConversationRoutingSnapshot?,
        kind: String,
        fullToolNames: List<String>,
        supersededTextChars: Int = 0,
        supersededToolCalls: List<String> = emptyList(),
    ) {
        val json = baseEvent("self_heal", conversationId, snapshot).apply {
            put("kind", kind)
            put("mode", ToolInjectionMode.FULL_ESCAPE.name.lowercase())
            put("full_escape_reason", FullEscapeReason.SELF_HEAL.wireName)
            put("injected", JSONArray(fullToolNames))
            put("superseded", true)
            put("superseded_text_chars", supersededTextChars)
            put("superseded_tool_calls", JSONArray(supersededToolCalls))
        }
        append(json)
    }

    /** MOD r40: 模型调用了未注入、不存在或已被停用的工具，最终落地为工具错误时记录 */
    fun logToolCallDropped(
        conversationId: String,
        snapshot: ConversationRoutingSnapshot?,
        toolName: String,
        reason: String,
        activeToolNames: List<String>,
    ) {
        val json = baseEvent("tool_call_dropped", conversationId, snapshot).apply {
            put("tool", toolName)
            put("reason", reason)
            put("injected", JSONArray(activeToolNames))
        }
        append(json)
    }

    /** R38.2 #5：MCP server 降级（整族摘除）事件，和 selection/router_miss 共用 events.jsonl。 */
    fun logMcpDegraded(
        serverId: Uuid,
        serverName: String,
        reason: String,
        removedTools: List<String>,
    ) {
        val event = McpDegradedEvent(
            ts = System.currentTimeMillis(),
            appVersion = appVersion,
            serverId = serverId.toString(),
            serverName = serverName,
            reason = reason,
            removedCount = removedTools.size,
            removedTools = removedTools,
        )
        appendRaw(event.toJsonLine())
    }

    /** R38.2 #5 下半联：降级 server 恢复重注册时写配对事件，带恢复耗时。 */
    fun logMcpRecovered(
        serverId: Uuid,
        serverName: String,
        degradedReason: String,
        recoveredAfterMs: Long,
        registeredCount: Int,
    ) {
        val event = McpRecoveredEvent(
            ts = System.currentTimeMillis(),
            appVersion = appVersion,
            serverId = serverId.toString(),
            serverName = serverName,
            degradedReason = degradedReason,
            recoveredAfterMs = recoveredAfterMs,
            registeredCount = registeredCount,
        )
        appendRaw(event.toJsonLine())
    }

    private fun baseEvent(
        type: String,
        conversationId: String,
        snapshot: ConversationRoutingSnapshot?,
    ): JSONObject = JSONObject().apply {
        put("ts", System.currentTimeMillis())
        put("type", type)
        put("app_version", appVersion)
        put("conversation_id", conversationId)
        put("user_message_id", snapshot?.userMessageId ?: JSONObject.NULL)
        put(USER_TEXT_FIELD, eventUserText(snapshot?.userText, recordUserText()))
        put("attachments", JSONArray(snapshot?.attachments?.map { it.name.lowercase() }.orEmpty()))
        put("sticky", JSONArray(snapshot?.stickyToolNames.orEmpty()))
        put("forced", JSONArray(snapshot?.forcedToolNames?.toList().orEmpty()))
        put("enabled_skills", JSONArray(snapshot?.enabledSkillNames?.toList().orEmpty()))
    }

    private fun mapToJson(map: Map<String, *>): JSONObject = JSONObject().apply {
        map.forEach { (key, value) -> put(key, value) }
    }

    @Synchronized
    private fun append(json: JSONObject) = appendRaw(json.toString())

    @Synchronized
    private fun appendRaw(line: String) {
        runCatching {
            directory.mkdirs()
            if (file.length() > MAX_LOG_BYTES) {
                val rotated = File(directory, "events.jsonl.1")
                if (rotated.exists()) rotated.delete()
                file.renameTo(rotated)
            }
            file.appendText(line + "\n")
        }.onFailure { Log.w(TAG, "write tool_router log failed", it) }
    }

    companion object {
        private const val TAG = "ToolRouterLogger"
        private const val MAX_LOG_BYTES = 2L * 1024 * 1024
    }
}

private const val MAX_USER_TEXT_CHARS = 500

/** 事件里用户消息的字段名；不记录时写空串，读取方也要能处理字段缺失 */
internal const val USER_TEXT_FIELD = "user_text"

internal fun eventUserText(userText: String?, record: Boolean): String =
    if (record) userText.orEmpty().take(MAX_USER_TEXT_CHARS) else ""
