package me.rerere.rikkahub.data.skills

import java.io.File
import java.nio.file.Files
import me.rerere.rikkahub.TestPlatformSupport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SkillPathsTest {
    @Test
    fun `parse supports CRLF frontmatter`() {
        val content = "---\r\nname: test-skill\r\ndescription: test\r\n---\r\n\r\nbody"

        val frontmatter = SkillFrontmatterParser.parse(content)

        assertEquals("test-skill", frontmatter["name"])
        assertEquals("test", frontmatter["description"])
        assertEquals("body", SkillFrontmatterParser.extractBody(content))
    }

    @Test
    fun `parse supports YAML syntax`() {
        val content = """
            ---
            name: test-skill
            description: |
              A multiline description
              with a colon: supported
            metadata:
              author: tester
            ---
            body
        """.trimIndent()

        val frontmatter = SkillFrontmatterParser.parse(content)

        assertEquals("test-skill", frontmatter["name"])
        assertEquals(
            "A multiline description\nwith a colon: supported\n",
            frontmatter["description"],
        )
    }

    @Test
    fun `parse returns empty frontmatter for malformed YAML`() {
        val content = "---\nname: [invalid\n---\nbody"

        val frontmatter = SkillFrontmatterParser.parse(content)

        assertNull(frontmatter["name"])
        assertEquals("body", SkillFrontmatterParser.extractBody(content))
    }

    @Test
    fun `resolve skill dir rejects traversal and nested names`() {
        val skillsRoot = Files.createTempDirectory("skills-root").toFile()

        try {
            assertNull(SkillPaths.resolveSkillDir(skillsRoot, "../upload"))
            assertNull(SkillPaths.resolveSkillDir(skillsRoot, "foo/bar"))
            assertNull(SkillPaths.resolveSkillDir(skillsRoot, "foo\\bar"))
            assertNotNull(SkillPaths.resolveSkillDir(skillsRoot, "valid-skill"))
        } finally {
            skillsRoot.deleteRecursively()
        }
    }

    @Test
    fun `resolve skill file rejects sibling prefix escape`() {
        val skillsRoot = Files.createTempDirectory("skills-root").toFile()
        val skillDir = File(skillsRoot, "foo").apply { mkdirs() }
        File(skillsRoot, "foobar").apply { mkdirs() }

        try {
            val safeFile = SkillPaths.resolveSkillFile(skillDir, "notes.md")
            val escapedFile = SkillPaths.resolveSkillFile(skillDir, "../foobar/secret.md")

            assertEquals(File(skillDir, "notes.md").canonicalFile, safeFile)
            assertNull(escapedFile)
        } finally {
            skillsRoot.deleteRecursively()
        }
    }

    @Test
    fun `resolveSkillFile rejects symlinks and listBundledFiles orders categories without internal metadata`() {
        val tempRoot = Files.createTempDirectory("skills-symlink-test").toFile()
        val outsideSecret = File(tempRoot, "outside.txt").apply { writeText("secret") }
        val skillDir = File(tempRoot, "demo").apply { mkdirs() }
        try {
            File(skillDir, "SKILL.md").writeText("---\nname: demo\ndescription: test\n---\nbody")
            File(skillDir, SkillSource.SOURCE_FILE_NAME).writeText("{}")
            File(skillDir, "templates").apply { mkdirs() }.resolve("t.yaml").writeText("a: 1")
            File(skillDir, "references").apply { mkdirs() }.resolve("ref.md").writeText("# Ref")
            File(skillDir, "scripts").apply { mkdirs() }.resolve("run.sh").writeText("#!/bin/sh\necho ok")
            File(skillDir, "assets").apply { mkdirs() }.resolve("logo.svg").writeText("<svg/>")

            val symlinkPath = skillDir.toPath().resolve("references/evil-link.md")
            val symlinkCreated = TestPlatformSupport.createSymbolicLinkOrNull(symlinkPath.toFile(), outsideSecret)

            if (symlinkCreated) {
                assertNull(SkillPaths.resolveSkillFile(skillDir, "references/evil-link.md"))
            }

            val bundled = SkillPaths.listBundledFiles(skillDir)
            assertEquals(
                listOf(
                    "references/ref.md",
                    "scripts/run.sh",
                    "assets/logo.svg",
                    "templates/t.yaml",
                ),
                bundled,
            )
            assertFalse(bundled.any { it.contains("evil-link") || it.contains(SkillSource.SOURCE_FILE_NAME) })
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
