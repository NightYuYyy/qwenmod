package me.rerere.rikkahub.data.datastore

import me.rerere.rikkahub.data.ai.prompts.DEFAULT_ASSISTANT_NAME
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_ASSISTANT_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_SUGGESTION_PROMPT
import me.rerere.rikkahub.data.ai.prompts.LEGACY_DEFAULT_SUGGESTION_PROMPT
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.sync.s3.S3Config
import me.rerere.search.SearchServiceOptions

/** 读盘后和每次修改后都要过一遍，保证内存里的设置始终是规整的。 */
internal fun Settings.normalized(): Settings =
    // 旧版内置的回复建议提示词若未被用户改过，升级到新的默认提示词；自定义过的保持原样
    (if (suggestionPrompt == LEGACY_DEFAULT_SUGGESTION_PROMPT) {
        copy(suggestionPrompt = DEFAULT_SUGGESTION_PROMPT)
    } else {
        this
    })
        .withBuiltInDefaults()
        .withoutInvalidReferences()
        .withoutRemovedSearchServices()
        .withBackupProfiles()
        .withValuesInRange()

// 旧版只有一套 WebDAV/S3 配置，这里把旧字段补成第一套；同时保证多套配置都有稳定 ID、名称和选中项
internal fun Settings.withBackupProfiles(): Settings {
    val webDavConfigs = webDavConfigs
        .ifEmpty { listOf(webDavConfig) }
        .mapIndexed { index, config ->
            config.copy(
                id = config.id.ifBlank {
                    if (index == 0) WebDavConfig.LEGACY_ID else "${WebDavConfig.LEGACY_ID}-${index + 1}"
                },
                name = config.name.ifBlank { WebDavConfig.defaultName(index + 1) },
                // 旧版默认路径迁移到新默认；用户自定义过的路径保持原样
                path = if (config.path == WebDavConfig.LEGACY_DEFAULT_PATH) {
                    WebDavConfig.DEFAULT_PATH
                } else {
                    config.path
                },
            )
        }
        .distinctBy { it.id }
    val s3Configs = s3Configs
        .ifEmpty { listOf(s3Config) }
        .mapIndexed { index, config ->
            config.copy(
                id = config.id.ifBlank {
                    if (index == 0) S3Config.LEGACY_ID else "${S3Config.LEGACY_ID}-${index + 1}"
                },
                name = config.name.ifBlank { S3Config.defaultName(index + 1) },
            )
        }
        .distinctBy { it.id }
    return copy(
        webDavConfig = webDavConfigs.firstOrNull() ?: WebDavConfig(),
        s3Config = s3Configs.firstOrNull() ?: S3Config(),
        webDavConfigs = webDavConfigs,
        s3Configs = s3Configs,
        selectedWebDavConfigId = selectedWebDavConfigId
            .takeIf { id -> webDavConfigs.any { it.id == id } }
            ?: webDavConfigs.firstOrNull()?.id.orEmpty(),
        selectedS3ConfigId = selectedS3ConfigId
            .takeIf { id -> s3Configs.any { it.id == id } }
            ?: s3Configs.firstOrNull()?.id.orEmpty(),
    )
}

// 补齐缺失的内置提供商/助手/TTS，内置提供商的描述信息始终以代码里的为准
internal fun Settings.withBuiltInDefaults(): Settings {
    // 先清掉旧版本落盘的推广中转站，只在一个都不剩时补回内置列表
    var providers = this.providers
        .filter { it.id !in REMOVED_PROMO_PROVIDER_IDS }
        .ifEmpty { DEFAULT_PROVIDERS }
        .toMutableList()
    DEFAULT_PROVIDERS.forEach { defaultProvider ->
        if (providers.none { it.id == defaultProvider.id }) {
            providers.add(defaultProvider.copyProvider())
        }
    }
    providers = providers.map { provider ->
        val defaultProvider = DEFAULT_PROVIDERS.find { it.id == provider.id }
        when {
            defaultProvider != null -> provider.copyProvider(
                builtIn = defaultProvider.builtIn,
                description = defaultProvider.description,
                shortDescription = defaultProvider.shortDescription,
            )

            else -> provider
        }
    }.toMutableList()
    // 内置助手可以删除，只在一个都不剩时补回，不按 id 逐个补齐
    val assistants = this.assistants.ifEmpty { DEFAULT_ASSISTANTS }.map { assistant ->
        if (assistant.id == DEFAULT_ASSISTANT_ID) {
            // 老版本里默认助手是空白模板，读盘时补上「千问大小姐」的名字与人设提示词；
            // 一旦用户改过任意一项就不再覆盖
            if (assistant.name.isBlank() && assistant.systemPrompt.isBlank()) {
                assistant.copy(
                    name = DEFAULT_ASSISTANT_NAME,
                    systemPrompt = DEFAULT_ASSISTANT_PROMPT,
                    avatar = if (assistant.avatar is Avatar.Dummy) Avatar.AppLogo else assistant.avatar,
                )
            } else if (assistant.avatar is Avatar.Dummy &&
                assistant.name == DEFAULT_ASSISTANT_NAME &&
                assistant.systemPrompt == DEFAULT_ASSISTANT_PROMPT
            ) {
                // 之前已补过名字与提示词、但还没有头像的老默认助手，补上应用 logo 头像
                assistant.copy(avatar = Avatar.AppLogo)
            } else {
                assistant
            }
        } else {
            assistant
        }
    }
    val ttsProviders = this.ttsProviders.ifEmpty { DEFAULT_TTS_PROVIDERS }.toMutableList()
    DEFAULT_TTS_PROVIDERS.forEach { defaultTTSProvider ->
        if (ttsProviders.none { provider -> provider.id == defaultTTSProvider.id }) {
            ttsProviders.add(defaultTTSProvider.copyProvider())
        }
    }
    return copy(
        providers = providers,
        assistants = assistants,
        ttsProviders = ttsProviders,
    )
}

