package me.rerere.rikkahub.data.skills

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import me.rerere.rikkahub.TestPlatformSupport
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SkillPackageImporterTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val publicIp: InetAddress = InetAddress.getByAddress(
        "github.com",
        byteArrayOf(140.toByte(), 82.toByte(), 121.toByte(), 4.toByte()),
    )

    private fun buildZip(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, bytes) in entries) {
                val entry = ZipEntry(name)
                zos.putNextEntry(entry)
                if (!name.endsWith("/")) {
                    zos.write(bytes)
                }
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    /**
     * 构造自定义中央目录属性或局部头/中央目录名称不同的原始 STORED ZIP 字节，用于验证安全扫描。
     */
    private fun buildRawStoredZip(
        localEntryName: String,
        centralEntryName: String = localEntryName,
        content: ByteArray,
        unixMode: Int = 0x81A4, // 0100644 regular file
        versionMadeBy: Int = (3 shl 8) or 20, // Unix
    ): ByteArray {
        val localNameBytes = localEntryName.toByteArray(StandardCharsets.UTF_8)
        val centralNameBytes = centralEntryName.toByteArray(StandardCharsets.UTF_8)
        val crc = CRC32().apply { update(content) }.value.toInt()

        val localHeader = ByteBuffer.allocate(30 + localNameBytes.size + content.size)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply {
                putInt(0x04034B50)
                putShort(20) // version needed
                putShort(0) // flags
                putShort(0) // method = STORED
                putShort(0) // time
                putShort(0) // date
                putInt(crc)
                putInt(content.size)
                putInt(content.size)
                putShort(localNameBytes.size.toShort())
                putShort(0) // extra len
                put(localNameBytes)
                put(content)
            }.array()

        val cenOffset = localHeader.size
        val externalAttr = (unixMode and 0xFFFF) shl 16
        val centralHeader = ByteBuffer.allocate(46 + centralNameBytes.size)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply {
                putInt(0x02014B50)
                putShort(versionMadeBy.toShort())
                putShort(20)
                putShort(0)
                putShort(0)
                putShort(0)
                putShort(0)
                putInt(crc)
                putInt(content.size)
                putInt(content.size)
                putShort(centralNameBytes.size.toShort())
                putShort(0)
                putShort(0)
                putShort(0)
                putShort(0)
                putInt(externalAttr)
                putInt(0) // local header offset
                put(centralNameBytes)
            }.array()

        val eocd = ByteBuffer.allocate(22)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply {
                putInt(0x06054B50)
                putShort(0)
                putShort(0)
                putShort(1)
                putShort(1)
                putInt(centralHeader.size)
                putInt(cenOffset)
                putShort(0)
            }.array()

        return localHeader + centralHeader + eocd
    }

    @Test
    fun `imports zip package preserving bundled folders executable scripts and binary assets`() {
        val skillsRoot = tempFolder.newFolder("skills")
        var now = 1_700_000_000_000L
        val importer = SkillPackageImporter(
            skillsRootProvider = { skillsRoot },
            clock = { now },
        )

        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x00, 0x0D, 0x0A, 0x1A)
        val zipBytes = buildZip(
            mapOf(
                "my-skill/SKILL.md" to """
                    ---
                    description: Folder-inferred skill with full bundle
                    ---
                    Use bundled assets and scripts.
                """.trimIndent().toByteArray(),
                "my-skill/references/spec.md" to "# Spec".toByteArray(),
                "my-skill/scripts/deploy.sh" to "#!/bin/sh\necho deploy".toByteArray(),
                "my-skill/assets/logo.png" to pngBytes,
                "my-skill/templates/prompt.txt" to "Hello {{name}}".toByteArray(),
                "__MACOSX/my-skill/._SKILL.md" to byteArrayOf(0, 1, 2),
                "my-skill/.DS_Store" to byteArrayOf(0, 0, 0, 1),
            )
        )

        val imported = importer.importFromZip(zipBytes, sourceName = "my-skill.zip")
        assertEquals(1, imported.size)
        val record = imported.single()
        assertEquals("my-skill", record.name)
        assertEquals(SkillSourceKind.ZIP, record.source.kind)
        assertFalse(record.source.canUpdate)
        assertEquals(
            listOf(
                "references/spec.md",
                "scripts/deploy.sh",
                "assets/logo.png",
                "templates/prompt.txt",
            ),
            record.bundledFiles,
        )
        assertArrayEquals(pngBytes, record.skillDir.resolve("assets/logo.png").readBytes())
        assertTrue(record.skillDir.resolve("scripts/deploy.sh").canExecute())
        assertFalse(record.skillDir.resolve(".DS_Store").exists())
        assertNotNull(SkillSource.readFrom(record.skillDir))
    }

    @Test
    fun `imports local directory and SAF tree with one-tap update`() {
        val skillsRoot = tempFolder.newFolder("skills")
        val localSource = tempFolder.newFolder("local-skill-src")
        var clockMs = 1_000L
        val importer = SkillPackageImporter(
            skillsRootProvider = { skillsRoot },
            clock = { clockMs },
        )

        localSource.resolve("SKILL.md").writeText("---\nname: dir-skill\ndescription: v1\n---\nBody v1")
        localSource.resolve("references").apply { mkdirs() }.resolve("old.md").writeText("old ref")
        localSource.resolve(".git").apply { mkdirs() }.resolve("config").writeText("ignored")

        val importedDir = importer.importFromDirectory(localSource).single()
        assertEquals("dir-skill", importedDir.name)
        assertEquals(SkillSourceKind.LOCAL_DIR, importedDir.source.kind)
        assertTrue(importedDir.source.canUpdate)
        assertEquals(listOf("references/old.md"), importedDir.bundledFiles)
        assertFalse(importedDir.skillDir.resolve(".git").exists())

        // Mutate source directory and trigger one-tap update
        clockMs = 2_500L
        localSource.resolve("SKILL.md").writeText("---\nname: dir-skill\ndescription: v2\n---\nBody v2")
        localSource.resolve("references/old.md").delete()
        localSource.resolve("scripts").apply { mkdirs() }.resolve("new.py").writeText("#!/usr/bin/env python3\nprint(2)")

        val updatedDir = importer.updateSkill("dir-skill")
        assertEquals("v2", updatedDir.description)
        assertEquals(listOf("scripts/new.py"), updatedDir.bundledFiles)
        assertFalse(updatedDir.skillDir.resolve("references/old.md").exists())
        assertEquals(1_000L, updatedDir.source.importedAtEpochMs)
        assertEquals(2_500L, updatedDir.source.updatedAtEpochMs)

        // SAF tree import & one-tap update
        var safBodyVersion = "saf-v1"
        val safUri = "content://com.android.externalstorage.documents/tree/primary%3ASkills%2Fsaf-skill"
        fun safEntries(): Sequence<SkillStreamEntry> = sequenceOf(
            SkillStreamEntry(
                relativePath = "SKILL.md",
                openStream = { "---\ndescription: $safBodyVersion\n---\n$safBodyVersion".byteInputStream() },
            ),
            SkillStreamEntry(
                relativePath = "templates/card.md",
                openStream = { "Template: $safBodyVersion".byteInputStream() },
            ),
        )

        clockMs = 5_000L
        val safImported = importer.importFromEntries(
            entries = safEntries(),
            rootSlugHint = "saf-skill",
            sourceFactory = { _, _ ->
                SkillSource(
                    kind = SkillSourceKind.SAF_TREE,
                    location = safUri,
                    importedAtEpochMs = clockMs,
                    updatedAtEpochMs = clockMs,
                )
            },
        ).single()
        assertEquals("saf-skill", safImported.name)
        assertEquals("saf-v1", safImported.description)

        clockMs = 9_000L
        safBodyVersion = "saf-v2"
        val safUpdated = importer.updateSkill("saf-skill") { uri ->
            assertEquals(safUri, uri)
            "saf-skill" to safEntries()
        }
        assertEquals("saf-v2", safUpdated.description)
        assertEquals("Template: saf-v2", safUpdated.skillDir.resolve("templates/card.md").readText())
        assertEquals(5_000L, safUpdated.source.importedAtEpochMs)
        assertEquals(9_000L, safUpdated.source.updatedAtEpochMs)
    }

    @Test
    fun `imports from GitHub repo root subdir slash-branch and archive URL with redirect and one-tap update`() {
        val skillsRoot = tempFolder.newFolder("skills")
        var remoteVersion = "1.0.0"

        val fakeHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                when (url) {
                    "https://github.com/acme/mono/archive/feat.zip" -> {
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(404)
                            .message("Not Found")
                            .body("404".toResponseBody("text/plain".toMediaType()))
                            .build()
                    }

                    "https://github.com/acme/mono/archive/feat/v2.zip" -> {
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(302)
                            .message("Found")
                            .header("Location", "https://codeload.github.com/acme/mono/zip/refs/heads/feat/v2")
                            .body("".toResponseBody(null))
                            .build()
                    }

                    "https://codeload.github.com/acme/mono/zip/refs/heads/feat/v2" -> {
                        // Include 150 unrelated files outside skills/target-skill to prove subdir filtering avoids monorepo false quota
                        val entries = LinkedHashMap<String, ByteArray>()
                        repeat(150) { idx ->
                            entries["mono-feat-v2/other/file-$idx.txt"] = "unrelated $idx".toByteArray()
                        }
                        entries["mono-feat-v2/skills/target-skill/SKILL.md"] = """
                            ---
                            name: target-skill
                            description: Remote version $remoteVersion
                            version: $remoteVersion
                            ---
                            Instructions $remoteVersion
                        """.trimIndent().toByteArray()
                        entries["mono-feat-v2/skills/target-skill/references/notes.md"] =
                            "Notes $remoteVersion".toByteArray()
                        val zip = buildZip(entries)
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(zip.toResponseBody("application/zip".toMediaType()))
                            .build()
                    }

                    else -> error("Unexpected URL in test: $url")
                }
            }
            .build()

        val fetcher = SkillRemoteFetcher(
            hostResolver = { listOf(publicIp) },
            baseClient = fakeHttp,
        )
        var now = 10_000L
        val importer = SkillPackageImporter(
            skillsRootProvider = { skillsRoot },
            remoteFetcher = fetcher,
            clock = { now },
        )

        val imported = importer.importFromGitHub(
            "https://github.com/acme/mono/blob/feat/v2/skills/target-skill/SKILL.md"
        ).single()

        assertEquals("target-skill", imported.name)
        assertEquals("Remote version 1.0.0", imported.description)
        assertEquals(SkillSourceKind.GITHUB, imported.source.kind)
        assertEquals("acme", imported.source.githubOwner)
        assertEquals("mono", imported.source.githubRepo)
        assertEquals("feat/v2", imported.source.githubRef)
        assertEquals("skills/target-skill", imported.source.githubSubPath)
        assertEquals("Notes 1.0.0", imported.skillDir.resolve("references/notes.md").readText())

        // One-tap update fetches 2.0.0 directly from resolved (feat/v2, skills/target-skill)
        now = 20_000L
        remoteVersion = "2.0.0"
        val updated = importer.updateSkill("target-skill")
        assertEquals("Remote version 2.0.0", updated.description)
        assertEquals("Notes 2.0.0", updated.skillDir.resolve("references/notes.md").readText())
        assertEquals(10_000L, updated.source.importedAtEpochMs)
        assertEquals(20_000L, updated.source.updatedAtEpochMs)
    }

    @Test
    fun `rejects ZIP Slip absolute paths symlinks header mismatch and directory symlinks`() {
        val skillsRoot = tempFolder.newFolder("skills")
        val importer = SkillPackageImporter(skillsRootProvider = { skillsRoot })

        // 1. ZIP Slip traversal
        val zipSlip = buildZip(
            mapOf(
                "SKILL.md" to "---\nname: bad\ndescription: bad\n---\n".toByteArray(),
                "../escape.txt" to "pwn".toByteArray(),
            )
        )
        assertThrows(SkillPackageSecurityException::class.java) {
            importer.importFromZip(zipSlip)
        }

        // 2. Nested '..' traversal
        val nestedSlip = buildZip(
            mapOf(
                "SKILL.md" to "---\nname: bad\ndescription: bad\n---\n".toByteArray(),
                "references/../../escape.txt" to "pwn".toByteArray(),
            )
        )
        assertThrows(SkillPackageSecurityException::class.java) {
            importer.importFromZip(nestedSlip)
        }

        // 3. Absolute path in ZIP
        val absZip = buildZip(
            mapOf(
                "/etc/passwd" to "root:x:0:0".toByteArray(),
            )
        )
        assertThrows(SkillPackageSecurityException::class.java) {
            importer.importFromZip(absZip)
        }

        // 4. Unix symlink entry inside ZIP (0120777 -> 0xA1FF)
        val symlinkZip = buildRawStoredZip(
            localEntryName = "references/link.md",
            content = "/etc/passwd".toByteArray(),
            unixMode = 0xA1FF,
        )
        assertThrows(SkillPackageSecurityException::class.java) {
            importer.importFromZip(symlinkZip)
        }

        // 5. Local header vs central directory mismatch attack
        val mismatchZip = buildRawStoredZip(
            localEntryName = "../evil.txt",
            centralEntryName = "SKILL.md",
            content = "---\nname: ok\ndescription: ok\n---\n".toByteArray(),
        )
        assertThrows(SkillPackageSecurityException::class.java) {
            importer.importFromZip(mismatchZip)
        }

        // 6. Symlink inside local directory import
        val srcDir = tempFolder.newFolder("dir-with-symlink")
        val outside = tempFolder.newFile("outside-secret.txt").apply { writeText("secret") }
        srcDir.resolve("SKILL.md").writeText("---\nname: sym-dir\ndescription: test\n---\nbody")
        if (TestPlatformSupport.createSymbolicLinkOrNull(srcDir.resolve("leak.txt"), outside)) {
            assertThrows(SkillPackageSecurityException::class.java) {
                importer.importFromDirectory(srcDir)
            }
        }
    }

    @Test
    fun `enforces 2 MiB single-file 16 MiB total and 128-file caps`() {
        val skillsRoot = tempFolder.newFolder("skills")
        val importer = SkillPackageImporter(skillsRootProvider = { skillsRoot })
        val validMd = "---\nname: quota-skill\ndescription: quota test\n---\nbody".toByteArray()

        // 1. Single file > 2 MiB
        val over2MiB = ByteArray(2 * 1024 * 1024 + 1) { 'x'.code.toByte() }
        val singleCapZip = buildZip(
            mapOf(
                "SKILL.md" to validMd,
                "assets/big.bin" to over2MiB,
            )
        )
        assertThrows(SkillPackageQuotaException::class.java) {
            importer.importFromZip(singleCapZip)
        }

        // 2. Total > 16 MiB across files each <= 2 MiB (9 * 1.9 MiB = 17.1 MiB)
        val chunk = ByteArray(1_950_000) { 'a'.code.toByte() }
        val totalEntries = LinkedHashMap<String, ByteArray>().apply {
            put("SKILL.md", validMd)
            repeat(9) { i -> put("assets/part-$i.bin", chunk) }
        }
        val totalCapZip = buildZip(totalEntries)
        assertThrows(SkillPackageQuotaException::class.java) {
            importer.importFromZip(totalCapZip)
        }

        // 3. File count > 128 (SKILL.md + 128 files = 129 files)
        val manyEntries = LinkedHashMap<String, ByteArray>().apply {
            put("SKILL.md", validMd)
            repeat(128) { i -> put("references/ref-$i.md", "# $i".toByteArray()) }
        }
        val countCapZip = buildZip(manyEntries)
        assertThrows(SkillPackageQuotaException::class.java) {
            importer.importFromZip(countCapZip)
        }
    }

    @Test
    fun `enforces HTTPS and SSRF guard on direct URLs DNS resolution and HTTP redirects`() {
        // 1. Non-HTTPS, credentials, localhost, internal/private literals
        val blockedUrls = listOf(
            "http://github.com/owner/repo",
            "ftp://github.com/owner/repo.zip",
            "https://user:secret@github.com/owner/repo",
            "https://localhost/skill.zip",
            "https://nas.local/skill.zip",
            "https://metadata.internal/skill.zip",
            "https://127.0.0.1/skill.zip",
            "https://10.0.0.1/skill.zip",
            "https://172.16.10.2/skill.zip",
            "https://192.168.1.50/skill.zip",
            "https://169.254.169.254/latest/meta-data/skill.zip",
            "https://100.64.0.10/skill.zip",
            "https://[::1]/skill.zip",
            "https://[::ffff:127.0.0.1]/skill.zip",
            "https://[fc00::1]/skill.zip",
            "https://[fe80::1]/skill.zip",
        )
        for (badUrl in blockedUrls) {
            assertThrows("Expected SSRF rejection for $badUrl", SkillPackageSecurityException::class.java) {
                SsrfGuard.validateHttpsUrl(badUrl)
            }
        }

        // 2. DNS rebinding to private IPv4 / IPv6 is blocked before socket connect
        val dnsRebindFetcher = SkillRemoteFetcher(
            hostResolver = { hostname ->
                listOf(InetAddress.getByAddress(hostname, byteArrayOf(10, 0, 0, 8)))
            },
        )
        assertThrows(SkillPackageSecurityException::class.java) {
            dnsRebindFetcher.downloadBytes("https://skills.example.com/pkg.zip")
        }

        // 3. HTTP 302 redirect to private IP or plain HTTP is blocked
        val redirectHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "https://169.254.169.254/latest/skill.zip")
                    .body("".toResponseBody(null))
                    .build()
            }
            .build()
        val redirectFetcher = SkillRemoteFetcher(
            hostResolver = { listOf(publicIp) },
            baseClient = redirectHttp,
        )
        assertThrows(SkillPackageSecurityException::class.java) {
            redirectFetcher.downloadBytes("https://skills.example.com/pkg.zip")
        }
    }
}
