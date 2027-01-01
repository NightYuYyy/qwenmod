package me.rerere.rikkahub.data.datastore

import me.rerere.rikkahub.data.sync.s3.S3Config
import org.junit.Assert.assertEquals
import org.junit.Test

class BackupProfilesTest {
    @Test
    fun `legacy single configs seed first profile without changing backup items`() {
        val settings = Settings(
            webDavConfig = WebDavConfig(
                url = "https://dav.example.com",
                items = listOf(WebDavConfig.BackupItem.DATABASE, WebDavConfig.BackupItem.FILES),
            ),
            s3Config = S3Config(bucket = "legacy-bucket"),
        ).normalized()

        assertEquals(1, settings.webDavConfigs.size)
        assertEquals(WebDavConfig.LEGACY_ID, settings.webDavConfigs.single().id)
        assertEquals(WebDavConfig.defaultName(1), settings.webDavConfigs.single().name)
        assertEquals(
            listOf(WebDavConfig.BackupItem.DATABASE, WebDavConfig.BackupItem.FILES),
            settings.webDavConfigs.single().items,
        )
        assertEquals(settings.webDavConfigs.single(), settings.webDavConfig)
        assertEquals(WebDavConfig.LEGACY_ID, settings.selectedWebDavConfigId)

        assertEquals(1, settings.s3Configs.size)
        assertEquals(S3Config.LEGACY_ID, settings.s3Configs.single().id)
        assertEquals("legacy-bucket", settings.s3Configs.single().bucket)
        assertEquals(settings.s3Configs.single(), settings.s3Config)
        assertEquals(S3Config.LEGACY_ID, settings.selectedS3ConfigId)
    }

    @Test
    fun `multiple profiles keep their ids and selected profile`() {
        val webDav = listOf(
            WebDavConfig(id = "dav-a", name = "家用", url = "https://a.example.com"),
            WebDavConfig(id = "dav-b", name = "公司", url = "https://b.example.com"),
        )
        val s3 = listOf(
            S3Config(id = "s3-a", name = "备份 A", bucket = "bucket-a"),
            S3Config(id = "s3-b", name = "备份 B", bucket = "bucket-b"),
        )
        val settings = Settings(
            webDavConfigs = webDav,
            s3Configs = s3,
            selectedWebDavConfigId = "dav-b",
            selectedS3ConfigId = "s3-b",
        ).normalized()

        assertEquals(webDav, settings.webDavConfigs)
        assertEquals(s3, settings.s3Configs)
        assertEquals("dav-b", settings.selectedWebDavConfigId)
        assertEquals("s3-b", settings.selectedS3ConfigId)
        assertEquals(webDav.first(), settings.webDavConfig)
        assertEquals(s3.first(), settings.s3Config)
    }

    @Test
    fun `stale selected profile falls back to first profile`() {
        val settings = Settings(
            webDavConfigs = listOf(WebDavConfig(id = "dav-a", name = "A")),
            s3Configs = listOf(S3Config(id = "s3-a", name = "A")),
            selectedWebDavConfigId = "missing",
            selectedS3ConfigId = "missing",
        ).normalized()

        assertEquals("dav-a", settings.selectedWebDavConfigId)
        assertEquals("s3-a", settings.selectedS3ConfigId)
    }

    @Test
    fun `webdav default path uses qwen_backups and migrates the old default`() {
        assertEquals("qwen_backups", WebDavConfig().path)

        val settings = Settings(
            webDavConfigs = listOf(
                WebDavConfig(id = "dav-old-default", path = "rikkahub_backups"),
                WebDavConfig(id = "dav-custom", path = "my_backups"),
            ),
        ).normalized()

        assertEquals("qwen_backups", settings.webDavConfigs[0].path)
        assertEquals("my_backups", settings.webDavConfigs[1].path)
    }

    @Test
    fun `local backup items default to chat and settings`() {
        assertEquals(
            listOf(WebDavConfig.BackupItem.DATABASE, WebDavConfig.BackupItem.SETTINGS),
            Settings().localBackupItems,
        )
    }
}