// 去重并清理无效引用
internal fun Settings.withoutInvalidReferences(): Settings {
    val settings = this
    val validMcpServerIds = settings.mcpServers.map { it.id }.toSet()
    val validModeInjectionIds = settings.modeInjections.map { it.id }.toSet()
    val validLorebookIds = settings.lorebooks.map { it.id }.toSet()
    val validQuickMessageIds = settings.quickMessages.map { it.id }.toSet()
    val validModelIds by lazy { settings.providers.flatMap { it.models }.mapTo(HashSet()) { it.id } }
    val asrProviders = settings.asrProviders.distinctBy { it.id }
    val ttsProviders = settings.ttsProviders.distinctBy { it.id }
    return settings.copy(
        // 选中的助手被删除后改选第一个，避免直接读 assistantId 的地方拿到失效的 ID
        assistantId = settings.assistantId
            .takeIf { id -> settings.assistants.any { it.id == id } }
            ?: settings.assistants.firstOrNull()?.id
            ?: settings.assistantId,
        providers = settings.providers.distinctBy { it.id }.map { provider ->
            provider.copyProvider(models = provider.models.distinctBy { model -> model.id })
        },
        assistants = settings.assistants.distinctBy { it.id }.map { assistant ->
            assistant.copy(
                // 过滤掉不存在的 MCP 服务器 ID
                mcpServers = assistant.mcpServers.filter { serverId ->
                    serverId in validMcpServerIds
                }.toSet(),
                // 过滤掉不存在的模式注入 ID
                modeInjectionIds = assistant.modeInjectionIds.filter { id ->
                    id in validModeInjectionIds
                }.toSet(),
                // 过滤掉不存在的 Lorebook ID
                lorebookIds = assistant.lorebookIds.filter { id ->
                    id in validLorebookIds
                }.toSet(),
                // 过滤掉不存在的快捷消息 ID
                quickMessageIds = assistant.quickMessageIds.filter { id ->
                    id in validQuickMessageIds
                }.toSet()
            )
        },
        ttsProviders = ttsProviders,
        selectedTTSProviderId = settings.selectedTTSProviderId
            .takeIf { id -> ttsProviders.any { it.id == id } }
            ?: DEFAULT_SYSTEM_TTS_ID,
        asrProviders = asrProviders,
        selectedASRProviderId = settings.selectedASRProviderId
            ?.takeIf { id -> asrProviders.any { provider -> provider.id == id } }
            ?: asrProviders.firstOrNull()?.id,
        favoriteModels = settings.favoriteModels.filter { it in validModelIds }.distinct(),
        modeInjections = settings.modeInjections.distinctBy { it.id },
        lorebooks = settings.lorebooks.distinctBy { it.id },
        quickMessages = settings.quickMessages.distinctBy { it.id },
    )
}

// 清理已下线的上游 RikkaHub 搜索服务配置，并尽量保持当前选中的仍是同一项
private fun Settings.withoutRemovedSearchServices(): Settings {
    val hasRemoved = searchServices.any { it is SearchServiceOptions.RikkaHubOptions }
    if (!hasRemoved) return this

    val selectedId = searchServices.getOrNull(searchServiceSelected)?.id
    val remaining = searchServices.filterNot { it is SearchServiceOptions.RikkaHubOptions }
    val services = remaining.ifEmpty { listOf(SearchServiceOptions.DEFAULT) }
    val selected = services.indexOfFirst { it.id == selectedId }
        .takeIf { it >= 0 }
        ?: searchServiceSelected.coerceIn(0, services.lastIndex)
    return copy(
        searchServices = services,
        searchServiceSelected = selected,
    )
}

// 把取值收回合法范围，比如删掉搜索服务后选中的下标可能越界
private fun Settings.withValuesInRange(): Settings = copy(
    searchServiceSelected = searchServiceSelected.coerceIn(0, (searchServices.size - 1).coerceAtLeast(0)),
    defaultTTSPlaybackSpeed = defaultTTSPlaybackSpeed.coerceIn(0.5f, 2.0f),
    autoCompressThreshold = autoCompressThreshold.coerceIn(AUTO_COMPRESS_THRESHOLD_RANGE),
)

/** 自动压缩触发比例的可选范围，设置页的滑块也用它 */
val AUTO_COMPRESS_THRESHOLD_RANGE = 0.5f..0.95f
