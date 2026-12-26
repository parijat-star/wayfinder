// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.test.core.app.ApplicationProvider
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msdtyp.FileTime
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileAllInformation
import com.hierynomus.msfscc.fileinformation.FileBasicInformation
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation
import com.hierynomus.msfscc.fileinformation.FileStandardInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.SMB2FileId
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.common.SMBRuntimeException
import com.hierynomus.smbj.common.SmbPath as SmbjPath
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.connection.ConnectionContext
import com.hierynomus.smbj.connection.NegotiatedProtocol
import com.hierynomus.smbj.event.SMBEventBus
import com.hierynomus.smbj.server.ServerList
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskEntry
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File as SmbFile
import com.hierynomus.smbj.share.Share
import com.hierynomus.smbj.share.TestSmbFile
import com.hierynomus.smbj.share.TreeConnect
import com.rapid7.client.dcerpc.mssrvs.ServerService
import com.rapid7.client.dcerpc.mssrvs.dto.NetShareInfo1
import com.rapid7.client.dcerpc.transport.RPCTransport
import org.json.JSONObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Set as JavaSet

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CloudAndSmbCoverageTest {

    // ------------------------------------------------------------------ DriveRestFileSystem

    private data class RecordedCall(val method: String, val url: String, val auth: String?, val body: String)

    @Test
    fun driveRestFileSystemFullLifecycleAndErrorPaths() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val calls = mutableListOf<RecordedCall>()
        var nextStatus = 200
        var nextBody = "{}"

        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val buf = Buffer()
                req.body?.writeTo(buf)
                calls += RecordedCall(
                    method = req.method,
                    url = req.url.toString(),
                    auth = req.header("Authorization"),
                    body = buf.readUtf8(),
                )
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(nextStatus)
                    .message(if (nextStatus in 200..299) "OK" else "Error")
                    .body(nextBody.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val fs = DriveRestFileSystem(context, client)

        // Token management
        fs.setToken("Alice@Example.com", "tok-123")
        assertEquals("tok-123", fs.getToken("alice@example.com"))
        fs.disconnect("ALICE@EXAMPLE.COM")
        try {
            fs.getToken("alice@example.com")
            org.junit.Assert.fail("Expected IOException when no token cached and AccountManager has no token")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("Google Drive authorization required"))
            assertFalse("Error message must not leak raw email", e.message!!.contains("alice@example.com"))
        }

        val overrideFs = DriveRestFileSystem(context, client, tokenOverride = { "override-$it" })
        assertEquals("override-user@test.com", overrideFs.getToken("user@test.com"))

        // Path parsing & ID safety
        assertEquals("user@test.com" to "root", overrideFs.parsePath("gdrive://user@test.com/"))
        assertEquals("user@test.com" to "folder_1", overrideFs.parsePath("gdrive://user@test.com/folder_1"))
        assertFalse(DriveRestFileSystem.isSafeDriveId(".."))
        assertFalse(DriveRestFileSystem.isSafeDriveId("bad/id"))
        assertTrue(DriveRestFileSystem.isSafeDriveId("1AbC_dEf-9.0"))

        // list() with folders, files, invalid IDs, and both ISO timestamp formats
        nextStatus = 200
        nextBody = """
            {
              "files": [
                {"id": "file_b", "name": "notes.txt", "mimeType": "text/plain", "size": 42, "modifiedTime": "2026-01-15T10:20:30.500Z"},
                {"id": "dir_a", "name": "Projects", "mimeType": "application/vnd.google-apps.folder", "modifiedTime": "2026-01-15T10:20:30Z"},
                {"id": "../bad", "name": "evil", "mimeType": "text/plain"},
                {"id": "file_c", "name": "report.pdf", "mimeType": "application/pdf", "size": 100, "modifiedTime": ""}
              ]
            }
        """.trimIndent()

        val listed = overrideFs.list("gdrive://user@test.com/root")
        assertEquals(3, listed.size)
        // Sorted with directories first, then alphabetical
        assertEquals("Projects", listed[0].name)
        assertTrue(listed[0].isDir)
        assertEquals("notes.txt", listed[1].name)
        assertEquals(42L, listed[1].size)
        assertEquals("report.pdf", listed[2].name)

        // list() HTTP error
        nextStatus = 403
        nextBody = """{"error":"forbidden"}"""
        try {
            overrideFs.list("gdrive://user@test.com/root")
            org.junit.Assert.fail("Expected list HTTP 403 to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("HTTP 403"))
        }

        // stat() root, valid file, invalid ID, and HTTP 404
        val rootStat = overrideFs.stat("gdrive://user@test.com/root")
        assertNotNull(rootStat)
        assertEquals("My Drive", rootStat!!.name)
        assertTrue(rootStat.isDir)

        assertNull(overrideFs.stat("gdrive://user@test.com/.."))

        nextStatus = 200
        nextBody = """{"id":"file_b","name":"notes.txt","mimeType":"text/plain","size":128,"modifiedTime":"invalid-date"}"""
        val fileStat = overrideFs.stat("gdrive://user@test.com/file_b")
        assertNotNull(fileStat)
        assertEquals("notes.txt", fileStat!!.name)
        assertEquals(128L, fileStat.size)

        nextStatus = 404
        assertNull(overrideFs.stat("gdrive://user@test.com/file_b"))

        // openInput() success & error
        nextStatus = 200
        nextBody = "hello drive world"
        val downloaded = overrideFs.openInput("gdrive://user@test.com/file_b").use { it.readBytes().decodeToString() }
        assertEquals("hello drive world", downloaded)

        nextStatus = 500
        try {
            overrideFs.openInput("gdrive://user@test.com/file_b").close()
            org.junit.Assert.fail("Expected openInput HTTP 500 to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("HTTP 500"))
        }

        // openOutput() new file at root uses multipart upload with metadata + payload
        nextStatus = 200
        nextBody = """{"id":"uploaded_1"}"""
        overrideFs.openOutput("gdrive://user@test.com/new.txt").use { out ->
            out.write('A'.code)
            out.write("BCDEF".toByteArray(), 0, 5)
        }
        val rootUpload = calls.last()
        assertEquals("POST", rootUpload.method)
        assertEquals("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart", rootUpload.url)
        assertTrue(rootUpload.body.contains("\"name\":\"new.txt\""))
        assertTrue(rootUpload.body.contains("\"parents\":[\"root\"]"))
        assertTrue(rootUpload.body.contains("ABCDEF"))

        // openOutput() inside listed folder dir_a targets parent dir_a
        overrideFs.openOutput("gdrive://user@test.com/dir_a/child.txt").use { out ->
            out.write("folder-payload".toByteArray())
        }
        val folderUpload = calls.last()
        assertEquals("POST", folderUpload.method)
        assertEquals("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart", folderUpload.url)
        assertTrue(folderUpload.body.contains("\"name\":\"child.txt\""))
        assertTrue(folderUpload.body.contains("\"parents\":[\"dir_a\"]"))
        assertTrue(folderUpload.body.contains("folder-payload"))

        // mkdir() inside dir_a records createdPathToId so nested uploads resolve the new folder ID
        nextBody = """{"id":"sub_dir_1"}"""
        overrideFs.mkdir("gdrive://user@test.com/dir_a/SubFolder")
        val subMkdirJson = JSONObject(calls.last().body)
        assertEquals("SubFolder", subMkdirJson.getString("name"))
        assertEquals("application/vnd.google-apps.folder", subMkdirJson.getString("mimeType"))
        assertEquals("dir_a", subMkdirJson.getJSONArray("parents").getString(0))

        nextBody = """{"id":"nested_file_1"}"""
        overrideFs.openOutput("gdrive://user@test.com/dir_a/SubFolder/nested.txt").use { out ->
            out.write("nested-body".toByteArray())
        }
        val nestedUpload = calls.last()
        assertEquals("POST", nestedUpload.method)
        assertTrue(nestedUpload.body.contains("\"name\":\"nested.txt\""))
        assertTrue(nestedUpload.body.contains("\"parents\":[\"sub_dir_1\"]"))
        assertTrue(nestedUpload.body.contains("nested-body"))

        // Unknown multi-segment parent fails fast before issuing any HTTP request
        val callsBeforeUnknown = calls.size
        try {
            overrideFs.openOutput("gdrive://user@test.com/dir_a/UnknownSub/file.txt")
            org.junit.Assert.fail("Expected unknown parent folder to throw IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("Unknown Google Drive parent folder"))
        }
        assertEquals(callsBeforeUnknown, calls.size)

        // Overwriting an existing known Drive file ID sends PATCH media upload
        nextBody = """{"id":"file_b"}"""
        overrideFs.openOutput("gdrive://user@test.com/file_b").use { out ->
            out.write("overwritten-content".toByteArray())
        }
        val patchUpload = calls.last()
        assertEquals("PATCH", patchUpload.method)
        assertEquals("https://www.googleapis.com/upload/drive/v3/files/file_b?uploadType=media", patchUpload.url)
        assertEquals("overwritten-content", patchUpload.body)

        nextStatus = 502
        try {
            overrideFs.openOutput("gdrive://user@test.com/new.txt").use { it.write("x".toByteArray()) }
            org.junit.Assert.fail("Expected openOutput HTTP 502 to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("HTTP 502"))
        }

        // mkdir(), createFile() (root + folder-scoped), delete(), rename()
        nextStatus = 200
        nextBody = """{"id":"new_folder_id"}"""
        overrideFs.mkdir("gdrive://user@test.com/NewFolder")
        assertEquals("application/vnd.google-apps.folder", JSONObject(calls.last().body).getString("mimeType"))

        overrideFs.createFile("gdrive://user@test.com/NewFile.txt")
        val rootCreateJson = JSONObject(calls.last().body)
        assertEquals("NewFile.txt", rootCreateJson.getString("name"))
        assertEquals("root", rootCreateJson.getJSONArray("parents").getString(0))

        nextBody = """{"id":"created_folder_file_id"}"""
        overrideFs.createFile("gdrive://user@test.com/dir_a/FolderFile.txt")
        val folderCreateJson = JSONObject(calls.last().body)
        assertEquals("FolderFile.txt", folderCreateJson.getString("name"))
        assertEquals("dir_a", folderCreateJson.getJSONArray("parents").getString(0))

        // Deleting files created via openOutput() and createFile() resolves cached Drive IDs.
        overrideFs.delete("gdrive://user@test.com/dir_a/FolderFile.txt")
        assertEquals("DELETE", calls.last().method)
        assertEquals("https://www.googleapis.com/drive/v3/files/created_folder_file_id", calls.last().url)

        overrideFs.delete("gdrive://user@test.com/root/new.txt")
        assertEquals("DELETE", calls.last().method)
        assertEquals("https://www.googleapis.com/drive/v3/files/uploaded_1", calls.last().url)

        // Root delete and rename are refused without issuing any HTTP request.
        val callsBeforeRootGuard = calls.size
        for (rootPath in listOf("gdrive://user@test.com", "gdrive://user@test.com/", "gdrive://user@test.com/root")) {
            try {
                overrideFs.delete(rootPath)
                org.junit.Assert.fail("Expected delete($rootPath) to throw")
            } catch (e: IOException) {
                assertTrue(e.message!!.contains("Google Drive root"))
            }
            try {
                overrideFs.rename(rootPath, "renamed")
                org.junit.Assert.fail("Expected rename($rootPath) to throw")
            } catch (e: IOException) {
                assertTrue(e.message!!.contains("Google Drive root"))
            }
        }
        assertEquals(callsBeforeRootGuard, calls.size)

        val renamed = overrideFs.rename("gdrive://user@test.com/file_b", "renamed.txt")
        assertEquals("gdrive://user@test.com/file_b", renamed)
        assertEquals("PATCH", calls.last().method)

        overrideFs.delete("gdrive://user@test.com/file_b")
        assertEquals("DELETE", calls.last().method)
        assertEquals("https://www.googleapis.com/drive/v3/files/file_b", calls.last().url)

        // Deleting a mkdir-created multi-segment folder resolves createdPathToId and evicts both maps.
        overrideFs.delete("gdrive://user@test.com/dir_a/SubFolder")
        assertEquals("DELETE", calls.last().method)
        assertEquals("https://www.googleapis.com/drive/v3/files/sub_dir_1", calls.last().url)
        try {
            overrideFs.openOutput("gdrive://user@test.com/dir_a/SubFolder/after_delete.txt").use {
                it.write("x".toByteArray())
            }
            org.junit.Assert.fail("Expected deleted folder path to be evicted from createdPathToId")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("Unknown Google Drive parent folder"))
        }

        // disconnect() evicts cached idToParent and createdPathToId entries for the account.
        nextStatus = 200
        nextBody = """{"id":"temp_sub_id"}"""
        overrideFs.mkdir("gdrive://user@test.com/dir_a/TempSub")
        overrideFs.disconnect("USER@TEST.COM")
        try {
            overrideFs.openOutput("gdrive://user@test.com/dir_a/TempSub/f.txt").use { it.write("x".toByteArray()) }
            org.junit.Assert.fail("Expected disconnect() to evict createdPathToId entries")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("Unknown Google Drive parent folder"))
        }

        // FileOperations replacing an existing gdrive:// file streams via PATCH media upload without deleting first.
        nextStatus = 200
        nextBody = """{"files":[{"id":"existing_doc","name":"existing_doc","mimeType":"text/plain","size":3,"modifiedTime":"2026-01-15T10:20:30Z"}]}"""
        overrideFs.list("gdrive://user@test.com/root")
        val localDir = java.nio.file.Files.createTempDirectory("wf-gdrive-replace").toFile()
        try {
            val localSrc = java.io.File(localDir, "existing_doc").apply { writeText("new-drive-body") }
            val repo = FileRepository(LocalFileSystem(), LocalFileSystem(), null, byScheme = mapOf("gdrive" to overrideFs))
            val ops = FileOperations(repo, stagingRoot = localDir)
            val callsBeforeReplace = calls.size
            nextBody = """{"id":"existing_doc","name":"existing_doc","mimeType":"text/plain","size":3,"modifiedTime":"2026-01-15T10:20:30Z"}"""
            kotlinx.coroutines.runBlocking {
                ops.transfer(listOf(localSrc.path), "gdrive://user@test.com", move = false, conflict = Conflict.Replace) {}
            }
            val replaceCalls = calls.drop(callsBeforeReplace)
            assertFalse("Replacing existing gdrive:// file must not DELETE before PATCH", replaceCalls.any { it.method == "DELETE" })
            val patchCall = replaceCalls.last { it.method == "PATCH" }
            assertEquals("https://www.googleapis.com/upload/drive/v3/files/existing_doc?uploadType=media", patchCall.url)
            assertEquals("new-drive-body", patchCall.body)
        } finally {
            localDir.deleteRecursively()
        }
    }

    @Test
    fun driveRestResolvesListedNamedPathsForConflictReplaceRenameDeleteAndDisconnect() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val calls = mutableListOf<RecordedCall>()
        var nextStatus = 200
        var nextBody = "{}"

        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val buf = Buffer()
                req.body?.writeTo(buf)
                calls += RecordedCall(
                    method = req.method,
                    url = req.url.toString(),
                    auth = req.header("Authorization"),
                    body = buf.readUtf8(),
                )
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(nextStatus)
                    .message(if (nextStatus in 200..299) "OK" else "Error")
                    .body(nextBody.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val fs = DriveRestFileSystem(context, client, tokenOverride = { "tok-$it" })

        // Listing root and a subfolder caches named paths so stat/exists/openOutput resolve Drive IDs.
        nextBody = """
            {
              "files": [
                {"id": "file_b", "name": "notes.txt", "mimeType": "text/plain", "size": 5, "modifiedTime": "2026-01-15T10:20:30Z"},
                {"id": "dir_a", "name": "Projects", "mimeType": "application/vnd.google-apps.folder", "modifiedTime": "2026-01-15T10:20:30Z"}
              ]
            }
        """.trimIndent()
        assertEquals(2, fs.list("gdrive://user@test.com/root").size)

        nextBody = """
            {
              "files": [
                {"id": "file_c", "name": "report.pdf", "mimeType": "application/pdf", "size": 99, "modifiedTime": "2026-01-15T10:20:30Z"}
              ]
            }
        """.trimIndent()
        assertEquals(1, fs.list("gdrive://user@test.com/dir_a").size)

        // stat() and exists() resolve named paths under /root and /dir_a.
        nextBody = """{"id":"file_b","name":"notes.txt","mimeType":"text/plain","size":5,"modifiedTime":"2026-01-15T10:20:30Z"}"""
        val rootNamedStat = fs.stat("gdrive://user@test.com/root/notes.txt")
        assertNotNull(rootNamedStat)
        assertEquals("notes.txt", rootNamedStat!!.name)
        assertTrue(calls.last().url.contains("/files/file_b"))

        nextBody = """{"id":"file_c","name":"report.pdf","mimeType":"application/pdf","size":99,"modifiedTime":"2026-01-15T10:20:30Z"}"""
        val subNamedStat = fs.stat("gdrive://user@test.com/dir_a/report.pdf")
        assertNotNull(subNamedStat)
        assertEquals("report.pdf", subNamedStat!!.name)
        assertTrue(calls.last().url.contains("/files/file_c"))

        // FileOperations.transfer(..., Conflict.Replace) into gdrive://user@test.com/root detects conflict
        // on notes.txt and replaces in-place via PATCH without DELETE or duplicate POST.
        val localDir = java.nio.file.Files.createTempDirectory("wf-gdrive-named-replace").toFile()
        try {
            val localNotes = java.io.File(localDir, "notes.txt").apply { writeText("updated-notes-body") }
            val repo = FileRepository(LocalFileSystem(), LocalFileSystem(), null, byScheme = mapOf("gdrive" to fs))
            val ops = FileOperations(repo, stagingRoot = localDir)
            val callsBefore = calls.size
            nextBody = """{"id":"file_b","name":"notes.txt","mimeType":"text/plain","size":5,"modifiedTime":"2026-01-15T10:20:30Z"}"""
            kotlinx.coroutines.runBlocking {
                ops.transfer(listOf(localNotes.path), "gdrive://user@test.com/root", move = false, conflict = Conflict.Replace) {}
            }
            val replaceCalls = calls.drop(callsBefore)
            assertFalse("Conflict.Replace must not DELETE", replaceCalls.any { it.method == "DELETE" })
            assertFalse("Conflict.Replace must not POST duplicate", replaceCalls.any { it.method == "POST" })
            val patchCall = replaceCalls.single { it.method == "PATCH" }
            assertEquals("https://www.googleapis.com/upload/drive/v3/files/file_b?uploadType=media", patchCall.url)
            assertEquals("updated-notes-body", patchCall.body)
        } finally {
            localDir.deleteRecursively()
        }

        // rename() on a named path re-keys createdPathToId and returns the updated named path.
        nextBody = """{"id":"file_b","name":"renamed.txt"}"""
        val renamedNamed = fs.rename("gdrive://user@test.com/root/notes.txt", "renamed.txt")
        assertEquals("gdrive://user@test.com/root/renamed.txt", renamedNamed)
        assertNull("Old named path must be evicted after rename", fs.stat("gdrive://user@test.com/root/notes.txt"))
        nextBody = """{"id":"file_b","name":"renamed.txt","mimeType":"text/plain","size":18,"modifiedTime":"2026-01-15T10:20:30Z"}"""
        assertNotNull(fs.stat("gdrive://user@test.com/root/renamed.txt"))
        assertTrue(calls.last().url.contains("/files/file_b"))

        // Folder rename re-keys descendants, and folder delete evicts descendants too.
        nextBody = """{"id":"folder_x"}"""
        fs.mkdir("gdrive://user@test.com/dir_a/Alpha")
        nextBody = """{"id":"child_x"}"""
        fs.createFile("gdrive://user@test.com/dir_a/Alpha/doc.txt")
        nextBody = """{"id":"folder_x","name":"Beta"}"""
        assertEquals("gdrive://user@test.com/dir_a/Beta", fs.rename("gdrive://user@test.com/dir_a/Alpha", "Beta"))
        assertNull(fs.stat("gdrive://user@test.com/dir_a/Alpha/doc.txt"))
        nextBody = """{"id":"child_x","name":"doc.txt","mimeType":"text/plain","size":0,"modifiedTime":"2026-01-15T10:20:30Z"}"""
        assertNotNull(fs.stat("gdrive://user@test.com/dir_a/Beta/doc.txt"))
        assertTrue(calls.last().url.contains("/files/child_x"))

        nextBody = "{}"
        fs.delete("gdrive://user@test.com/dir_a/Beta")
        assertNull("Deleted folder descendant must be evicted", fs.stat("gdrive://user@test.com/dir_a/Beta/doc.txt"))

        // disconnect() strips gdrive:// scheme and trailing path before evicting caches and token.
        val tokenFs = DriveRestFileSystem(context, client)
        tokenFs.setToken("user@test.com", "tok-live")
        nextBody = """{"id":"dir_z"}"""
        tokenFs.mkdir("gdrive://user@test.com/dir_a/Zed")
        tokenFs.disconnect("gdrive://USER@TEST.COM/root")
        assertNull(tokenFs.stat("gdrive://user@test.com/dir_a/Zed"))
        try {
            tokenFs.getToken("user@test.com")
            org.junit.Assert.fail("Expected disconnect(gdrive://USER@TEST.COM/root) to evict cached token")
        } catch (_: IOException) {}
    }

    @Test
    fun driveRestPreventsIdShadowingIsolatesAccountsHandlesRootRenameAndTransitiveDelete() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val calls = mutableListOf<RecordedCall>()
        var nextBody = "{}"
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val buf = Buffer()
                req.body?.writeTo(buf)
                calls += RecordedCall(req.method, req.url.toString(), req.header("Authorization"), buf.readUtf8())
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(nextBody.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()
        val fs = DriveRestFileSystem(context, client, tokenOverride = { "tok-$it" })

        // (a) A root-level item whose name equals another item's fileId must never shadow gdrive://<email>/<otherId>.
        nextBody = """
            {
              "files": [
                {"id": "other_id", "name": "victim.txt", "mimeType": "text/plain", "size": 6, "modifiedTime": "2026-01-15T10:20:30Z"},
                {"id": "shadow_id", "name": "other_id", "mimeType": "text/plain", "size": 6, "modifiedTime": "2026-01-15T10:20:30Z"}
              ]
            }
        """.trimIndent()
        assertEquals(2, fs.list("gdrive://user@test.com/root").size)

        nextBody = """{"id":"other_id","name":"victim.txt","mimeType":"text/plain","size":6,"modifiedTime":"2026-01-15T10:20:30Z"}"""
        fs.stat("gdrive://user@test.com/other_id")
        assertTrue("ID path must target other_id, got ${calls.last().url}", calls.last().url.contains("/files/other_id?"))
        nextBody = """{"id":"shadow_id","name":"other_id","mimeType":"text/plain","size":6,"modifiedTime":"2026-01-15T10:20:30Z"}"""
        fs.stat("gdrive://user@test.com/root/other_id")
        assertTrue("Named path under /root must target shadow_id, got ${calls.last().url}", calls.last().url.contains("/files/shadow_id?"))

        // (b) Account-scoped delete/rename: mutating a shared fileId in account A must not touch account B's cache.
        nextBody = """{"files":[{"id":"shared_1","name":"SharedDoc","mimeType":"text/plain","size":4,"modifiedTime":"2026-01-15T10:20:30Z"}]}"""
        fs.list("gdrive://alice@test.com/root")
        fs.list("gdrive://bob@test.com/root")
        nextBody = """{"id":"shared_1","name":"AliceRenamed"}"""
        assertEquals("gdrive://alice@test.com/root/AliceRenamed", fs.rename("gdrive://alice@test.com/root/SharedDoc", "AliceRenamed"))
        nextBody = """{"id":"shared_1","name":"SharedDoc","mimeType":"text/plain","size":4,"modifiedTime":"2026-01-15T10:20:30Z"}"""
        assertNotNull("Bob's cached named path must survive Alice's rename", fs.stat("gdrive://bob@test.com/root/SharedDoc"))
        assertTrue(calls.last().url.contains("/files/shared_1"))

        nextBody = "{}"
        fs.delete("gdrive://alice@test.com/root/AliceRenamed")
        nextBody = """{"id":"shared_1","name":"SharedDoc","mimeType":"text/plain","size":4,"modifiedTime":"2026-01-15T10:20:30Z"}"""
        assertNotNull("Bob's cached named path must survive Alice's delete", fs.stat("gdrive://bob@test.com/root/SharedDoc"))
        assertTrue(calls.last().url.contains("/files/shared_1"))

        // (c) Renaming root-level folder gdrive://user@test.com/root/foo -> "root" safely produces .../root/root without poisoning .../root.
        nextBody = """{"id":"folder_foo"}"""
        fs.mkdir("gdrive://user@test.com/root/foo")
        nextBody = """{"id":"child_bar"}"""
        fs.createFile("gdrive://user@test.com/root/foo/bar")
        nextBody = """{"id":"folder_foo","name":"root"}"""
        assertEquals("gdrive://user@test.com/root/root", fs.rename("gdrive://user@test.com/root/foo", "root"))
        val myDriveRoot = fs.stat("gdrive://user@test.com/root")
        assertNotNull(myDriveRoot)
        assertEquals("My Drive", myDriveRoot!!.name)
        assertNull("Old sibling path .../root/bar must not be poisoned", fs.stat("gdrive://user@test.com/root/bar"))
        nextBody = """{"id":"child_bar","name":"bar","mimeType":"text/plain","size":0,"modifiedTime":"2026-01-15T10:20:30Z"}"""
        assertNotNull(fs.stat("gdrive://user@test.com/root/root/bar"))
        assertTrue(calls.last().url.contains("/files/child_bar"))

        // (d) Deleting a folder transitively evicts nested ID-path descendants (gdrive://<email>/<idSub>/leaf.txt).
        nextBody = """{"files":[{"id":"id_top","name":"Top","mimeType":"application/vnd.google-apps.folder","modifiedTime":"2026-01-15T10:20:30Z"}]}"""
        fs.list("gdrive://user@test.com/root")
        nextBody = """{"files":[{"id":"id_sub","name":"Sub","mimeType":"application/vnd.google-apps.folder","modifiedTime":"2026-01-15T10:20:30Z"}]}"""
        fs.list("gdrive://user@test.com/id_top")
        nextBody = """{"files":[{"id":"id_leaf","name":"leaf.txt","mimeType":"text/plain","size":5,"modifiedTime":"2026-01-15T10:20:30Z"}]}"""
        fs.list("gdrive://user@test.com/id_sub")

        nextBody = """{"id":"id_leaf","name":"leaf.txt","mimeType":"text/plain","size":5,"modifiedTime":"2026-01-15T10:20:30Z"}"""
        assertNotNull(fs.stat("gdrive://user@test.com/id_sub/leaf.txt"))
        assertTrue(calls.last().url.contains("/files/id_leaf"))

        nextBody = "{}"
        fs.delete("gdrive://user@test.com/root/Top")
        assertNull("Transitive ID-path descendant must be evicted when parent folder is deleted", fs.stat("gdrive://user@test.com/id_sub/leaf.txt"))
    }

    // ------------------------------------------------------------------ SmbFileSystem

    private class FakeSmbContext {
        var connected = true
        var connectCalls = 0
        var failNextListWithIo = false
        var failNextListWithSmbRuntime = false
        var failAuthWithSmbApi = false
        var forceClosedConnections = 0
        var sessionAnonymous = false
        var sessionGuest = false
        var sessionSigningRequired = true
        var sessionEncryptData = true
        var sessionHasEncryptionKey = true
        var sessionHasDecryptionKey = true
        var sessionHasSigningKey = true
        var lastSession: Session? = null
        var closedSessions = 0
        var rmdirCalled = false
        val files = mutableMapOf(
            "docs\\readme.txt" to "hello smb".toByteArray(),
        )
        val dirs = mutableSetOf("docs", "empty_dir")
        val links = mutableSetOf<String>()
        val customListings = mutableMapOf<String, List<String>>()
        val openOptionsByPath = mutableMapOf<String, MutableList<Set<SMB2CreateOptions>>>()
        var sharesList: List<NetShareInfo1> = listOf(
            NetShareInfo1("Public", 0, "Public Share"),
            NetShareInfo1("IPC$", 3, "IPC"),
            NetShareInfo1("Admin$", 0, "Hidden Admin"),
            NetShareInfo1("..", 0, "Unsafe"),
        )
        var shareListError: Exception? = null

        val config: SmbConfig = SmbConfig.createDefaultConfig()
        val bus = SMBEventBus()

        val client = object : SMBClient(config, bus) {
            override fun connect(hostname: String): Connection = connect(hostname, SMBClient.DEFAULT_PORT)
            override fun connect(hostname: String, port: Int): Connection {
                connectCalls++
                if (hostname == "unreachable.local") throw IOException("Host down")
                return createConnection()
            }
        }

        fun createConnection(): Connection = object : Connection(config, client, bus, ServerList()) {
            private var open = true
            override fun isConnected(): Boolean = connected && open
            override fun close() {
                open = false
            }
            override fun close(force: Boolean) {
                open = false
                if (force) forceClosedConnections++
            }
            override fun authenticate(authContext: AuthenticationContext?): Session {
                if (failAuthWithSmbApi) {
                    throw SMBApiException(NtStatus.STATUS_LOGON_FAILURE.value, SMB2MessageCommandCode.SMB2_SESSION_SETUP, "Logon failed", null)
                }
                return createSession(this, authContext)
            }
        }

        fun createSession(conn: Connection, authContext: AuthenticationContext?): Session {
            val session = object : Session(conn, config, authContext ?: AuthenticationContext.guest(), bus, null, null, null) {
                override fun isAnonymous(): Boolean = sessionAnonymous
                override fun isGuest(): Boolean = sessionGuest
                override fun isSigningRequired(): Boolean = sessionContext.isSigningRequired
                override fun shouldEncryptData(): Boolean = sessionEncryptData
                override fun connectShare(shareName: String): Share {
                    if (shareName == "denied") {
                        throw SMBApiException(NtStatus.STATUS_ACCESS_DENIED.value, SMB2MessageCommandCode.SMB2_TREE_CONNECT, "Denied", null)
                    }
                    return createDiskShare(this, shareName)
                }
                override fun close() {
                    closedSessions++
                }
            }
            val key = javax.crypto.spec.SecretKeySpec(ByteArray(16) { 1 }, "AES")
            session.sessionContext.apply {
                isEncryptData = sessionEncryptData
                isSigningRequired = sessionSigningRequired
                if (sessionHasEncryptionKey) encryptionKey = key
                if (sessionHasDecryptionKey) decryptionKey = key
                if (sessionHasSigningKey) signingKey = key
            }
            lastSession = session
            return session
        }

        fun createDiskShare(session: Session, shareName: String): DiskShare {
            val ctxCtor = ConnectionContext::class.java.declaredConstructors.first().apply { isAccessible = true }
            val connCtx = ctxCtor.newInstance(java.util.UUID.randomUUID(), "nas.local", 445, config) as ConnectionContext
            val negField = ConnectionContext::class.java.getDeclaredField("negotiatedProtocol").apply { isAccessible = true }
            negField.set(connCtx, NegotiatedProtocol(SMB2Dialect.SMB_3_1_1, 65536, 65536, 65536, true))

            val smbPath = SmbjPath("nas.local", shareName)
            val treeConnect = TreeConnect(1L, smbPath, session, emptySet(), config, connCtx, bus, emptySet(), emptySet())

            return object : DiskShare(smbPath, treeConnect, null) {
                override fun isConnected(): Boolean = connected
                override fun close() {}

                override fun list(path: String): List<FileIdBothDirectoryInformation> {
                    if (failNextListWithIo) {
                        failNextListWithIo = false
                        throw IOException("Broken pipe")
                    }
                    if (failNextListWithSmbRuntime) {
                        failNextListWithSmbRuntime = false
                        throw SMBRuntimeException(TransportException("Broken pipe"))
                    }
                    val ctor = FileIdBothDirectoryInformation::class.java.declaredConstructors.first().apply { isAccessible = true }
                    val now = FileTime.ofEpochMillis(1700000000000L)
                    customListings[path]?.let { names ->
                        return names.mapIndexed { idx, name ->
                            ctor.newInstance(
                                0L, 0L, name, now, now, now, now, 0L, 0L,
                                FileAttributes.FILE_ATTRIBUTE_NORMAL.value, 0L, name, idx.toLong() + 1L,
                            ) as FileIdBothDirectoryInformation
                        }
                    }
                    if (path.isEmpty()) {
                        return listOf(
                            ctor.newInstance(
                                0L, 0L, "docs", now, now, now, now, 0L, 0L,
                                FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value, 0L, "docs", 1L,
                            ) as FileIdBothDirectoryInformation,
                            ctor.newInstance(
                                0L, 0L, ".hidden.txt", now, now, now, now, 9L, 9L,
                                FileAttributes.FILE_ATTRIBUTE_HIDDEN.value, 0L, "hidden", 2L,
                            ) as FileIdBothDirectoryInformation,
                            ctor.newInstance(
                                0L, 0L, "../escape", now, now, now, now, 1L, 1L,
                                0L, 0L, "esc", 3L,
                            ) as FileIdBothDirectoryInformation,
                        )
                    }
                    val prefix = "$path\\"
                    val childNames = LinkedHashSet<String>()
                    (dirs + links + files.keys).forEach { entry ->
                        if (entry.startsWith(prefix)) {
                            val tail = entry.removePrefix(prefix)
                            if (tail.isNotEmpty() && !tail.contains('\\')) {
                                childNames += tail
                            }
                        }
                    }
                    return childNames.mapIndexed { idx, name ->
                        val full = "$prefix$name"
                        val attrs = when {
                            full in links && full in dirs ->
                                FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value or FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value
                            full in links -> FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value
                            full in dirs -> FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value
                            else -> FileAttributes.FILE_ATTRIBUTE_NORMAL.value
                        }
                        val size = files[full]?.size?.toLong() ?: 0L
                        ctor.newInstance(
                            0L, 0L, name, now, now, now, now, size, size,
                            attrs, 0L, name, idx.toLong() + 10L,
                        ) as FileIdBothDirectoryInformation
                    }
                }

                override fun fileExists(path: String): Boolean = files.containsKey(path)
                override fun folderExists(path: String): Boolean = dirs.contains(path)

                override fun getFileInformation(path: String): FileAllInformation {
                    val now = FileTime.ofEpochMillis(1700000000000L)
                    val isDir = dirs.contains(path)
                    val isLink = links.contains(path)
                    var attrs = if (isDir) FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value else FileAttributes.FILE_ATTRIBUTE_NORMAL.value
                    if (isLink) attrs = attrs or FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value
                    val basic = FileBasicInformation(now, now, now, now, attrs)
                    val stdCtor = FileStandardInformation::class.java.declaredConstructors.first().apply { isAccessible = true }
                    val size = files[path]?.size?.toLong() ?: 0L
                    val std = stdCtor.newInstance(size, size, 1L, false, isDir) as FileStandardInformation
                    val allCtor = FileAllInformation::class.java.declaredConstructors.first().apply { isAccessible = true }
                    return allCtor.newInstance(basic, std, null, null, null, null, null, null, path) as FileAllInformation
                }

                override fun mkdir(path: String) {
                    dirs.add(path)
                }

                override fun rmdir(path: String, recursive: Boolean) {
                    rmdirCalled = true
                    dirs.remove(path)
                }

                override fun rm(path: String) {
                    files.remove(path)
                }

                override fun open(
                    path: String,
                    accessMask: MutableSet<AccessMask>?,
                    attributes: MutableSet<FileAttributes>?,
                    shareAccess: MutableSet<SMB2ShareAccess>?,
                    createDisposition: SMB2CreateDisposition?,
                    createOptions: MutableSet<SMB2CreateOptions>?,
                ): DiskEntry {
                    openOptionsByPath.getOrPut(path) { mutableListOf() } += createOptions?.toSet().orEmpty()
                    val shareRef = this
                    return object : TestSmbFile(SMB2FileId(byteArrayOf(1), byteArrayOf(1)), this, SmbjPath(smbPath, path)) {
                        override fun getFileInformation(): FileAllInformation = shareRef.getFileInformation(path)
                        override fun deleteOnClose() {
                            if (links.remove(path)) {
                                dirs.remove(path)
                                files.remove(path)
                            } else {
                                dirs.remove(path)
                                files.remove(path)
                            }
                        }
                        override fun rename(newName: String) {
                            if (dirs.remove(path)) dirs.add(newName)
                            files.remove(path)?.let { files[newName] = it }
                        }
                        override fun close() {}
                    }
                }

                override fun openFile(
                    path: String,
                    accessMask: MutableSet<AccessMask>?,
                    attributes: MutableSet<FileAttributes>?,
                    shareAccess: MutableSet<SMB2ShareAccess>?,
                    createDisposition: SMB2CreateDisposition?,
                    createOptions: MutableSet<SMB2CreateOptions>?,
                ): SmbFile {
                    if (createDisposition == SMB2CreateDisposition.FILE_CREATE) {
                        files[path] = ByteArray(0)
                    }
                    return object : TestSmbFile(SMB2FileId(byteArrayOf(1), byteArrayOf(1)), this, SmbjPath(smbPath, path)) {
                        override fun getInputStream(): InputStream = ByteArrayInputStream(files[path] ?: ByteArray(0))
                        override fun getOutputStream(): OutputStream = object : ByteArrayOutputStream() {
                            override fun close() {
                                super.close()
                                files[path] = toByteArray()
                            }
                        }
                        override fun close() {}
                    }
                }
            }
        }
    }

    @Test
    fun smbFileSystemOperationsReconnectAndErrorHandling() {
        val fake = FakeSmbContext()
        var creds: SmbCred? = SmbCred("alice", "secret", "WORKGROUP")
        val dummyTransport = object : RPCTransport() {
            override fun transact(writeBuffer: ByteArray?, readBuffer: ByteArray?): Int = 0
            override fun write(writeBuffer: ByteArray?) {}
            override fun read(readBuffer: ByteArray?): Int = 0
        }
        val fs = SmbFileSystem(
            creds = CredentialProvider { creds },
            client = fake.client,
            serverServiceFactory = {
                fake.shareListError?.let { throw it }
                object : ServerService(dummyTransport) {
                    override fun getShares1(): List<NetShareInfo1> = fake.sharesList
                }
            },
        )

        // listShares filters out IPC$, Admin$, and unsafe '..'
        val shares = fs.list("smb://nas.local")
        assertEquals(1, shares.size)
        assertEquals("Public", shares[0].name)
        assertTrue(shares[0].isShare)

        // listShares error handling
        fake.shareListError = SMBApiException(NtStatus.STATUS_ACCESS_DENIED.value, SMB2MessageCommandCode.SMB2_IOCTL, "Denied", null)
        try {
            fs.list("smb://nas.local")
            org.junit.Assert.fail("Expected SMBApiException in listShares to wrap into IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("Couldn't list shares"))
        }
        fake.shareListError = null

        // list directory with automatic reconnect on transient IOException and SMBRuntimeException(TransportException)
        fake.failNextListWithIo = true
        val entries = fs.list("smb://nas.local/Public")
        assertEquals(2, entries.size)
        assertEquals("docs", entries[0].name)
        assertTrue(entries[0].isDir)
        assertEquals(".hidden.txt", entries[1].name)
        assertTrue(entries[1].isHidden)

        val closedBeforeRuntimeRetry = fake.forceClosedConnections
        fake.failNextListWithSmbRuntime = true
        val entriesAfterRuntimeDrop = fs.list("smb://nas.local/Public")
        assertEquals(2, entriesAfterRuntimeDrop.size)
        assertEquals(closedBeforeRuntimeRetry + 1, fake.forceClosedConnections)

        // stat server root, share root, existing folder, existing file, missing file
        assertTrue(fs.stat("smb://nas.local")!!.isServer)
        assertTrue(fs.stat("smb://nas.local/Public")!!.isShare)
        assertTrue(fs.stat("smb://nas.local/Public/docs")!!.isDir)
        val fileStat = fs.stat("smb://nas.local/Public/docs/readme.txt")
        assertNotNull(fileStat)
        assertEquals(9L, fileStat!!.size)
        assertNull(fs.stat("smb://nas.local/Public/missing.txt"))

        // mkdir, createFile, openOutput, openInput, rename, delete
        fs.mkdir("smb://nas.local/Public/new_dir")
        assertTrue(fake.dirs.contains("new_dir"))

        fs.createFile("smb://nas.local/Public/docs/created.txt")
        assertTrue(fake.files.containsKey("docs\\created.txt"))

        fs.openOutput("smb://nas.local/Public/docs/created.txt").use {
            it.write("updated payload".toByteArray())
        }
        val readBack = fs.openInput("smb://nas.local/Public/docs/created.txt").use { it.readBytes().decodeToString() }
        assertEquals("updated payload", readBack)

        val renamedPath = fs.rename("smb://nas.local/Public/docs/created.txt", "moved.txt")
        assertEquals("smb://nas.local/Public/docs/moved.txt", renamedPath)
        assertTrue(fake.files.containsKey("docs\\moved.txt"))

        // move across different shares returns false
        assertFalse(fs.move("smb://nas.local/Public/docs/moved.txt", "smb://nas.local/Other/moved.txt"))

        fs.delete("smb://nas.local/Public/docs/moved.txt")
        assertFalse(fake.files.containsKey("docs\\moved.txt"))
        fs.delete("smb://nas.local/Public/new_dir")
        assertFalse(fake.dirs.contains("new_dir"))

        // Auth failure throws SmbAuthException
        fs.disconnect("nas.local")
        fake.failAuthWithSmbApi = true
        try {
            fs.list("smb://nas.local/Public")
            org.junit.Assert.fail("Expected SmbAuthException")
        } catch (e: SmbAuthException) {
            assertEquals("nas.local", e.host)
        }
    }

    @Test
    fun smbSessionValidationRejectsAnonymousGuestUnsignedAndUnencryptedSessions() {
        val creds = SmbCred("alice", "secret", "WORKGROUP")

        // Missing or blank credentials throw SmbAuthException before attempting any network connect.
        for (badCred in listOf(null, SmbCred("", "", ""), SmbCred("   ", "pw", ""))) {
            val fake = FakeSmbContext()
            val fs = SmbFileSystem(creds = CredentialProvider { badCred }, client = fake.client)
            try {
                fs.list("smb://nas.local/Public")
                org.junit.Assert.fail("Expected SmbAuthException for missing/blank SMB credentials")
            } catch (e: SmbAuthException) {
                assertEquals("nas.local", e.host)
            }
            assertEquals("Must not connect when SMB credentials are missing or blank", 0, fake.connectCalls)
        }

        fun assertRejected(configure: FakeSmbContext.() -> Unit, expectedMsgFragment: String) {
            val fake = FakeSmbContext().apply(configure)
            val fs = SmbFileSystem(creds = CredentialProvider { creds }, client = fake.client)
            try {
                fs.list("smb://nas.local/Public")
                org.junit.Assert.fail("Expected IOException for insecure SMB session")
            } catch (e: IOException) {
                assertTrue("Unexpected message: ${e.message}", e.message!!.contains(expectedMsgFragment))
            }
            assertEquals("Policy/encryption rejection must not trigger reconnect retry", 1, fake.connectCalls)
            assertTrue("Rejected session must be closed", fake.closedSessions > 0)
        }

        assertRejected({ sessionAnonymous = true }, "Refusing unauthenticated SMB session")
        assertRejected({ sessionGuest = true }, "Refusing unauthenticated SMB session")
        assertRejected({
            sessionSigningRequired = false
            sessionEncryptData = false
        }, "SMB 3 encryption")
        assertRejected({
            sessionSigningRequired = true
            sessionEncryptData = false
        }, "SMB 3 encryption")
        assertRejected({ sessionHasEncryptionKey = false }, "SMB 3 encryption")
        assertRejected({ sessionHasDecryptionKey = false }, "SMB 3 encryption")
        assertRejected({ sessionHasSigningKey = false }, "SMB 3 encryption")

        // Valid encrypted SMB3 session re-enables signingRequired even if smbj cleared it.
        val validFake = FakeSmbContext().apply {
            sessionEncryptData = true
            sessionSigningRequired = false
        }
        val validFs = SmbFileSystem(creds = CredentialProvider { creds }, client = validFake.client)
        assertEquals(2, validFs.list("smb://nas.local/Public").size)
        assertTrue(
            "Encrypted SMB3 session must re-enable sessionContext.isSigningRequired",
            validFake.lastSession!!.sessionContext.isSigningRequired,
        )

        // Deleting an SMB share root is rejected before opening the share or retrying reconnect.
        val connectCallsBeforeRootDelete = validFake.connectCalls
        try {
            validFs.delete("smb://nas.local/Public")
            org.junit.Assert.fail("Expected IOException when deleting SMB share root")
        } catch (e: IOException) {
            assertEquals("Cannot delete SMB share root", e.message)
        }
        assertEquals(connectCallsBeforeRootDelete, validFake.connectCalls)

        // Canonical credKey session/share caching: smb://NAS.LOCAL:445/Public reuses smb://nas.local/Public
        // and disconnect("nas.local") drops and closes the session/share created via smb://NAS.LOCAL:445/Public.
        val connectsBeforeAlias = validFake.connectCalls
        assertEquals(2, validFs.list("smb://NAS.LOCAL:445/Public").size)
        assertEquals("Alias host casing and default port :445 must reuse cached SMB session", connectsBeforeAlias, validFake.connectCalls)
        val closedBeforeDisconnect = validFake.closedSessions
        validFs.disconnect("nas.local")
        assertEquals("disconnect(nas.local) must drop session cached under canonical credKey", closedBeforeDisconnect + 1, validFake.closedSessions)
        assertEquals(2, validFs.list("smb://NAS.LOCAL:445/Public").size)
        assertEquals("Subsequent access after disconnect must establish a fresh connection", connectsBeforeAlias + 1, validFake.connectCalls)

        // Default SmbFileSystem disables SMBv1 multi-protocol negotiate so SMB3 is negotiated directly.
        val defaultFs = SmbFileSystem(creds = CredentialProvider { creds })
        val clientField = SmbFileSystem::class.java.getDeclaredField("client").apply { isAccessible = true }
        val defaultClient = clientField.get(defaultFs) as SMBClient
        val configField = SMBClient::class.java.getDeclaredField("config").apply { isAccessible = true }
        val defaultConfig = configField.get(defaultClient) as SmbConfig
        assertFalse(
            "Default SmbFileSystem must disable SMBv1 multiProtocolNegotiate",
            defaultConfig.isUseMultiProtocolNegotiate,
        )
    }

    @Test
    fun smbLegacyOptInAllowsGuestAndUnsignedSmb2PerServerOnly() {
        val secureFake = FakeSmbContext().apply {
            sessionGuest = true
            sessionSigningRequired = false
            sessionEncryptData = false
        }
        val legacyFake = FakeSmbContext().apply {
            sessionGuest = true
            sessionSigningRequired = false
            sessionEncryptData = false
        }
        val fs = SmbFileSystem(
            creds = CredentialProvider { key ->
                if (key == "legacy-nas.local") SmbCred("", "", "") else SmbCred("alice", "secret")
            },
            client = secureFake.client,
            allowLegacyCheck = { key -> key == "legacy-nas.local" },
            legacyClient = legacyFake.client,
        )

        // Opted-in legacy server connects through legacyClient with guest + unencrypted SMB2.
        assertEquals(2, fs.list("smb://legacy-nas.local/Public").size)
        assertEquals(1, legacyFake.connectCalls)
        assertEquals(0, secureFake.connectCalls)

        // Non-opted-in server still uses secureClient and rejects guest/unencrypted sessions.
        try {
            fs.list("smb://strict-nas.local/Public")
            org.junit.Assert.fail("Expected strict server to reject guest/unencrypted session")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("Refusing unauthenticated SMB session"))
        }
        assertEquals(1, secureFake.connectCalls)

        // Legacy config still disables SMBv1 multi-protocol negotiate.
        val legacyCfg = SmbFileSystem.legacyConfig()
        assertFalse(legacyCfg.isUseMultiProtocolNegotiate)
        assertFalse(legacyCfg.isSigningRequired)
        assertFalse(legacyCfg.isEncryptData)
    }

    @Test
    fun smbDeleteUnlinksJunctionSafelyWithReparsePointAndRejectsUnsafeListings() {
        val fake = FakeSmbContext()
        val fs = SmbFileSystem(
            creds = CredentialProvider { SmbCred("alice", "secret", "WORKGROUP") },
            client = fake.client,
        )

        // Directory junction / reparse point must unlink ONLY the reparse point without recursing into target files.
        fake.links.add("junction_dir")
        fake.dirs.add("junction_dir")
        fake.files["junction_dir\\victim.txt"] = "precious".toByteArray()

        fs.delete("smb://nas.local/Public/junction_dir")
        assertFalse("Junction must be unlinked", fake.links.contains("junction_dir"))
        assertFalse("sh.rmdir(recursive=true) must never be called", fake.rmdirCalled)
        assertTrue("Target file behind junction must remain intact", fake.files.containsKey("junction_dir\\victim.txt"))
        val junctionOpens = fake.openOptionsByPath["junction_dir"].orEmpty()
        assertTrue(
            "Junction must be opened with FILE_OPEN_REPARSE_POINT",
            junctionOpens.isNotEmpty() && junctionOpens.all { SMB2CreateOptions.FILE_OPEN_REPARSE_POINT in it },
        )

        // Malicious child entry name returned by SMB server during directory deletion must throw IOException
        // without dropping or reconnecting the cached SMB session.
        val connectsBeforeEvil = fake.connectCalls
        val forceClosedBeforeEvil = fake.forceClosedConnections
        fake.dirs.add("evil_dir")
        fake.customListings["evil_dir"] = listOf("..\\escape")
        try {
            fs.delete("smb://nas.local/Public/evil_dir")
            org.junit.Assert.fail("Expected IOException on unsafe SMB child name")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("Unsafe name on SMB share"))
        }
        assertEquals("Non-retryable unsafe child name must not reconnect", connectsBeforeEvil, fake.connectCalls)
        assertEquals("Non-retryable unsafe child name must not drop cached connection", forceClosedBeforeEvil, fake.forceClosedConnections)
        assertTrue("Directory with malicious listing must not be silently removed", fake.dirs.contains("evil_dir"))

        // Invalid path characters in win() must also fail without reconnecting.
        try {
            fs.list("smb://nas.local/Public/..")
            org.junit.Assert.fail("Expected IOException on traversal segment")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("isn't allowed on SMB shares"))
        }
        assertEquals(connectsBeforeEvil, fake.connectCalls)

        // Fresh unreachable connection must not retry a second time.
        val unreachableFake = FakeSmbContext()
        val unreachableFs = SmbFileSystem(
            creds = CredentialProvider { SmbCred("alice", "secret", "WORKGROUP") },
            client = unreachableFake.client,
        )
        try {
            unreachableFs.list("smb://unreachable.local/Public")
            org.junit.Assert.fail("Expected unreachable SMB host to throw IOException")
        } catch (_: IOException) {}
        assertEquals("Fresh failed SMB connection must not retry", 1, unreachableFake.connectCalls)
    }

    // ------------------------------------------------------------------ NetworkDiscovery

    @Test
    fun networkDiscoveryDeduplicatesPrefersNamedHostAndProbesSubnet() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val discovery = NetworkDiscovery(context, scope)

        // Invoke private add() to test host sanitization, IP replacement, and sorting
        val addMethod = NetworkDiscovery::class.java.getDeclaredMethod("add", DiscoveredHost::class.java).apply {
            isAccessible = true
        }
        addMethod.invoke(discovery, DiscoveredHost("192.168.1.50", "192.168.1.50"))
        assertEquals(listOf(DiscoveredHost("192.168.1.50", "192.168.1.50")), discovery.hosts.value)

        // Named mDNS discovery for the same IP replaces bare IP label
        addMethod.invoke(discovery, DiscoveredHost("Office-NAS\u0007", "192.168.1.50"))
        assertEquals(listOf(DiscoveredHost("Office-NAS", "192.168.1.50")), discovery.hosts.value)

        // Adding bare IP after named host preserves the named host
        addMethod.invoke(discovery, DiscoveredHost("192.168.1.50", "192.168.1.50"))
        assertEquals("Office-NAS", discovery.hosts.value.single().label)

        // Test enqueue / resolveNext via reflection with NsdServiceInfo
        val enqueueMethod = NetworkDiscovery::class.java.getDeclaredMethod("enqueue", NsdServiceInfo::class.java).apply {
            isAccessible = true
        }
        val svc = NsdServiceInfo().apply {
            serviceName = "MediaBox"
            serviceType = "_smb._tcp"
            @Suppress("DEPRECATION")
            host = InetAddress.getByName("192.168.1.77")
            port = 445
        }
        enqueueMethod.invoke(discovery, svc)

        // Start and stop discovery before setting LinkProperties so scan() exits immediately
        discovery.start()
        discovery.stop()

        // Configure ConnectivityManager active network LinkProperties to cover localPrefix()
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val activeNet: Network? = cm.activeNetwork
        if (activeNet != null) {
            val lp = LinkProperties()
            val laCtor = LinkAddress::class.java.getConstructor(InetAddress::class.java, Int::class.javaPrimitiveType!!)
            lp.setLinkAddresses(listOf(laCtor.newInstance(InetAddress.getByName("192.168.99.10"), 24)))
            shadowOf(cm).setLinkProperties(activeNet, lp)
            shadowOf(cm).setNetworkCapabilities(
                activeNet,
                org.robolectric.shadows.ShadowNetworkCapabilities.newInstance().apply {
                    shadowOf(this).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                },
            )
            val localPrefix = NetworkDiscovery::class.java.getDeclaredMethod("localPrefix").apply { isAccessible = true }
            assertEquals("192.168.99", localPrefix.invoke(discovery))
        }
    }
}
