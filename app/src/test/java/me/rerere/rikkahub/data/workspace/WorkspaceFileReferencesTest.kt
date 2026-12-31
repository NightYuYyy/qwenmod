package me.rerere.rikkahub.data.workspace

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.workspace.WorkspaceLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceFileReferencesTest {
    private val layout = WorkspaceLayout(
        workspaceDir = "/home/test/project",
        writableRoots = listOf("/home/test/project", "/tmp"),
        approvalRoots = listOf("/upload"),
    )

    @Test fun resolvesSandboxAndBoundPaths() {
        assertEquals(
            "/home/test/project/report.csv",
            WorkspaceFileReferences.resolve("sandbox:/home/test/project/report.csv", layout)
        )
        assertEquals(
            "/home/test/project/report.csv",
            WorkspaceFileReferences.resolve("/home/test/project/report.csv", layout)
        )
        assertEquals("/workspace/out.pdf", WorkspaceFileReferences.resolve("sandbox:/workspace/out.pdf", layout))
    }

    @Test fun rejectsWebAndUnboundPaths() {
        assertNull(WorkspaceFileReferences.resolve("https://example.com/a", layout))
        assertNull(WorkspaceFileReferences.resolve("/etc/passwd", layout))
        assertNull(WorkspaceFileReferences.resolve("/home/test/project/../other", layout))
        assertTrue(!WorkspaceFileReferences.isWorkspaceLike("/docs/readme.md"))
    }

    @Test fun extractsAndDeduplicatesMarkdownToolAndShellPaths() {
        val parts = listOf(
            UIMessagePart.Text(
                "[CSV](sandbox:/home/test/project/report.csv) and [again](/home/test/project/report.csv)"
            ),
            UIMessagePart.Tool(
                toolCallId = "1",
                toolName = "workspace_write_file",
                input = buildJsonObject { put("path", "/home/test/project/report.csv") }.toString(),
                output = listOf(UIMessagePart.Text("ok")),
            ),
            UIMessagePart.Tool(
                toolCallId = "2",
                toolName = "workspace_shell",
                input = "{}",
                output = listOf(UIMessagePart.Text("wrote /workspace/other.xlsx and /home/test/project/remote.pdf")),
            ),
        )
        assertEquals(
            listOf("/home/test/project/report.csv", "/workspace/other.xlsx", "/home/test/project/remote.pdf"),
            WorkspaceFileReferences.collect(parts, layout).map { it.path },
        )
    }

    @Test fun ignoresUnexecutedFileTools() {
        val pending = UIMessagePart.Tool(
            toolCallId = "pending",
            toolName = "workspace_write_file",
            input = buildJsonObject { put("path", "/home/test/project/pending.txt") }.toString(),
        )
        assertTrue(WorkspaceFileReferences.collect(listOf(pending), layout).isEmpty())
    }
}
