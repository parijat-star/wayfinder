// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.accounts.AccountManager
import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * FileSystem implementation for Google Drive using the Google Drive REST API v3.
 *
 * Paths: `gdrive://<email>/<folderId>`
 * Top-level "My Drive": `gdrive://<email>/root`
 */
class DriveRestFileSystem(
    private val context: Context? = null,
    private val client: OkHttpClient = defaultClient(),
    private val tokenOverride: ((String) -> String?)? = null,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) : RemoteFileSystem {

    private data class CachedToken(val token: String, val expiresAtMs: Long)

    private val tokenCache = ConcurrentHashMap<String, CachedToken>()
    private val idToParent = ConcurrentHashMap<String, String>()
    private val createdPathToId = ConcurrentHashMap<String, String>()

    internal fun parentOf(path: String): String? = idToParent[FsPath.normalize(path)]
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    fun setToken(email: String, token: String) {
        tokenCache[email.lowercase()] = CachedToken(token, clockMillis() + TOKEN_TTL_MS)
    }

    fun invalidateToken(email: String, failedToken: String? = null) {
        val key = email.lowercase()
        val tokenToInvalidate = if (failedToken == null) {
            tokenCache.remove(key)?.token
        } else {
            val current = tokenCache[key]
            if (current != null && current.token == failedToken) {
                tokenCache.remove(key, current)
            }
            failedToken
        }
        if (tokenToInvalidate != null && tokenOverride == null) {
            context?.let { ctx ->
                runCatching { AccountManager.get(ctx).invalidateAuthToken("com.google", tokenToInvalidate) }
            }
        }
    }

    override fun disconnect(key: String) {
        val stripped = if (key.startsWith("gdrive://", ignoreCase = true)) {
            key.substring("gdrive://".length)
        } else {
            key
        }
        val email = stripped.substringBefore('/').lowercase()
        if (email.isBlank()) return
        tokenCache.remove(email)
        val prefix = "gdrive://$email/"
        idToParent.keys.removeIf { it.startsWith(prefix, ignoreCase = true) }
        createdPathToId.keys.removeIf { it.startsWith(prefix, ignoreCase = true) }
    }

    /**
     * Obtains an OAuth 2.0 access token for [email] via Android's AccountManager or [tokenOverride].
     */
    fun getToken(email: String): String {
        tokenOverride?.invoke(email)?.let { return it }
        val key = email.lowercase()
        val cached = tokenCache[key]
        if (cached != null) {
            if (clockMillis() < cached.expiresAtMs) return cached.token
            tokenCache.remove(key, cached)
        }

        return runCatching {
            val am = context?.let { AccountManager.get(it) } ?: throw IOException("AccountManager unavailable")
            val account = android.accounts.Account(email, "com.google")

            val scope = "oauth2:https://www.googleapis.com/auth/drive"
            val future = am.getAuthToken(account, scope, null, false, null, null)
            val bundle = future.result
            val token = bundle.getString(AccountManager.KEY_AUTHTOKEN)
                ?: bundle.getString("authtoken")
                ?: throw IOException("Could not obtain auth token for Google Drive. Please ensure OAuth Client ID is registered in Google Cloud Console.")
            tokenCache[key] = CachedToken(token, clockMillis() + TOKEN_TTL_MS)
            token
        }.getOrElse { e ->
            throw IOException(
                "Google Drive authorization required: ${e.message ?: "Authentication failed"}. " +
                    "Ensure an OAuth 2.0 Android client ID for this app's signing certificate is configured, or mount Google Drive via Add folder.",
                e,
            )
        }
    }

    companion object {
        private const val TOKEN_TTL_MS = 50L * 60_000L

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        /** True when [id] is a safe Google Drive file/folder identifier (prevents query & URL injection). */
        fun isSafeDriveId(id: String): Boolean =
            id.isNotEmpty() && id.length <= 256 && id != "." && id != ".." &&
                id.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' || it == '.' }

        fun requireSafeDriveId(id: String): String {
            if (!isSafeDriveId(id)) throw IOException("Invalid Google Drive ID")
            return id
        }
    }

    /** Parses `gdrive://<email>/<folderId>` into (email, folderId). */
    fun parsePath(path: String): Pair<String, String> {
        val trimmed = path.removePrefix("gdrive://").trim('/')
        val email = trimmed.substringBefore('/')
        val rest = trimmed.substringAfter('/', "").ifBlank { "root" }
        return email to rest
    }

    private fun isNamedPath(norm: String): Boolean {
        if (!FsPath.isGdrive(norm)) return false
        val trimmed = norm.removePrefix("gdrive://").trim('/')
        val rest = trimmed.substringAfter('/', "")
        return rest.contains('/')
    }

    private fun resolveCachedId(norm: String): String? =
        if (isNamedPath(norm) && !idToParent.containsKey(norm)) createdPathToId[norm] else null

    private fun accountRelPath(path: String, accountPrefix: String): String? =
        if (path.startsWith(accountPrefix, ignoreCase = true)) path.substring(accountPrefix.length) else null

    private fun resolveParentAndName(path: String): Triple<String, String, String> {
        val norm = FsPath.normalize(path)
        if (!FsPath.isGdrive(norm)) throw IOException("Invalid Google Drive path")
        val trimmed = norm.removePrefix("gdrive://").trim('/')
        val email = trimmed.substringBefore('/')
        val rest = trimmed.substringAfter('/', "")
        if (email.isBlank() || rest.isBlank()) throw IOException("Invalid Google Drive path")
        if (!rest.contains('/')) {
            val name = rest
            FsPath.nameError(name)?.let { throw IOException(it) }
            val parentId = requireSafeDriveId(idToParent[norm]?.let { parsePath(it).second } ?: "root")
            return Triple(email, parentId, name)
        }
        val name = rest.substringAfterLast('/')
        FsPath.nameError(name)?.let { throw IOException(it) }
        val parentRel = rest.substringBeforeLast('/')
        val parentPath = "gdrive://$email/$parentRel"
        val rawParent = resolveCachedId(parentPath)
            ?: if (!parentRel.contains('/')) parentRel
            else throw IOException("Unknown Google Drive parent folder")
        val parentId = requireSafeDriveId(rawParent)
        return Triple(email, parentId, name)
    }

    private fun recordCreatedPath(email: String, normPath: String, parentId: String, name: String, id: String) {
        val rootPath = "gdrive://$email/root"
        if (isNamedPath(normPath) && !normPath.equals(rootPath, ignoreCase = true)) {
            createdPathToId[normPath] = id
        }
        if (parentId == "root") {
            createdPathToId["$rootPath/$name"] = id
        }
        idToParent["gdrive://$email/$id"] = "gdrive://$email/$parentId"
    }

    override fun list(path: String): List<FileEntry> {
        val normParent = FsPath.normalize(path)
        val (email, rawFolderId) = parsePath(normParent)
        val folderId = requireSafeDriveId(resolveCachedId(normParent) ?: rawFolderId)
        val token = getToken(email)

        val query = "'$folderId' in parents and trashed = false"
        val url = "https://www.googleapis.com/drive/v3/files" +
            "?q=${java.net.URLEncoder.encode(query, "UTF-8")}" +
            "&fields=files(id,name,mimeType,size,modifiedTime)" +
            "&pageSize=1000"

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .get()
            .build()

        val body = client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val code = resp.code
                if (code == 401) invalidateToken(email, token)
                throw IOException("Google Drive list failed (HTTP $code)")
            }
            resp.body?.string() ?: throw IOException("Empty response from Google Drive")
        }
        val json = JSONObject(body)
        val filesArray = json.optJSONArray("files") ?: JSONArray()
        val entries = mutableListOf<FileEntry>()

        for (i in 0 until filesArray.length()) {
            val f = filesArray.getJSONObject(i)
            val id = f.optString("id")
            if (!isSafeDriveId(id)) continue
            val name = safeDisplayName(f.optString("name", "Untitled")) ?: continue
            val mime = f.optString("mimeType", "")
            val isDir = mime == "application/vnd.google-apps.folder"
            val size = if (isDir) 0L else f.optLong("size", 0L).coerceAtLeast(0L)
            val modifiedTime = parseIsoTime(f.optString("modifiedTime"))
            val childPath = "gdrive://$email/$id"
            idToParent[childPath] = if (isNamedPath(normParent)) normParent else "gdrive://$email/$folderId"
            val namedPath = "$normParent/$name"
            val rootPath = "gdrive://$email/root"
            if (isNamedPath(namedPath) && !namedPath.equals(rootPath, ignoreCase = true)) {
                createdPathToId[namedPath] = id
            }
            if (folderId == "root") {
                createdPathToId["$rootPath/$name"] = id
            }

            entries += FileEntry(
                path = childPath,
                name = name,
                isDir = isDir,
                size = size,
                modified = modifiedTime,
                subtitle = "Google Drive",
            )
        }
        return entries.sortedWith(compareByDescending<FileEntry> { it.isDir }.thenBy { it.name.lowercase() })
    }

    override fun stat(path: String): FileEntry? {
        val norm = FsPath.normalize(path)
        val (email, rawFileId) = parsePath(norm)
        if (rawFileId == "root" || rawFileId.isBlank()) {
            return FileEntry(path = path, name = "My Drive", isDir = true, modified = System.currentTimeMillis())
        }
        val fileId = resolveCachedId(norm) ?: rawFileId
        if (!isSafeDriveId(fileId)) return null
        return runCatching {
            val token = getToken(email)
            val url = "https://www.googleapis.com/drive/v3/files/$fileId?fields=id,name,mimeType,size,modifiedTime"
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    if (resp.code == 401) invalidateToken(email, token)
                    return@runCatching null
                }
                val body = resp.body?.string() ?: return@runCatching null
                val f = JSONObject(body)
                val mime = f.optString("mimeType", "")
                val isDir = mime == "application/vnd.google-apps.folder"
                val safeName = safeDisplayName(f.optString("name", fileId)) ?: fileId
                FileEntry(
                    path = path,
                    name = safeName,
                    isDir = isDir,
                    size = if (isDir) 0L else f.optLong("size", 0L).coerceAtLeast(0L),
                    modified = parseIsoTime(f.optString("modifiedTime")),
                    subtitle = "Google Drive",
                )
            }
        }.getOrNull()
    }

    override fun openInput(path: String): InputStream {
        val norm = FsPath.normalize(path)
        val (email, rawFileId) = parsePath(norm)
        val fileId = requireSafeDriveId(resolveCachedId(norm) ?: rawFileId)
        val token = getToken(email)
        val url = "https://www.googleapis.com/drive/v3/files/$fileId?alt=media"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        val resp = client.newCall(req).execute()
        if (!resp.isSuccessful) {
            val code = resp.code
            if (code == 401) invalidateToken(email, token)
            resp.close()
            throw IOException("Failed to download from Google Drive (HTTP $code)")
        }
        val body = resp.body ?: run {
            resp.close()
            throw IOException("Empty response body from Google Drive")
        }
        return object : FilterInputStream(body.byteStream()) {
            override fun close() {
                try {
                    super.close()
                } finally {
                    resp.close()
                }
            }
        }
    }

    override fun openOutput(path: String): OutputStream {
        val norm = FsPath.normalize(path)
        if (!FsPath.isGdrive(norm)) throw IOException("Invalid Google Drive path")
        val trimmed = norm.removePrefix("gdrive://").trim('/')
        val hasSubPath = trimmed.contains('/')
        val (parsedEmail, parsedRest) = parsePath(norm)
        val knownExistingId = resolveCachedId(norm)
            ?: if (hasSubPath && !parsedRest.contains('/') && idToParent.containsKey(norm)) parsedRest else null
        val targetEmail: String
        val existingId: String?
        val parentId: String?
        val fileName: String?
        if (knownExistingId != null) {
            targetEmail = parsedEmail
            existingId = requireSafeDriveId(knownExistingId)
            parentId = null
            fileName = null
        } else {
            val (email, parent, name) = resolveParentAndName(norm)
            targetEmail = email
            existingId = null
            parentId = parent
            fileName = name
        }
        val token = getToken(targetEmail)
        val cacheDir = runCatching { context?.cacheDir }.getOrNull()
        val tmp = File.createTempFile("wf-gdrive", ".part", cacheDir)
        val fos = try {
            FileOutputStream(tmp).buffered(256 * 1024)
        } catch (e: Throwable) {
            tmp.delete()
            throw e
        }
        return object : FilterOutputStream(fos), AbortableOutputStream {
            private var closed = false
            private var aborted = false
            override fun abort() {
                aborted = true
            }
            override fun write(b: Int) {
                try {
                    out.write(b)
                } catch (e: IOException) {
                    aborted = true
                    tmp.delete()
                    throw e
                }
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                try {
                    out.write(b, off, len)
                } catch (e: IOException) {
                    aborted = true
                    tmp.delete()
                    throw e
                }
            }
            override fun close() {
                if (closed) return
                closed = true
                try {
                    runCatching { super.close() }.onFailure { if (!aborted) throw it }
                    if (aborted) return
                    val req = if (existingId != null) {
                        val url = "https://www.googleapis.com/upload/drive/v3/files/$existingId?uploadType=media"
                        val body = tmp.asRequestBody("application/octet-stream".toMediaType())
                        Request.Builder()
                            .url(url)
                            .header("Authorization", "Bearer $token")
                            .patch(body)
                            .build()
                    } else {
                        val metadata = JSONObject().apply {
                            put("name", fileName!!)
                            put("parents", JSONArray().put(parentId!!))
                        }
                        val body = MultipartBody.Builder()
                            .setType("multipart/related".toMediaType())
                            .addPart(metadata.toString().toRequestBody(jsonMedia))
                            .addPart(tmp.asRequestBody("application/octet-stream".toMediaType()))
                            .build()
                        Request.Builder()
                            .url("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart")
                            .header("Authorization", "Bearer $token")
                            .post(body)
                            .build()
                    }
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            if (resp.code == 401) invalidateToken(targetEmail, token)
                            throw IOException("Failed to upload to Google Drive (HTTP ${resp.code})")
                        }
                        if (existingId == null && parentId != null) {
                            val body = resp.body?.string()
                            val id = body?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it).optString("id") }.getOrNull() }
                            if (id != null && isSafeDriveId(id)) {
                                recordCreatedPath(targetEmail, norm, parentId, fileName!!, id)
                            }
                        }
                    }
                } finally {
                    tmp.delete()
                }
            }
        }
    }

    override fun mkdir(path: String) {
        val norm = FsPath.normalize(path)
        val (email, parent, name) = resolveParentAndName(norm)
        val token = getToken(email)
        val payload = JSONObject().apply {
            put("name", name)
            put("mimeType", "application/vnd.google-apps.folder")
            put("parents", JSONArray().put(parent))
        }
        val req = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files")
            .header("Authorization", "Bearer $token")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                if (resp.code == 401) invalidateToken(email, token)
                throw IOException("Failed to create folder in Google Drive (HTTP ${resp.code})")
            }
            val body = resp.body?.string()
            val id = body?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it).optString("id") }.getOrNull() }
            if (id != null && isSafeDriveId(id)) {
                recordCreatedPath(email, norm, parent, name, id)
            }
        }
    }

    override fun createFile(path: String) {
        val norm = FsPath.normalize(path)
        val (email, parent, name) = resolveParentAndName(norm)
        val token = getToken(email)
        val payload = JSONObject().apply {
            put("name", name)
            put("parents", JSONArray().put(parent))
        }
        val req = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files")
            .header("Authorization", "Bearer $token")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                if (resp.code == 401) invalidateToken(email, token)
                throw IOException("Failed to create file in Google Drive (HTTP ${resp.code})")
            }
            val body = resp.body?.string()
            val id = body?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it).optString("id") }.getOrNull() }
            if (id != null && isSafeDriveId(id)) {
                recordCreatedPath(email, norm, parent, name, id)
            }
        }
    }

    override fun delete(path: String) {
        val norm = FsPath.normalize(path)
        val (email, rawFileId) = parsePath(norm)
        val fileId = requireSafeDriveId(resolveCachedId(norm) ?: rawFileId)
        if (fileId == "root") throw IOException("Cannot delete Google Drive root")
        val token = getToken(email)
        val req = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files/$fileId")
            .header("Authorization", "Bearer $token")
            .delete()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                if (resp.code == 401) invalidateToken(email, token)
                throw IOException("Failed to delete file from Google Drive (HTTP ${resp.code})")
            }
        }
        val accountPrefix = "gdrive://$email/"
        val evictedIds = mutableSetOf(fileId)
        val evictedRels = mutableSetOf(fileId)
        accountRelPath(norm, accountPrefix)?.takeIf { it.isNotEmpty() }?.let { evictedRels += it }
        for ((k, v) in createdPathToId.entries) {
            val rel = accountRelPath(k, accountPrefix) ?: continue
            if (v == fileId) evictedRels += rel
        }
        var changed = true
        while (changed) {
            changed = false
            val newIds = mutableSetOf<String>()
            val newRels = mutableSetOf<String>()
            createdPathToId.entries.removeIf { (k, v) ->
                val rel = accountRelPath(k, accountPrefix) ?: return@removeIf false
                val match = v in evictedIds || evictedRels.any { p -> rel == p || rel.startsWith("$p/") }
                if (match) {
                    if (v !in evictedIds) newIds += v
                    if (v !in evictedRels) newRels += v
                    if (rel !in evictedRels) newRels += rel
                }
                match
            }
            idToParent.entries.removeIf { (k, v) ->
                val keyRel = accountRelPath(k, accountPrefix) ?: return@removeIf false
                val valRel = accountRelPath(v, accountPrefix)
                val match = evictedRels.any { p ->
                    keyRel == p || keyRel.startsWith("$p/") ||
                        (valRel != null && (valRel == p || valRel.startsWith("$p/")))
                }
                if (match) {
                    val childId = parsePath(k).second
                    if (isSafeDriveId(childId) && childId != "root") {
                        if (childId !in evictedIds) newIds += childId
                        if (childId !in evictedRels) newRels += childId
                    }
                    if (keyRel !in evictedRels) newRels += keyRel
                }
                match
            }
            val addedIds = evictedIds.addAll(newIds)
            val addedRels = evictedRels.addAll(newRels)
            if (addedIds || addedRels) {
                changed = true
            }
        }
    }

    override fun rename(path: String, newName: String): String {
        FsPath.nameError(newName)?.let { throw IOException(it) }
        val norm = FsPath.normalize(path)
        val (email, rawFileId) = parsePath(norm)
        val mappedId = resolveCachedId(norm)
        val fileId = requireSafeDriveId(mappedId ?: rawFileId)
        if (fileId == "root") throw IOException("Cannot rename Google Drive root")
        val token = getToken(email)
        val payload = JSONObject().apply { put("name", newName) }
        val req = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files/$fileId")
            .header("Authorization", "Bearer $token")
            .patch(payload.toString().toRequestBody(jsonMedia))
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                if (resp.code == 401) invalidateToken(email, token)
                throw IOException("Failed to rename file in Google Drive (HTTP ${resp.code})")
            }
        }
        val accountPrefix = "gdrive://$email/"
        val rootPath = "gdrive://$email/root"
        val matchedKeys = createdPathToId.entries
            .filter { (k, v) -> k.startsWith(accountPrefix, ignoreCase = true) && v == fileId }
            .map { it.key }
        for (oldKey in matchedKeys) {
            val newKey = "${oldKey.substringBeforeLast('/')}/$newName"
            val descendants = createdPathToId.entries
                .filter { (k, _) -> k.startsWith(accountPrefix, ignoreCase = true) && k.startsWith("$oldKey/") }
                .map { it.key to it.value }
            if (newKey != oldKey) {
                createdPathToId.remove(oldKey, fileId)
                val collidesWithRoot = newKey.equals(rootPath, ignoreCase = true)
                if (!collidesWithRoot && isNamedPath(newKey)) {
                    createdPathToId[newKey] = fileId
                }
                for ((descKey, descId) in descendants) {
                    createdPathToId.remove(descKey, descId)
                    if (!collidesWithRoot && isNamedPath(newKey)) {
                        val updatedDesc = "$newKey/${descKey.removePrefix("$oldKey/")}"
                        createdPathToId[updatedDesc] = descId
                    }
                }
                for ((childKey, parentVal) in idToParent.entries.toList()) {
                    if (parentVal == oldKey) {
                        idToParent[childKey] = newKey
                    } else if (parentVal.startsWith("$oldKey/")) {
                        idToParent[childKey] = "$newKey/${parentVal.removePrefix("$oldKey/")}"
                    }
                }
            }
        }
        if (mappedId != null) {
            val renamed = "${norm.substringBeforeLast('/')}/$newName"
            if (!renamed.equals(rootPath, ignoreCase = true) && isNamedPath(renamed)) {
                return renamed
            }
        }
        return path
    }

    private fun parseIsoTime(iso: String?): Long {
        if (iso.isNullOrBlank()) return System.currentTimeMillis()
        return runCatching {
            val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            sdf.parse(iso)?.time ?: System.currentTimeMillis()
        }.getOrElse {
            runCatching {
                val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                sdf.parse(iso)?.time ?: System.currentTimeMillis()
            }.getOrDefault(System.currentTimeMillis())
        }
    }
}
