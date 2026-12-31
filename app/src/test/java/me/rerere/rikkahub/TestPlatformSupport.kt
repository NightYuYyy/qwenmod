package me.rerere.rikkahub

import java.io.File
import java.io.IOException
import java.nio.file.Files

/** 测试在不同宿主机平台上的能力探测 */
object TestPlatformSupport {
    /** 工作区 guest 路径 / PRoot bind mount 依赖 POSIX 绝对路径，Windows 盘符路径不能作为挂载点 */
    val isPosixHost: Boolean
        get() = File.separatorChar == '/'

    /**
     * 尝试创建符号链接。
     * Windows 普通账户默认没有 SeCreateSymbolicLinkPrivilege，会抛出 FileSystemException，此时返回 false，
     * 让测试跳过依赖本地符号链接的断言，其余断言继续执行。
     */
    fun createSymbolicLinkOrNull(link: File, target: File): Boolean {
        link.parentFile?.mkdirs()
        return try {
            Files.createSymbolicLink(link.toPath(), target.toPath())
            true
        } catch (_: UnsupportedOperationException) {
            false
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
}
