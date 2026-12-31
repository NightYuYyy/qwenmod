package me.rerere.rikkahub.data.workspace

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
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
    private val markdownLink = Regex("""!?\[[^]]*]\(\s*(?:<([^>]+)>|([^ )]+))[^)]*\)""")
    private val pathToken =
        Regex("""(?<![A-Za-z0-9_])/(?:workspace|upload|skills|builtin_skills|tool_outputs)(?:/[A-Za-z0-9._~+@%=-]+)+""")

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
        val decoded = runCatching { URLDecoder.decode(path, StandardCharsets.UTF_8.name()) }.getOrNull() ?: return null
        val normalized = normalizeAbsolute(decoded) ?: return null
        val roots = buildSet {
            layout?.workspaceDir?.let { addWorkspaceRoot(it) }
            layout?.writableRoots.orEmpty().forEach { addWorkspaceRoot(it) }
            layout?.approvalRoots.orEmpty().forEach { addWorkspaceRoot(it) }
            layout?.boundRoots.orEmpty().forEach { addWorkspaceRoot(it) }
            // These are the app's stable read-only mounts. A local layout may also
            // expose them through writableRoots, while SSH layouts do not.
            addWorkspaceRoot("/workspace")
            addWorkspaceRoot("/upload")
            addWorkspaceRoot("/skills")
            addWorkspaceRoot("/builtin_skills")
            addWorkspaceRoot("/tool_outputs")
        }
        return normalized.takeIf { candidate ->
            roots.any { root -> candidate == root || candidate.startsWith("$root/") }
        }
    }

    fun isWorkspaceLike(raw: String): Boolean {
        val value = raw.trim()
        if (value.startsWith("sandbox:/", ignoreCase = true)) return true
        val path = value.substringBefore('?').substringBefore('#')
        return path == "/workspace" || path.startsWith("/workspace/") ||
            path == "/upload" || path.startsWith("/upload/") ||
            path == "/skills" || path.startsWith("/skills/") ||
            path == "/builtin_skills" || path.startsWith("/builtin_skills/") ||
            path == "/tool_outputs" || path.startsWith("/tool_outputs/")
    }

    fun extractMarkdownLinks(text: String, layout: WorkspaceLayout?): List<String> =
        markdownLink.findAll(text).mapNotNull { match ->
            resolve(match.groups[1]?.value ?: match.groups[2]?.value.orEmpty(), layout)
        }.toList()

    /** Collects assistant delivery paths from text, tool records, and detectable shell output. */
    fun collect(parts: List<UIMessagePart>, layout: WorkspaceLayout?): List<WorkspaceFileReference> {
        val result = LinkedHashMap<String, WorkspaceFileReference>()
        fun add(path: String, source: WorkspaceFileReference.Source) {
            resolve(path, layout)?.let { normalized ->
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
                        val path = part.inputAsJson().jsonObject["path"]?.let { element ->
                            runCatching { element.jsonPrimitive.content }.getOrNull()
                        }
                        path?.let { add(it, WorkspaceFileReference.Source.TOOL) }
                    }
                    if (part.toolName == "workspace_shell" || part.toolName == "workspace_shell_output") {
                        part.output.filterIsInstance<UIMessagePart.Text>().forEach { output ->
                            extractShellPaths(output.text, layout).forEach {
                                add(it, WorkspaceFileReference.Source.SHELL)
                            }
                        }
                    }
                }
                else -> Unit
            }
        }
        return result.values.toList()
    }

    private fun extractShellPaths(text: String, layout: WorkspaceLayout?): Sequence<String> = sequence {
        pathToken.findAll(text).forEach { yield(it.value) }
        val root = layout?.workspaceDir?.trimEnd('/')?.takeIf { it.length > 1 }
        if (root != null) {
            text.split(Regex("\\s+")).forEach { token ->
                val candidate = token.trim().trimEnd('.', ',', ';', ':', ')', ']', '}', '>', '`')
                if (candidate.startsWith("$root/") && candidate.length > root.length + 1) {
                    yield(candidate)
                }
            }
        }
    }

    private fun MutableSet<String>.addWorkspaceRoot(root: String) {
        normalizeAbsolute(root)?.let { add(it.trimEnd('/').ifEmpty { "/" }) }
    }

    private fun normalizeAbsolute(value: String): String? {
        if (!value.startsWith('/') || value.contains('\u0000')) return null
        val segments = ArrayDeque<String>()
        value.split('/').forEach { segment ->
            when (segment) {
                "", "." -> Unit
                ".." -> if (segments.isEmpty()) return null else segments.removeLast()
                else -> segments.addLast(segment)
            }
        }
        return "/" + segments.joinToString("/")
    }
}
