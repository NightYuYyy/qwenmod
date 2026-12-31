package me.rerere.rikkahub.data.workspace

import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.utils.exportToUriViaTempFile
import me.rerere.ui.toast.ToasterState
import java.io.File
import java.io.OutputStream
import java.util.UUID

/** Metadata returned without loading the file into memory. */
data class WorkspaceFileInfo(
    val reference: WorkspaceFileReference,
    val name: String,
    val sizeBytes: Long?,
    val mimeType: String,
)

/**
 * The single file-delivery boundary used by Markdown links and assistant file cards.
 * Every operation resolves through WorkspaceRepository, so local and SSH workspaces
 * share the same path validation and streaming export implementation.
 */
class WorkspaceFileDelivery(
    private val repository: WorkspaceRepository,
) {
    suspend fun inspect(workspaceId: String, rawPath: String): WorkspaceFileInfo? {
        val layout = repository.layout(workspaceId) ?: return null
        val path = WorkspaceFileReferences.resolve(rawPath, layout) ?: return null
        val reference = WorkspaceFileReference(path, WorkspaceFileReference.Source.MARKDOWN)
        val size = try {
            repository.absoluteFileSize(workspaceId, path)
        } catch (_: Exception) {
            null
        }
        return WorkspaceFileInfo(
            reference = reference,
            name = path.substringAfterLast('/').ifBlank { path },
            sizeBytes = size,
            mimeType = mimeTypeFor(path),
        )
    }

    suspend fun writeTo(workspaceId: String, rawPath: String, output: OutputStream) {
        val layout = repository.layout(workspaceId) ?: error("Workspace is not available")
        val path = WorkspaceFileReferences.resolve(rawPath, layout)
            ?: error("Path is outside the workspace: $rawPath")
        repository.exportAbsoluteFile(workspaceId, path, output)
    }

    suspend fun saveToUri(
        context: Context,
        workspaceId: String,
        rawPath: String,
        uri: android.net.Uri,
        toaster: ToasterState,
    ) {
        context.exportToUriViaTempFile(uri, toaster) { output ->
            writeTo(workspaceId, rawPath, output)
        }
    }

    /** Opens a local file directly, or materializes an SSH file to a unique cache file. */
    suspend fun open(context: Context, workspaceId: String, rawPath: String) {
        val file = materializeForUse(context, workspaceId, rawPath)
        val info = inspect(workspaceId, rawPath) ?: error("File is not in the workspace")
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, info.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, null))
    }

    /** Shares a local or remote file through a unique cache file and a read-only URI. */
    suspend fun share(context: Context, workspaceId: String, rawPath: String) {
        val file = materializeForUse(context, workspaceId, rawPath)
        val info = inspect(workspaceId, rawPath) ?: error("File is not in the workspace")
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = info.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, null))
    }

    private suspend fun materializeForUse(context: Context, workspaceId: String, rawPath: String): File {
        val layout = repository.layout(workspaceId) ?: error("Workspace is not available")
        val path = WorkspaceFileReferences.resolve(rawPath, layout)
            ?: error("Path is outside the workspace: $rawPath")
        val local = try {
            repository.resolveAbsoluteFile(workspaceId, path)
        } catch (_: Exception) {
            null
        }
        if (local?.isFile == true) return local
        val size = repository.absoluteFileSize(workspaceId, path)
        require(size <= MAX_CACHE_BYTES) {
            "File is too large to open or share (${size / (1024 * 1024)} MB)"
        }
        val dir = File(context.cacheDir, CACHE_DIR).apply { mkdirs() }
        cleanupCache(dir)
        val ext = path.substringAfterLast('.', "").takeIf { it.matches(Regex("[A-Za-z0-9]{1,12}")) }
        val suffix = ext?.let { ".$it" } ?: ".bin"
        val file = File(dir, "workspace_${UUID.randomUUID()}$suffix")
        try {
            withContext(Dispatchers.IO) {
                file.outputStream().use { output -> repository.exportAbsoluteFile(workspaceId, path, output) }
            }
            return file
        } catch (error: Throwable) {
            file.delete()
            throw error
        }
    }

    companion object {
        const val CACHE_DIR = "workspace_delivery"
        const val MAX_CACHE_BYTES = 256L * 1024 * 1024
        const val CACHE_MAX_AGE_MILLIS = 24L * 60 * 60 * 1000

        fun cleanupCache(cacheDir: File, now: Long = System.currentTimeMillis()) {
            cacheDir.listFiles()?.forEach { file ->
                if (now - file.lastModified() > CACHE_MAX_AGE_MILLIS) file.delete()
            }
        }

        fun mimeTypeFor(path: String): String {
            val extension = path.substringAfterLast('.', "").lowercase()
            return FALLBACK_MIME_TYPES[extension]
                ?: runCatching { MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) }.getOrNull()
                ?: "application/octet-stream"
        }

        private val FALLBACK_MIME_TYPES = mapOf(
            "csv" to "text/csv",
            "md" to "text/markdown",
            "markdown" to "text/markdown",
            "json" to "application/json",
            "xml" to "application/xml",
            "yaml" to "application/yaml",
            "yml" to "application/yaml",
            "pdf" to "application/pdf",
            "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "xls" to "application/vnd.ms-excel",
            "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        )
    }
}
