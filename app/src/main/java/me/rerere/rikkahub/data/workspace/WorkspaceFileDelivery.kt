package me.rerere.rikkahub.data.workspace

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.utils.exportToUriViaTempFile
import me.rerere.rikkahub.utils.reportExportFailure
import me.rerere.ui.toast.ToasterState
import java.io.File
import java.io.FileNotFoundException
import java.io.OutputStream
import java.util.UUID

/** Metadata returned without loading the file into memory. */
data class WorkspaceFileInfo(
    val reference: WorkspaceFileReference,
    val name: String,
    val sizeBytes: Long,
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
    suspend fun inspect(workspaceId: String, reference: WorkspaceFileReference): WorkspaceFileInfo? {
        val path = reference.path
        val size = try {
            val layout = repository.layout(workspaceId) ?: return null
            if (layout.resolveDeliveryPath(path) != path) return null
            repository.absoluteFileSize(workspaceId, path)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        }
        return WorkspaceFileInfo(
            reference = reference,
            name = path.substringAfterLast('/'),
            sizeBytes = size,
            mimeType = mimeTypeFor(path),
        )
    }

    private suspend fun requireAvailable(workspaceId: String, reference: WorkspaceFileReference): WorkspaceFileInfo =
        inspect(workspaceId, reference) ?: throw FileNotFoundException(UNAVAILABLE)

    suspend fun writeTo(workspaceId: String, reference: WorkspaceFileReference, output: OutputStream) {
        requireAvailable(workspaceId, reference)
        repository.exportAbsoluteFile(workspaceId, reference.path, output)
    }

    suspend fun saveToUri(
        context: Context,
        workspaceId: String,
        reference: WorkspaceFileReference,
        uri: Uri,
        toaster: ToasterState,
    ) {
        context.exportToUriViaTempFile(uri, toaster) { output ->
            writeTo(workspaceId, reference, output)
        }
    }

    suspend fun open(context: Context, workspaceId: String, reference: WorkspaceFileReference) {
        val info = requireAvailable(workspaceId, reference)
        val uri = contentUri(context, workspaceId, info)
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, info.mimeType)
        context.launchChooser(intent)
    }

    suspend fun share(context: Context, workspaceId: String, reference: WorkspaceFileReference) {
        val info = requireAvailable(workspaceId, reference)
        val uri = contentUri(context, workspaceId, info)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = info.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
        }
        context.launchChooser(intent)
    }

    private fun Context.launchChooser(intent: Intent) {
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // Delivery uses the application context so a slow export cannot retain a destroyed Activity.
        startActivity(Intent.createChooser(intent, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private suspend fun contentUri(context: Context, workspaceId: String, info: WorkspaceFileInfo): Uri =
        withContext(Dispatchers.IO) {
            val path = info.reference.path
            provideFile(
                info = info,
                local = repository.resolveAbsoluteFile(workspaceId, path),
                cacheDir = File(context.cacheDir, CACHE_DIR),
                uriForFile = { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it) },
                export = { repository.exportAbsoluteFile(workspaceId, path, it) },
            )
        }

    companion object {
        const val UNAVAILABLE = "This workspace file is unavailable or has been deleted."
        const val CACHE_DIR = "workspace_delivery"
        const val MAX_CACHE_BYTES = 256L * 1024 * 1024
        const val CACHE_MAX_AGE_MILLIS = 24L * 60 * 60 * 1000

        /** A mounted file can be readable by the app but outside every configured FileProvider root. */
        internal suspend fun <T> provideFile(
            info: WorkspaceFileInfo,
            local: File?,
            cacheDir: File,
            uriForFile: (File) -> T,
            export: suspend (OutputStream) -> Unit,
        ): T {
            if (local != null) {
                if (!local.isFile) throw FileNotFoundException(UNAVAILABLE)
                try {
                    return uriForFile(local)
                } catch (_: IllegalArgumentException) {
                    // Keep the provider roots narrow and use the same cache path as SSH.
                }
            }
            require(info.sizeBytes <= MAX_CACHE_BYTES) {
                "File is too large to open or share (${info.sizeBytes / (1024 * 1024)} MB)"
            }
            cacheDir.mkdirs()
            cleanupCache(cacheDir)
            val ext = info.name.substringAfterLast('.', "").takeIf { it.matches(Regex("[A-Za-z0-9]{1,12}")) }
            val file = File(cacheDir, "workspace_${UUID.randomUUID()}.${ext ?: "bin"}")
            try {
                file.outputStream().use { export(it) }
                return uriForFile(file)
            } catch (error: Throwable) {
                file.delete()
                throw error
            }
        }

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

// SSH delivery can outlive the message's composition or the chat page. Cancellation of AppScope still propagates.
internal fun AppScope.launchWorkspaceDelivery(onFailure: (Exception) -> Unit, action: suspend () -> Unit) = launch {
    reportExportFailure(onFailure, action)
}
