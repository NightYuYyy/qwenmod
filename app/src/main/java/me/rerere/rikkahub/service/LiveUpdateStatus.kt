package me.rerere.rikkahub.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.uuid.Uuid

/**
 * 记录当前确实已经成功发布到系统的 Live Update 属于哪个会话。
 * 悬浮球只有在 Live Update 真正发布成功后才隐藏，避免刚退出应用、
 * 流体云尚未出现时悬浮球和流体云同时消失。
 */
class LiveUpdateStatus {
    private val _conversationId = MutableStateFlow<Uuid?>(null)
    val conversationId: StateFlow<Uuid?> = _conversationId.asStateFlow()

    fun markActive(conversationId: Uuid) {
        _conversationId.value = conversationId
    }

    fun clear(conversationId: Uuid) {
        if (_conversationId.value == conversationId) {
            _conversationId.value = null
        }
    }
}
