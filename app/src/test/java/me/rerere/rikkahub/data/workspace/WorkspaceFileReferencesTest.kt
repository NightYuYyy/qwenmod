package me.rerere.rikkahub.data.workspace

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.ssh.SshWorkspaceBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceFileReferencesTest {
    private val local = WorkspaceLayout(
        workspaceDir = "/workspace",
        writableRoots = listOf("/workspace", "/tmp", "/skills"),
        localDeliveryRoots = listOf("/upload", "/skills", "/builtin_skills", "/tool_outputs", "/mnt/docs", "/tmp"),
    )
    private val ssh = SshWorkspaceBackend.layoutOf("/home/test/project/")

    @Test
    fun localMountsAndShellWritePermissionsDoNotExtendSshDelivery() {
        for (root in listOf(local.workspaceDir) + local.localDeliveryRoots) {
            val path = "$root/out.pdf"
            assertEquals(path, WorkspaceFileReferences.resolve("sandbox:$path", local))
            assertNull(WorkspaceFileReferences.resolve(path, ssh))
            assertNull(WorkspaceFileReferences.resolve("sandbox:$path", ssh))
            assertNull(WorkspaceFileReferences.resolve(path, null))
        }
        assertTrue(ssh.isWritable("/tmp/out.pdf"))
        assertNull(WorkspaceFileReferences.resolve("/mnt/docs-other/out.pdf", local))
        assertNull(WorkspaceFileReferences.resolve("/upload/../etc/secret", local))
        assertNull(WorkspaceFileReferences.resolve("/skills/out.pdf", SshWorkspaceBackend.layoutOf("/workspace")))
        assertEquals("/out.pdf", WorkspaceFileReferences.resolve("sandbox:/out.pdf", SshWorkspaceBackend.layoutOf("/")))
    }

    @Test
    fun resolvesOnlyBoundRemotePathsAfterDecodingAndNormalization() {
        val path = "/home/test/project/report.csv"
        assertEquals(path, WorkspaceFileReferences.resolve("sandbox:$path", ssh))
        assertEquals(path, WorkspaceFileReferences.resolve("/home/test/project/a/.././report.csv?q=1#page", ssh))
        for (invalid in listOf(
            "https://example.com/a",
            "//home/test/project/file",
            "sandbox://home/test/project/file",
            "/etc/passwd",
            "/home/test/project-old/private",
            "/home/test/project/../other",
            "/home/test/project/%2e%2E%2fother",
            "/home/test/project/..%5Cother",
            "/home/test/project/%00",
            "/home/test/project/%xx",
        )) {
            assertNull(invalid, WorkspaceFileReferences.resolve(invalid, ssh))
        }
        assertFalse(WorkspaceFileReferences.isWorkspaceLike("/docs/readme.md"))
    }

    @Test
    fun markdownFilenamesKeepParenthesesPlusAndEncodedDelimiters() {
        val text = """
            [CSV](sandbox:/workspace/a+b%2B%20c.csv "download")
            [PDF](/workspace/report(1).pdf)
            ![image](/workspace/a(b(c)).png)
            [literal](/workspace/100%25%23%3F.txt)
            `[code](/workspace/ignored.txt)`
        """.trimIndent()
        val expected = listOf(
            "/workspace/a+b+ c.csv",
            "/workspace/report(1).pdf",
            "/workspace/a(b(c)).png",
            "/workspace/100%#?.txt",
        )
        assertEquals(expected, WorkspaceFileReferences.collect(listOf(UIMessagePart.Text(text)), local).map { it.path })
    }

    @Test
    fun extractsAndDeduplicatesMarkdownToolAndShellPaths() {
        val file = "/home/test/project/report(1)+v2.csv"
        val parts = listOf(
            UIMessagePart.Text("[CSV](sandbox:$file) and [again]($file)"),
            fileTool(buildJsonObject { put("path", file) }.toString()),
            UIMessagePart.Tool(
                toolCallId = "2",
                toolName = "workspace_shell",
                input = "{}",
                output = listOf(
                    UIMessagePart.Text("wrote /workspace/other.xlsx and $file /home/test/project/remote.pdf")
                ),
            ),
        )
        assertEquals(
            listOf(file, "/home/test/project/remote.pdf"),
            WorkspaceFileReferences.collect(parts, ssh).map { it.path },
        )
        assertEquals(listOf("/workspace/other.xlsx"), WorkspaceFileReferences.collect(parts, local).map { it.path })
    }

    @Test
    fun malformedAndPendingToolsDoNotHideValidOldMessages() {
        val path = "/workspace/100%+done.txt"
        val valid = fileTool(buildJsonObject { put("path", path) }.toString())
        val parts = listOf(
            fileTool("{"),
            fileTool("[]"),
            fileTool("null"),
            fileTool("""{"path":{}}"""),
            fileTool("""{"path":"/workspace/pending.txt"}""").copy(output = emptyList()),
            valid,
            valid.copy(toolName = "workspace_edit_file"),
            fileTool("""{"path":"sandbox:/workspace/100%25+done.txt"}"""),
            UIMessagePart.Text("[same file](sandbox:/workspace/100%25+done.txt)"),
        )
        assertEquals(
            listOf(WorkspaceFileReference(path, WorkspaceFileReference.Source.TOOL)),
            WorkspaceFileReferences.collect(parts, local),
        )
    }

    private fun fileTool(input: String) = UIMessagePart.Tool(
        toolCallId = "1",
        toolName = "workspace_write_file",
        input = input,
        output = listOf(UIMessagePart.Text("ok")),
    )
}
