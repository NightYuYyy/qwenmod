package me.rerere.rikkahub.data.workspace

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.bettertext.markdown.MarkdownBlock
import me.rerere.bettertext.markdown.MarkdownInline
import me.rerere.bettertext.markdown.parseMarkdown
import me.rerere.workspace.WorkspaceLayout
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/** A file reference that is safe to hand to the workspace backend. */
data class WorkspaceFileReference(
    val path: String,
    val source: Source,
) {
    enum class Source { MARKDOWN, TOOL, SHELL }
}

/** Pure path and message extraction helpers shared by rendering and file cards. */
object WorkspaceFileReferences {
    private val pathToken = Regex("""(?<![\p{L}\p{N}_./])/(?!/)[^\s"'<>\x60\\]+""")

    /**
     * Resolves a Markdown destination only when it belongs to the bound workspace.
     * Ordinary web links and website-relative links intentionally return null.
     */
    fun resolve(raw: String, layout: WorkspaceLayout?): String? {
        val value = raw.trim().removeSurrounding("<", ">")
        if (value.isEmpty() || value.startsWith("//")) return null
        val path = when {
            value.startsWith("sandbox:/", ignoreCase = true) -> value.substringAfter(':')
            value.startsWith('/') -> value
            else -> return null
        }.substringBefore('?').substringBefore('#')
        // URLDecoder uses form encoding. A literal plus is part of a URL path, not a space.
        val decoded = runCatching {
            URLDecoder.decode(path.replace("+", "%2B"), StandardCharsets.UTF_8.name())
        }.getOrNull() ?: return null
        return layout?.resolveDeliveryPath(decoded)
    }

    /** Only for unavailable-link feedback. Authorization always goes through resolveDeliveryPath. */
    fun isWorkspaceLike(raw: String, layout: WorkspaceLayout? = null): Boolean {
        val value = raw.trim()
        if (value.startsWith("sandbox:/", ignoreCase = true)) return true
        val path = value.substringBefore('?').substringBefore('#')
        if (layout != null && (path == layout.workspaceDir || path.startsWith("${layout.workspaceDir}/"))) return true
        return path == "/workspace" || path.startsWith("/workspace/") ||
            path == "/upload" || path.startsWith("/upload/") ||
            path == "/skills" || path.startsWith("/skills/") ||
            path == "/builtin_skills" || path.startsWith("/builtin_skills/") ||
            path == "/tool_outputs" || path.startsWith("/tool_outputs/")
    }

    /** Use the renderer's parser so balanced parentheses, titles and escapes follow Markdown rules. */
    fun extractMarkdownLinks(text: String, layout: WorkspaceLayout?): List<String> {
        if (layout == null || ']' !in text) return emptyList()
        val paths = mutableListOf<String>()
        fun inlines(nodes: List<MarkdownInline>) {
            for (node in nodes) {
                when (node) {
                    is MarkdownInline.Link -> {
                        resolve(node.destination, layout)?.let(paths::add)
                        inlines(node.children)
                    }
                    is MarkdownInline.Image -> resolve(node.url, layout)?.let(paths::add)
                    is MarkdownInline.Styled -> inlines(node.children)
                    else -> Unit
                }
            }
        }
        fun blocks(nodes: List<MarkdownBlock>) {
            for (node in nodes) {
                when (node) {
                    is MarkdownBlock.Paragraph -> inlines(node.content)
                    is MarkdownBlock.Heading -> inlines(node.content)
                    is MarkdownBlock.Quote -> blocks(node.children)
                    is MarkdownBlock.ListBlock -> node.items.forEach { blocks(it.children) }
                    is MarkdownBlock.Table -> (listOf(node.header) + node.rows).forEach { row ->
                        row.forEach { inlines(it.content) }
                    }
                    is MarkdownBlock.Details -> {
                        inlines(node.summary)
                        blocks(node.children)
                    }
                    is MarkdownBlock.Container -> blocks(node.children)
                    else -> Unit
                }
            }
        }
        blocks(parseMarkdown(text).blocks)
        return paths
    }

    /** Collects assistant delivery paths from text, tool records, and detectable shell output. */
    fun collect(parts: List<UIMessagePart>, layout: WorkspaceLayout?): List<WorkspaceFileReference> {
        if (layout == null) return emptyList()
        val result = LinkedHashMap<String, WorkspaceFileReference>()
        fun add(path: String, source: WorkspaceFileReference.Source) {
            // Tool paths are file names and Markdown destinations have already been decoded.
            layout.resolveDeliveryPath(path)?.let { normalized ->
                result.putIfAbsent(normalized, WorkspaceFileReference(normalized, source))
            }
        }
        parts.forEach { part ->
            when (part) {
                is UIMessagePart.Text -> extractMarkdownLinks(part.text, layout).forEach {
                    add(it, WorkspaceFileReference.Source.MARKDOWN)
                }
                is UIMessagePart.Tool -> {
                    if (!part.isExecuted) return@forEach
                    if (part.toolName == "workspace_write_file" || part.toolName == "workspace_edit_file") {
                        val path = runCatching {
                            part.inputAsJson().jsonObject["path"]?.jsonPrimitive?.content
                        }.getOrNull()
                        val file = if (path?.startsWith("sandbox:/", ignoreCase = true) == true) {
                            resolve(path, layout)
                        } else {
                            path
                        }
                        file?.let { add(it, WorkspaceFileReference.Source.TOOL) }
                    }
                    if (part.toolName == "workspace_shell" || part.toolName == "workspace_shell_output") {
                        part.output.filterIsInstance<UIMessagePart.Text>().forEach { output ->
                            pathToken.findAll(output.text).forEach { token ->
                                val path = token.value.trimEnd('.', ',', ';', ':', ')', ']', '}')
                                add(path, WorkspaceFileReference.Source.SHELL)
                            }
                        }
                    }
                }
                else -> Unit
            }
        }
        return result.values.toList()
    }
}
