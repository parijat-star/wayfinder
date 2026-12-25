// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.ContentResolver
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import java.io.File
import java.io.IOException

/**
 * Android [SystemTrashBridge] implementation that delegates `.trash-storage` moves and restores to
 * Android 17+ [MediaStore.trashFile] / [MediaStore.restoreFileFromTrash] (`mark_file_as_trashed` /
 * `mark_file_as_restored`, gated on `TRASH_BEHAVIOR_CHANGE` requiring `targetSdk >= 37`), while returning
 * `null` on Android 11–16 so [TrashManager] performs compatible `.trash-storage` operations directly.
 */
class AndroidSystemTrashBridge(context: Context) : SystemTrashBridge {
    private val appContext = context.applicationContext ?: context

    @Volatile
    private var mediaProviderPathOpUnsupported: Boolean = false

    override fun trashFile(path: String): String? {
        val fallbackError = "Can't move \"${File(path).name}\" to Trash"
        if (Build.VERSION.SDK_INT >= 37) {
            val resolver = runCatching { appContext.contentResolver }.getOrNull() ?: return null
            return try {
                MediaStore.trashFile(resolver, path).takeIf { it.isNotBlank() }
                    ?: throw IOException(fallbackError)
            } catch (_: UnsupportedOperationException) {
                null
            } catch (e: Exception) {
                throw IOException(cleanProviderErrorMessage(e, fallbackError), e)
            }
        }
        val extras = Bundle().apply {
            putString(EXTRA_FILE_PATH, path)
        }
        return callMediaProviderPathOp(CALL_TRASH_FILE, extras, fallbackError)
    }

    override fun restoreFile(trashedPath: String, targetParentPath: String?): String? {
        val cleanName = TrashManager.cleanTrashPrefix(File(trashedPath).name)
        val fallbackError = "Can't restore \"$cleanName\" from Trash"
        if (Build.VERSION.SDK_INT >= 37) {
            val resolver = runCatching { appContext.contentResolver }.getOrNull() ?: return null
            return try {
                MediaStore.restoreFileFromTrash(resolver, trashedPath, targetParentPath).takeIf { it.isNotBlank() }
                    ?: throw IOException(fallbackError)
            } catch (_: UnsupportedOperationException) {
                null
            } catch (e: Exception) {
                throw IOException(cleanProviderErrorMessage(e, fallbackError), e)
            }
        }
        val extras = Bundle().apply {
            putString(EXTRA_FILE_PATH, trashedPath)
            if (!targetParentPath.isNullOrBlank()) {
                putString(EXTRA_TARGET_PARENT_PATH, targetParentPath)
            }
        }
        return callMediaProviderPathOp(CALL_RESTORE_FILE_FROM_TRASH, extras, fallbackError)
    }

    private fun callMediaProviderPathOp(method: String, extras: Bundle, fallbackError: String): String? {
        if (mediaProviderPathOpUnsupported) return null
        val resolver = runCatching { appContext.contentResolver }.getOrNull() ?: return null
        val client = runCatching { resolver.acquireUnstableContentProviderClient(MediaStore.AUTHORITY) }.getOrNull()
            ?: runCatching { resolver.acquireContentProviderClient(MediaStore.AUTHORITY) }.getOrNull()
            ?: return null
        return try {
            val res = client.call(MediaStore.AUTHORITY, method, null, extras)
            res?.getString(EXTRA_FILE_PATH)?.takeIf { it.isNotBlank() }
        } catch (_: UnsupportedOperationException) {
            // Android 11–16 (without the Android 17 path-based Trash API): cache unsupported status to avoid
            // repeated per-file ContentProviderClient IPC during bulk Trash operations.
            mediaProviderPathOpUnsupported = true
            null
        } catch (e: Exception) {
            throw IOException(cleanProviderErrorMessage(e, fallbackError), e)
        } finally {
            runCatching { client.close() }
        }
    }

    override fun onDirectFileTransfer(fromPath: String, toPath: String) {
        runCatching {
            MediaScannerConnection.scanFile(appContext, arrayOf(fromPath, toPath), null, null)
        }
    }

    override fun onPermanentDelete(trashedPath: String) {
        deleteTrashedMediaRows(
            where = "${MediaStore.MediaColumns.DATA} = ? OR ${MediaStore.MediaColumns.DATA} LIKE ?",
            args = arrayOf(trashedPath, "${escapeLike(trashedPath)}/%"),
        )
    }

    override fun onEmptyTrash(trashRootPath: String) {
        val norm = FsPath.normalize(trashRootPath)
        deleteTrashedMediaRows(
            where = "${MediaStore.MediaColumns.DATA} LIKE ?",
            args = arrayOf("${escapeLike(norm)}/%"),
        )
    }

    private fun deleteTrashedMediaRows(where: String, args: Array<String>) {
        runCatching {
            val uri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
            val queryArgs = Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "$where ESCAPE '\\'")
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
            }
            appContext.contentResolver.delete(uri, queryArgs)
        }
    }

    companion object {
        internal const val CALL_TRASH_FILE = "mark_file_as_trashed"
        internal const val CALL_RESTORE_FILE_FROM_TRASH = "mark_file_as_restored"
        internal const val EXTRA_FILE_PATH = "file_path"
        internal const val EXTRA_TARGET_PARENT_PATH = "parent_file_path"

        internal fun cleanProviderErrorMessage(error: Throwable, fallback: String): String {
            val raw = (error.cause?.message ?: error.message).orEmpty().trim()
            if (raw.isEmpty()) return fallback
            if (raw.contains("This path is not allowed to trash", ignoreCase = true)) {
                return "$fallback (protected system folder)"
            }
            // Strip leading "java.lang.IllegalArgumentException: " prefixes from Binder-wrapped exceptions.
            val stripped = raw.replace(Regex("""^(?:[a-zA-Z0-9_.$]+Exception:\s*)+"""), "").trim()
            return stripped.ifEmpty { fallback }
        }

        internal fun escapeLike(raw: String): String = buildString(raw.length + 4) {
            for (c in raw) {
                if (c == '\\' || c == '%' || c == '_') append('\\')
                append(c)
            }
        }
    }
}
