// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.security

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.BuildConfig
import com.droid.wayfinder.DropboxOAuthCallbackActivity
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.data.DirectorySource
import com.droid.wayfinder.data.DriveRestFileSystem
import com.droid.wayfinder.data.DropboxAccount
import com.droid.wayfinder.data.DropboxAccountStore
import com.droid.wayfinder.data.DropboxAuthManager
import com.droid.wayfinder.data.DropboxOAuthCallbackBus
import com.droid.wayfinder.data.DropboxRedirectResult
import com.droid.wayfinder.data.DropboxRestFileSystem
import com.droid.wayfinder.data.DropboxTokens
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.IndexedDirectory
import com.droid.wayfinder.data.OneDriveAccount
import com.droid.wayfinder.data.OneDriveAccountStore
import com.droid.wayfinder.data.OneDriveAuthManager
import com.droid.wayfinder.data.OneDriveRestFileSystem
import com.droid.wayfinder.data.OneDriveTokens
import com.droid.wayfinder.data.RemoteAuthException
import com.droid.wayfinder.data.TokenCipher
import com.droid.wayfinder.qa.VmHarness
import com.droid.wayfinder.ui.AppState
import com.droid.wayfinder.ui.BrowserViewModel
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLDecoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class CloudAuthHardeningTest {

    private val harnesses = mutableListOf<VmHarness>()
    private var server: HttpServer? = null

    private fun harness() = VmHarness().also { harnesses += it }

    private val plainCipher = object : TokenCipher {
        override fun encrypt(plain: String): String = plain
        override fun decrypt(encoded: String): String = encoded
    }

    @After
    fun tearDown() {
        server?.stop(0)
        server = null
        harnesses.forEach { it.close() }
        harnesses.clear()
    }

    @Test
    fun buildConfigExposesUpstreamDefaultOAuthClientIdentifiers() {
        assertEquals("prf937kdbc0vpc5", BuildConfig.DROPBOX_APP_KEY)
        assertEquals("d9327cab-9197-4495-be6d-e0e57f6a0106", BuildConfig.ONEDRIVE_CLIENT_ID)
        assertEquals(BuildConfig.DROPBOX_APP_KEY, DropboxAuthManager.BUNDLED_PUBLIC_APP_KEY)
        assertEquals(BuildConfig.ONEDRIVE_CLIENT_ID, OneDriveAuthManager.BUNDLED_PUBLIC_CLIENT_ID)
        assertEquals("${BuildConfig.APPLICATION_ID}.dropbox", DropboxAuthManager.REDIRECT_SCHEME)
        assertEquals("com.droid.wayfinder.dropbox://oauth", DropboxAuthManager.REDIRECT_URI)
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun dropboxCallbackBusKeepsPendingWaiterOnStateOrSchemeMismatch() {
        val deferred = CompletableDeferred<DropboxRedirectResult>()
        val scheme = "com.example.wayfinder.dropbox"
        val expectedState = "expected-state-token-123"
        DropboxOAuthCallbackBus.register(deferred, expectedState, scheme)
        try {
            assertFalse(
                DropboxOAuthCallbackBus.deliver(
                    Uri.parse("$scheme://oauth?code=bad&state=wrong-state"),
                    expectedScheme = scheme,
                ),
            )
            assertFalse(deferred.isCompleted)
            assertFalse(
                DropboxOAuthCallbackBus.deliver(
                    Uri.parse("$scheme://oauth?code=bad"),
                    expectedScheme = scheme,
                ),
            )
            assertFalse(deferred.isCompleted)
            assertFalse(
                DropboxOAuthCallbackBus.deliver(
                    Uri.parse("com.other.dropbox://oauth?code=bad&state=$expectedState"),
                    expectedScheme = "com.other.dropbox",
                ),
            )
            assertFalse(deferred.isCompleted)
            assertTrue(
                DropboxOAuthCallbackBus.deliver(
                    Uri.parse("$scheme://oauth?code=good-code&state=$expectedState"),
                    expectedScheme = scheme,
                ),
            )
            assertTrue(deferred.isCompleted)
            assertEquals("good-code", deferred.getCompleted().code)
        } finally {
            DropboxOAuthCallbackBus.unregister(deferred)
        }
    }

    @Test
    fun dropboxCallbackActivityIgnoresUnsolicitedCallbackWithoutStartingMainActivity() {
        val intent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("${DropboxAuthManager.REDIRECT_URI}?code=EVIL&state=SPOOFED"),
        )
        Robolectric.buildActivity(DropboxOAuthCallbackActivity::class.java, intent).use { controller ->
            controller.create()
            val activity = controller.get()
            assertTrue("Unsolicited callback must finish immediately", activity.isFinishing)
            assertNull(
                "Unsolicited callback must not surface MainActivity",
                shadowOf(activity).nextStartedActivity,
            )
        }
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun dropboxCallbackActivitySurfacesMainActivityOnlyWhenCallbackAccepted() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val scheme = DropboxAuthManager.redirectScheme(app.packageName)
        val expectedState = "valid-callback-state-987"
        val deferred = CompletableDeferred<DropboxRedirectResult>()
        DropboxOAuthCallbackBus.register(deferred, expectedState, scheme)
        try {
            // Wrong state must neither complete the waiter nor surface MainActivity.
            val badIntent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("$scheme://oauth?code=EVIL&state=WRONG_STATE"),
            )
            Robolectric.buildActivity(DropboxOAuthCallbackActivity::class.java, badIntent).use { controller ->
                controller.create()
                val activity = controller.get()
                assertTrue(activity.isFinishing)
                assertNull(
                    "State-mismatch callback must not surface MainActivity",
                    shadowOf(activity).nextStartedActivity,
                )
            }
            assertFalse(deferred.isCompleted)

            // Matching state delivers the callback and brings MainActivity's task to the front.
            val goodIntent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("$scheme://oauth?code=GOOD_AUTH_CODE&state=$expectedState"),
            )
            Robolectric.buildActivity(DropboxOAuthCallbackActivity::class.java, goodIntent).use { controller ->
                controller.create()
                val activity = controller.get()
                assertTrue(activity.isFinishing)
                val started = shadowOf(activity).nextStartedActivity
                assertNotNull("Accepted callback must bring MainActivity to front", started)
                assertEquals(MainActivity::class.java.name, started!!.component?.className)
                assertTrue(
                    "Must set FLAG_ACTIVITY_NEW_TASK when leaving isolated callback task",
                    (started.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0,
                )
                assertTrue(
                    "Must set FLAG_ACTIVITY_REORDER_TO_FRONT to surface existing MainActivity task",
                    (started.flags and Intent.FLAG_ACTIVITY_REORDER_TO_FRONT) != 0,
                )
                assertTrue(
                    "Must set FLAG_ACTIVITY_SINGLE_TOP",
                    (started.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP) != 0,
                )
            }
            assertTrue(deferred.isCompleted)
            assertEquals("GOOD_AUTH_CODE", deferred.getCompleted().code)
        } finally {
            DropboxOAuthCallbackBus.unregister(deferred)
        }
    }

    @Test
    fun dropboxCallbackActivityUsesIsolatedEmptyTaskAffinityInManifest() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val info = app.packageManager.getActivityInfo(
            ComponentName(app, DropboxOAuthCallbackActivity::class.java),
            0,
        )
        assertEquals(ActivityInfo.LAUNCH_SINGLE_INSTANCE, info.launchMode)
        assertTrue(
            "DropboxOAuthCallbackActivity must have empty taskAffinity (was ${info.taskAffinity})",
            info.taskAffinity.isNullOrEmpty(),
        )
        assertTrue((info.flags and ActivityInfo.FLAG_NO_HISTORY) != 0)
        assertTrue((info.flags and ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS) != 0)

        val root = sequenceOf(File("."), File(".."))
            .map { it.canonicalFile }
            .first { File(it, "app/src/main/AndroidManifest.xml").isFile }
        val manifest = File(root, "app/src/main/AndroidManifest.xml").readText()
        val activityBlock = Regex(
            """<activity\b[^>]*DropboxOAuthCallbackActivity[\s\S]*?</activity>""",
        ).find(manifest)?.value
        assertNotNull("Manifest must declare DropboxOAuthCallbackActivity", activityBlock)
        assertTrue(
            "Manifest must explicitly set android:taskAffinity=\"\" on DropboxOAuthCallbackActivity",
            activityBlock!!.contains("""android:taskAffinity="""""),
        )
    }

    @Test
    fun oauthAndRemoteAuthExceptionsOmitEmailPii() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dbxEmail = "secret.dropbox@example.com"
        val odEmail = "secret.onedrive@contoso.com"

        // RemoteAuthException sanitizes cloud schemes and '@' while preserving plain hostnames.
        val dbxEx = RemoteAuthException("dropbox://$dbxEmail")
        assertEquals("dropbox://$dbxEmail", dbxEx.host)
        assertEquals("Sign in required", dbxEx.message)
        assertEquals("Sign in required", RemoteAuthException("onedrive://$odEmail").message)
        assertEquals("Sign in required", RemoteAuthException("gdrive://secret@gmail.com").message)
        assertEquals("Sign in required", RemoteAuthException("user@nas.local").message)
        assertEquals("Sign in required for nas.local", RemoteAuthException("nas.local").message)

        // DropboxAuthManager.validAccessToken: not signed in, expired without refresh token, missing app key.
        val dbxStore = DropboxAccountStore(app, cipher = plainCipher)
        dbxStore.remove(dbxEmail)
        val dbxAuth = DropboxAuthManager(store = dbxStore, clockMillis = { 100_000L })
        fun assertDbxNoPii() {
            try {
                dbxAuth.validAccessToken(dbxEmail)
                fail("Expected RemoteAuthException")
            } catch (e: RemoteAuthException) {
                assertEquals("dropbox://$dbxEmail", e.host)
                assertFalse("Message leaked email: ${e.message}", e.message.orEmpty().contains(dbxEmail))
                assertFalse("Cause leaked email: ${e.cause?.message}", e.cause?.message.orEmpty().contains(dbxEmail))
            }
        }
        assertDbxNoPii()
        dbxStore.save(
            DropboxAccount(accountId = dbxEmail, email = dbxEmail, appKey = "wayfinderappkey1"),
            DropboxTokens(accessToken = "old", refreshToken = "", expiresAtMillis = 1L),
        )
        assertDbxNoPii()
        dbxStore.remove(dbxEmail)

        // OneDriveAuthManager.validAccessToken: not signed in, expired without refresh token.
        val odStore = OneDriveAccountStore(app, cipher = plainCipher)
        odStore.remove(odEmail)
        val odAuth = OneDriveAuthManager(store = odStore, clockMillis = { 100_000L })
        fun assertOdNoPii() {
            try {
                odAuth.validAccessToken(odEmail)
                fail("Expected RemoteAuthException")
            } catch (e: RemoteAuthException) {
                assertEquals("onedrive://$odEmail", e.host)
                assertFalse("Message leaked email: ${e.message}", e.message.orEmpty().contains(odEmail))
                assertFalse("Cause leaked email: ${e.cause?.message}", e.cause?.message.orEmpty().contains(odEmail))
            }
        }
        assertOdNoPii()
        odStore.save(
            OneDriveAccount(accountId = odEmail, email = odEmail, clientId = "12345678-1234-1234-1234-1234567890ab"),
            OneDriveTokens(accessToken = "old", refreshToken = "", expiresAtMillis = 1L),
        )
        assertOdNoPii()
        odStore.remove(odEmail)
    }

    @Test
    fun oneDriveVerificationUriAllowlistRejectsUntrustedHostsAndSchemes() {
        assertEquals(
            "https://microsoft.com/devicelogin",
            OneDriveAuthManager.sanitizeVerificationUri("https://microsoft.com/devicelogin"),
        )
        assertEquals(
            "https://www.microsoft.com/link",
            OneDriveAuthManager.sanitizeVerificationUri("https://www.microsoft.com/link"),
        )
        assertEquals(
            "https://login.microsoftonline.com/common/oauth2/deviceauth",
            OneDriveAuthManager.sanitizeVerificationUri("https://login.microsoftonline.com/common/oauth2/deviceauth"),
        )
        assertEquals(
            OneDriveAuthManager.DEFAULT_DEVICE_VERIFICATION_URI,
            OneDriveAuthManager.sanitizeVerificationUri("http://microsoft.com/devicelogin"),
        )
        assertEquals(
            OneDriveAuthManager.DEFAULT_DEVICE_VERIFICATION_URI,
            OneDriveAuthManager.sanitizeVerificationUri("https://evilmicrosoft.com/phish"),
        )
        assertEquals(
            OneDriveAuthManager.DEFAULT_DEVICE_VERIFICATION_URI,
            OneDriveAuthManager.sanitizeVerificationUri("https://evil.com@microsoft.com/phish"),
        )
        assertEquals(
            OneDriveAuthManager.DEFAULT_DEVICE_VERIFICATION_URI,
            OneDriveAuthManager.sanitizeVerificationUri("javascript:alert(1)"),
        )
        assertEquals(
            OneDriveAuthManager.DEFAULT_DEVICE_VERIFICATION_URI,
            OneDriveAuthManager.sanitizeVerificationUri(""),
        )
    }

    @Test
    fun oneDriveLoopbackReadBoundedLineEnforcesByteAndDeadlineLimits() {
        val dummySocket = Socket()
        val futureDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)

        // Normal CRLF line succeeds and strips CR.
        val ok = OneDriveAuthManager.readBoundedLine(
            dummySocket,
            ByteArrayInputStream("GET /?code=abc HTTP/1.1\r\n".toByteArray(Charsets.UTF_8)),
            futureDeadline,
            32 * 1024,
        )
        assertEquals("GET /?code=abc HTTP/1.1", ok?.first)

        // Line exceeding per-line byte limit throws IOException.
        val oversized = ("A".repeat(9 * 1024) + "\r\n").toByteArray(Charsets.UTF_8)
        try {
            OneDriveAuthManager.readBoundedLine(
                dummySocket,
                ByteArrayInputStream(oversized),
                futureDeadline,
                32 * 1024,
            )
            fail("Expected IOException for oversized loopback line")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("exceeded header byte limit"))
        }

        // Line exceeding remaining total byte budget throws IOException.
        try {
            OneDriveAuthManager.readBoundedLine(
                dummySocket,
                ByteArrayInputStream("Header: value\r\n".toByteArray(Charsets.UTF_8)),
                futureDeadline,
                4,
            )
            fail("Expected IOException when remaining byte budget is exceeded")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("exceeded header byte limit"))
        }

        // Expired deadline throws SocketTimeoutException immediately.
        val expiredDeadline = System.nanoTime() - 1L
        try {
            OneDriveAuthManager.readBoundedLine(
                dummySocket,
                ByteArrayInputStream("GET / HTTP/1.1\r\n".toByteArray(Charsets.UTF_8)),
                expiredDeadline,
                1024,
            )
            fail("Expected SocketTimeoutException when deadline has elapsed")
        } catch (_: SocketTimeoutException) {
            // Expected.
        }
    }

    @Test
    fun oneDriveLoopbackListenerSurvivesOversizedHeadersExcessHeadersAndStateMismatch() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server = srv
        srv.createContext("/common/oauth2/v2.0/token") { ex ->
            val resp = """{"access_token":"AT_OK","refresh_token":"RT_OK","expires_in":3600}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        srv.createContext("/v1.0/me") { ex ->
            val resp = """{"mail":"loopback@outlook.com","displayName":"Loopback User"}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        srv.createContext("/v1.0/me/drive") { ex ->
            val resp = """{"driveType":"personal","quota":{"used":1,"total":100}}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        srv.start()

        val base = "http://127.0.0.1:${srv.address.port}"
        val store = OneDriveAccountStore(app, cipher = plainCipher)
        val auth = OneDriveAuthManager(
            store = store,
            authBaseUrl = "$base/common/oauth2/v2.0",
            graphBaseUrl = "$base/v1.0",
        )
        try {
            val account = auth.authorizeViaLoopback(
                clientIdInput = "12345678-1234-1234-1234-1234567890ab",
                timeoutMillis = 10_000L,
                onLaunchBrowser = { authUrl ->
                    val query = URL(authUrl).query.split('&').associate {
                        val idx = it.indexOf('=')
                        URLDecoder.decode(it.substring(0, idx), "UTF-8") to URLDecoder.decode(it.substring(idx + 1), "UTF-8")
                    }
                    val redirectUri = query.getValue("redirect_uri")
                    val port = URL(redirectUri).port
                    val state = query.getValue("state")
                    Thread {
                        // 1. Oversized request line (> 8 KiB) must be dropped without aborting sign-in.
                        runCatching {
                            Socket("127.0.0.1", port).use { s ->
                                val out = s.getOutputStream()
                                out.write(("GET /?" + "x".repeat(9 * 1024) + " HTTP/1.1\r\n\r\n").toByteArray())
                                out.flush()
                            }
                        }
                        // 2. Too many headers (> 64) must be dropped without aborting sign-in.
                        runCatching {
                            Socket("127.0.0.1", port).use { s ->
                                val headers = buildString {
                                    append("GET /?code=bad&state=").append(state).append(" HTTP/1.1\r\n")
                                    repeat(70) { i -> append("X-Spam-").append(i).append(": val\r\n") }
                                    append("\r\n")
                                }
                                s.getOutputStream().write(headers.toByteArray())
                                s.getOutputStream().flush()
                            }
                        }
                        // 3. State mismatch returns HTTP 400 and keeps listener alive.
                        val badCb = URL("$redirectUri?code=bad&state=wrong").openConnection() as HttpURLConnection
                        assertEquals(400, badCb.responseCode)
                        badCb.disconnect()

                        // 4. Legitimate callback succeeds.
                        val goodCb = URL("$redirectUri?code=GOOD_CODE&state=$state").openConnection() as HttpURLConnection
                        assertEquals(200, goodCb.responseCode)
                        goodCb.disconnect()
                    }.start()
                },
            )
            assertEquals("loopback@outlook.com", account.accountId)
        } finally {
            store.remove("loopback@outlook.com")
        }
    }

    @Test
    fun oneDriveDisconnectCaseInsensitiveMoveCacheEvictionAnd401RemoteAuthException() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val odEmail = "case.user@outlook.com"
        val odStore = OneDriveAccountStore(app, cipher = plainCipher)
        val requestCount = AtomicInteger(0)
        val force401 = AtomicInteger(0)

        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server = srv
        val base = "http://127.0.0.1:${srv.address.port}/v1.0"

        srv.createContext("/v1.0/me/drive/root/children") { ex ->
            requestCount.incrementAndGet()
            if (force401.get() > 0) {
                val err = """{"error":{"message":"Unauthorized"}}""".toByteArray()
                ex.sendResponseHeaders(401, err.size.toLong())
                ex.responseBody.use { it.write(err) }
                return@createContext
            }
            val body = """
                {
                  "value": [
                    {
                      "id": "1",
                      "name": "Report.jpg",
                      "size": 10,
                      "lastModifiedDateTime": "2026-01-01T00:00:00Z",
                      "webUrl": "https://onedrive.live.com/?id=1",
                      "file": {"mimeType": "image/jpeg"},
                      "thumbnails": [{"large": {"url": "$base/thumb/1"}}]
                    },
                    {
                      "id": "2",
                      "name": "Keep.jpg",
                      "size": 10,
                      "lastModifiedDateTime": "2026-01-01T00:00:00Z",
                      "webUrl": "https://onedrive.live.com/?id=2",
                      "file": {"mimeType": "image/jpeg"},
                      "thumbnails": [{"large": {"url": "$base/thumb/2"}}]
                    }
                  ]
                }
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        srv.createContext("/v1.0/me/drive/root:") { ex ->
            requestCount.incrementAndGet()
            val path = ex.requestURI.path
            when {
                path.endsWith("/Folder:/children") -> {
                    val body = """
                        {
                          "value": [
                            {
                              "id": "3",
                              "name": "Child.jpg",
                              "size": 10,
                              "lastModifiedDateTime": "2026-01-01T00:00:00Z",
                              "webUrl": "https://onedrive.live.com/?id=3",
                              "file": {"mimeType": "image/jpeg"},
                              "thumbnails": [{"large": {"url": "$base/thumb/3"}}]
                            }
                          ]
                        }
                    """.trimIndent().toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                ex.requestMethod == "PATCH" -> {
                    val body = """{"id":"1","name":"report.jpg"}""".toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                ex.requestMethod == "DELETE" -> {
                    ex.sendResponseHeaders(204, -1)
                    ex.responseBody.close()
                }
                ex.requestMethod == "PUT" -> {
                    ex.requestBody.readBytes()
                    val body = """{"id":"2","name":"Keep.jpg"}""".toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                else -> {
                    ex.sendResponseHeaders(404, -1)
                    ex.responseBody.close()
                }
            }
        }
        srv.createContext("/v1.0/token") { ex ->
            val body = """{"access_token":"AT_OD_NEW","refresh_token":"RT_OD_3","expires_in":3600}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        srv.start()

        try {
            odStore.save(
                OneDriveAccount(accountId = odEmail, email = odEmail, clientId = "12345678-1234-1234-1234-1234567890ab"),
                OneDriveTokens(accessToken = "AT_VALID", refreshToken = "RT_VALID", expiresAtMillis = Long.MAX_VALUE / 2),
            )
            val odAuth = OneDriveAuthManager(
                store = odStore,
                authBaseUrl = base,
                graphBaseUrl = base,
                clockMillis = { 1_000L },
            )
            val odFs = OneDriveRestFileSystem(context = app, auth = odAuth, graphBaseUrl = base)

            // Seed webUrls and thumbnailUrls via list()
            assertEquals(2, odFs.list("onedrive://$odEmail").size)
            assertNotNull(odFs.webUrlOf("onedrive://$odEmail/Report.jpg"))
            assertNotNull(odFs.thumbnailUrlOf("onedrive://$odEmail/Report.jpg"))

            // Identity move succeeds immediately without any HTTP call.
            val reqBeforeIdentity = requestCount.get()
            assertTrue(odFs.move("onedrive://$odEmail/Report.jpg", "onedrive://$odEmail/Report.jpg"))
            assertEquals(reqBeforeIdentity, requestCount.get())

            // Case-only move skips exists() check (only 1 PATCH call) and evicts source cache entries.
            assertTrue(odFs.move("onedrive://$odEmail/Report.jpg", "onedrive://$odEmail/report.jpg"))
            assertEquals(reqBeforeIdentity + 1, requestCount.get())
            assertNull(odFs.webUrlOf("onedrive://$odEmail/Report.jpg"))
            assertNull(odFs.thumbnailUrlOf("onedrive://$odEmail/Report.jpg"))

            // Deleting a folder evicts cached descendant webUrls & thumbnailUrls.
            assertEquals(1, odFs.list("onedrive://$odEmail/Folder").size)
            assertNotNull(odFs.webUrlOf("onedrive://$odEmail/Folder/Child.jpg"))
            assertNotNull(odFs.thumbnailUrlOf("onedrive://$odEmail/Folder/Child.jpg"))
            odFs.delete("onedrive://$odEmail/Folder")
            assertNull(odFs.webUrlOf("onedrive://$odEmail/Folder/Child.jpg"))
            assertNull(odFs.thumbnailUrlOf("onedrive://$odEmail/Folder/Child.jpg"))

            // Completing an upload evicts cached webUrl & thumbnailUrl for that path.
            assertNotNull(odFs.webUrlOf("onedrive://$odEmail/Keep.jpg"))
            assertNotNull(odFs.thumbnailUrlOf("onedrive://$odEmail/Keep.jpg"))
            odFs.openOutput("onedrive://$odEmail/Keep.jpg").use { it.write("fresh".toByteArray()) }
            assertNull(odFs.webUrlOf("onedrive://$odEmail/Keep.jpg"))
            assertNull(odFs.thumbnailUrlOf("onedrive://$odEmail/Keep.jpg"))

            // Disconnect with uppercase scheme canonicalizes account key, invalidates token, and evicts cache.
            assertEquals(2, odFs.list("onedrive://$odEmail").size)
            assertNotNull(odFs.webUrlOf("onedrive://$odEmail/Keep.jpg"))
            odFs.disconnect("ONEDRIVE://${odEmail.uppercase()}/Docs")
            assertEquals(0L, odStore.getTokens(odEmail)?.expiresAtMillis)
            assertNull(odFs.webUrlOf("onedrive://$odEmail/Keep.jpg"))
            assertNull(odFs.thumbnailUrlOf("onedrive://$odEmail/Keep.jpg"))

            // Persistent 401 from Graph after token refresh surfaces RemoteAuthException.
            odStore.save(
                OneDriveAccount(accountId = odEmail, email = odEmail, clientId = "12345678-1234-1234-1234-1234567890ab"),
                OneDriveTokens(accessToken = "AT_OD_3", refreshToken = "RT_OD_3", expiresAtMillis = Long.MAX_VALUE / 2),
            )
            force401.set(1)
            try {
                odFs.list("onedrive://$odEmail")
                fail("Expected RemoteAuthException on persistent 401 from OneDrive Graph")
            } catch (e: RemoteAuthException) {
                assertEquals("onedrive://$odEmail", e.host)
            }
        } finally {
            odStore.remove(odEmail)
        }
    }

    @Test
    fun dropboxDisconnectCaseInsensitiveAndSignOutCleanup() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dbxId = "dbid-abc123"
        val dbxStore = DropboxAccountStore(app, cipher = plainCipher)
        try {
            dbxStore.save(
                DropboxAccount(accountId = dbxId, email = "case@dropbox.example", displayName = "Case", appKey = "appkey12345"),
                DropboxTokens(accessToken = "AT_DBX_1", refreshToken = "RT_DBX_1", expiresAtMillis = Long.MAX_VALUE / 2),
            )
            val dbxAuth = DropboxAuthManager(store = dbxStore, clockMillis = { 1_000L })
            val dbxFs = DropboxRestFileSystem(context = app, store = dbxStore, auth = dbxAuth)
            dbxFs.disconnect("DROPBOX://${dbxId.uppercase()}/Folder")
            assertEquals(0L, dbxStore.getTokens(dbxId)?.expiresAtMillis)
        } finally {
            dbxStore.remove(dbxId)
        }

        val h = harness()
        val acc = DropboxAccount(
            accountId = "dbx_acct_1",
            email = "alice@example.com",
            displayName = "Alice",
        )
        val stateField = BrowserViewModel::class.java.getDeclaredField("_state").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val stateFlow = stateField.get(h.vm) as MutableStateFlow<AppState>
        stateFlow.value = stateFlow.value.copy(
            dropboxAccounts = listOf(acc),
            recentFolders = listOf("${acc.rootPath}/Projects", "${h.root.path}/Docs"),
            directoryIndex = stateFlow.value.directoryIndex.withEntries(
                listOf(
                    IndexedDirectory(
                        path = "${acc.rootPath}/Projects",
                        name = "Projects",
                        depth = 1,
                        source = DirectorySource.RECENT,
                    ),
                ),
            ),
        )

        val allKnownRootsMethod = BrowserViewModel::class.java
            .getDeclaredMethod("allKnownRootPaths", AppState::class.java)
            .apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val roots = allKnownRootsMethod.invoke(h.vm, stateFlow.value) as List<String>
        assertTrue("allKnownRootPaths must include Dropbox account root", acc.rootPath in roots)

        val seedMethod = BrowserViewModel::class.java
            .getDeclaredMethod("seedKnownDirectories", AppState::class.java)
            .apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val seeded = seedMethod.invoke(h.vm, stateFlow.value) as List<IndexedDirectory>
        assertTrue("seedKnownDirectories must include Dropbox account root", seeded.any { it.path == acc.rootPath })

        h.vm.signOutDropbox(acc.accountId.uppercase())
        h.settle()
        assertTrue(
            "signOutDropbox must prune Dropbox recentFolders",
            h.s.recentFolders.none { FsPath.isWithin(acc.rootPath, it) },
        )
        assertTrue(
            "signOutDropbox must preserve non-Dropbox recentFolders",
            "${h.root.path}/Docs" in h.s.recentFolders,
        )
        assertTrue(
            "signOutDropbox must prune Dropbox entries from directoryIndex",
            h.s.directoryIndex.entriesByPath.keys.none { FsPath.isWithin(acc.rootPath, it) },
        )
    }

    @Test
    fun driveRestTokenExpiresDisablesRedirectsAndInvalidatesOn401() {
        var nowMs = 1_000L
        val defaultFs = DriveRestFileSystem(context = null, clockMillis = { nowMs })
        defaultFs.setToken("user@example.com", "tok-1")
        assertEquals("tok-1", defaultFs.getToken("user@example.com"))
        nowMs += 51L * 60_000L
        try {
            defaultFs.getToken("user@example.com")
            fail("Expected expired token to require refresh")
        } catch (expected: IOException) {
            assertNotNull(expected.message)
        }
        val clientField = DriveRestFileSystem::class.java.getDeclaredField("client").apply { isAccessible = true }
        val client = clientField.get(defaultFs) as OkHttpClient
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertEquals(15_000, client.connectTimeoutMillis)
        assertEquals(60_000, client.readTimeoutMillis)
        assertEquals(60_000, client.writeTimeoutMillis)

        // HTTP 401 from Drive API invalidates the cached token.
        val unauthorizedClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(401)
                    .message("Unauthorized")
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()
        val fs401 = DriveRestFileSystem(context = null, client = unauthorizedClient, clockMillis = { 1_000L })
        fs401.setToken("user@example.com", "tok-stale")
        try {
            fs401.list("gdrive://user@example.com/root")
            fail("Expected HTTP 401 IOException")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("HTTP 401"))
        }
        try {
            fs401.getToken("user@example.com")
            fail("Expected cached token to be invalidated after HTTP 401")
        } catch (_: IOException) {
            // Expected.
        }
    }
}
