// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.net.URLDecoder
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class OneDriveAuthAndStoreTest {

    private lateinit var ctx: Context
    private var server: MockWebServer? = null

    private class FakeXorCipher : TokenCipher {
        override fun encrypt(plain: String): String =
            "ENC_TEST_" + Base64.getUrlEncoder().withoutPadding().encodeToString(
                plain.toByteArray(Charsets.UTF_8).map { (it.toInt() xor 0x5A).toByte() }.toByteArray(),
            )

        override fun decrypt(encoded: String): String? {
            if (!encoded.startsWith("ENC_TEST_")) return null
            val raw = Base64.getUrlDecoder().decode(encoded.removePrefix("ENC_TEST_"))
            return String(raw.map { (it.toInt() xor 0x5A).toByte() }.toByteArray(), Charsets.UTF_8)
        }
    }

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences(OneDriveAccountStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        runCatching { server?.shutdown() }
        server = null
    }

    @Test
    fun pkceS256MatchesRfc7636AppendixBTestVector() {
        // RFC 7636 Appendix B canonical test vector
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        val expectedChallenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        assertEquals(expectedChallenge, OneDriveAuthManager.computeCodeChallengeS256(verifier))

        val generated = OneDriveAuthManager.generateCodeVerifier()
        assertTrue("Verifier length=${generated.length}", generated.length in 43..128)
        assertTrue(generated.all { it.isLetterOrDigit() || it == '-' || it == '_' })
    }

    @Test
    fun accountStoreEncryptsRefreshTokensAndBackupXmlExcludesPrefs() {
        val store = OneDriveAccountStore(ctx, cipher = FakeXorCipher())
        val clientId = "11111111-2222-3333-4444-555555555555"
        store.defaultClientId = clientId

        val secretRefreshToken = "M.R3_BAY.super_secret_refresh_token_987654"
        val secretAccessToken = "EwB4A8l6BAAU_super_secret_access_token_123456"
        val acc = OneDriveAccount(
            accountId = "alex@outlook.com",
            email = "alex@outlook.com",
            displayName = "Alex Mercer",
            aliasLabel = "OneDrive · Personal",
            driveType = "personal",
            quotaUsed = 45_526_653_337L,
            quotaTotal = 1_099_511_627_776L,
            clientId = clientId,
        )
        store.save(
            acc,
            OneDriveTokens(
                accessToken = secretAccessToken,
                refreshToken = secretRefreshToken,
                expiresAtMillis = System.currentTimeMillis() + 3_600_000L,
            ),
        )

        val loaded = store.getAccount("alex@outlook.com")
        assertNotNull(loaded)
        assertEquals("OneDrive · Personal", loaded!!.sidebarTitle)
        assertEquals(secretRefreshToken, store.getTokens("alex@outlook.com")?.refreshToken)
        assertEquals(secretAccessToken, store.getTokens("alex@outlook.com")?.accessToken)

        // Inspect raw SharedPreferences values to prove neither token is persisted in plaintext
        val rawPrefs = ctx.getSharedPreferences(OneDriveAccountStore.PREFS_NAME, Context.MODE_PRIVATE)
        val rawDump = rawPrefs.all.entries.joinToString("\n") { "${it.key}=${it.value}" }
        assertFalse("Raw prefs leaked plaintext refresh token!", rawDump.contains(secretRefreshToken))
        assertFalse("Raw prefs leaked plaintext access token!", rawDump.contains(secretAccessToken))

        // Verify backup_rules.xml and data_extraction_rules.xml exclude onedrive_accounts.xml
        val root = sequenceOf(File("."), File("..")).map { it.canonicalFile }
            .first { File(it, "app/src/main/res/xml/backup_rules.xml").isFile }
        val backupXml = File(root, "app/src/main/res/xml/backup_rules.xml").readText()
        val extractionXml = File(root, "app/src/main/res/xml/data_extraction_rules.xml").readText()
        assertTrue(backupXml.contains("""path="onedrive_accounts.xml""""))
        assertEquals(
            "Expected exclusion in both <cloud-backup> and <device-transfer>",
            2,
            Regex("""path="onedrive_accounts\.xml"""").findAll(extractionXml).count(),
        )

        store.remove("alex@outlook.com")
        assertNull(store.getAccount("alex@outlook.com"))
        assertNull(store.getTokens("alex@outlook.com"))
    }

    @Test
    fun loopbackPkceFlowCompletesAndRejectsStateMismatch() = runBlocking {
        val srv = MockWebServer()
        server = srv
        var capturedCodeVerifier: String? = null
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.requestUrl?.encodedPath) {
                    "/common/oauth2/v2.0/token" -> {
                        val body = request.body.readUtf8()
                        val params = body.split('&').associate {
                            val idx = it.indexOf('=')
                            URLDecoder.decode(it.substring(0, idx), "UTF-8") to URLDecoder.decode(it.substring(idx + 1), "UTF-8")
                        }
                        capturedCodeVerifier = params["code_verifier"]
                        MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"access_token":"AT_LOOP_1","refresh_token":"RT_LOOP_1","expires_in":3600}""")
                    }
                    "/v1.0/me" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody("""{"displayName":"Alex Personal","userPrincipalName":"alex@outlook.com"}""")
                    "/v1.0/me/drive" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody("""{"id":"DRV123","driveType":"personal","quota":{"total":107374182400,"used":10737418240}}""")
                    else -> MockResponse().setResponseCode(404)
                }
        }
        srv.start(InetAddress.getByName("127.0.0.1"), 0)
        val base = "http://127.0.0.1:${srv.port}"

        val store = OneDriveAccountStore(ctx, cipher = FakeXorCipher())
        val auth = OneDriveAuthManager(
            store = store,
            authBaseUrl = "$base/common/oauth2/v2.0",
            graphBaseUrl = "$base/v1.0",
            clientOverride = OkHttpClient(),
        )
        val clientId = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"

        var launchedChallenge: String? = null
        val account = auth.authorizeViaLoopback(
            clientIdInput = clientId,
            aliasLabel = "OneDrive · Home",
            timeoutMillis = 10_000L,
            onLaunchBrowser = { authUrl ->
                val query = URL(authUrl).query.split('&').associate {
                    val idx = it.indexOf('=')
                    URLDecoder.decode(it.substring(0, idx), "UTF-8") to URLDecoder.decode(it.substring(idx + 1), "UTF-8")
                }
                val redirectUri = query.getValue("redirect_uri")
                val state = query.getValue("state")
                launchedChallenge = query.getValue("code_challenge")
                Thread {
                    val cb = URL("$redirectUri?code=AUTH_CODE_XYZ&state=$state").openConnection() as HttpURLConnection
                    cb.responseCode
                    cb.disconnect()
                }.start()
            },
        )

        assertEquals("alex@outlook.com", account.accountId)
        assertEquals("OneDrive · Home", account.sidebarTitle)
        assertNotNull(capturedCodeVerifier)
        assertEquals(launchedChallenge, OneDriveAuthManager.computeCodeChallengeS256(capturedCodeVerifier!!))

        // Verify CSRF state mismatch returns HTTP 400 without aborting the active sign-in listener.
        var badStatus = -1
        val afterBadState = auth.authorizeViaLoopback(
            clientIdInput = clientId,
            timeoutMillis = 10_000L,
            onLaunchBrowser = { authUrl ->
                val query = URL(authUrl).query.split('&').associate {
                    val idx = it.indexOf('=')
                    URLDecoder.decode(it.substring(0, idx), "UTF-8") to URLDecoder.decode(it.substring(idx + 1), "UTF-8")
                }
                val redirectUri = query.getValue("redirect_uri")
                val validState = query.getValue("state")
                Thread {
                    val badCb = URL("$redirectUri?code=AUTH_CODE_BAD&state=FORGED_STATE").openConnection() as HttpURLConnection
                    badStatus = badCb.responseCode
                    badCb.disconnect()

                    val goodCb = URL("$redirectUri?code=AUTH_CODE_GOOD&state=$validState").openConnection() as HttpURLConnection
                    assertEquals(200, goodCb.responseCode)
                    goodCb.disconnect()
                }.start()
            },
        )
        assertEquals(400, badStatus)
        assertEquals("alex@outlook.com", afterBadState.accountId)
    }

    @Test
    fun deviceCodePollingAndSingleFlightConcurrentRefresh() = runBlocking {
        val pollCounter = AtomicInteger(0)
        val refreshCounter = AtomicInteger(0)
        val srv = MockWebServer()
        server = srv
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.requestUrl?.encodedPath) {
                    "/common/oauth2/v2.0/devicecode" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody(
                            """
                            {
                              "device_code": "DEV_CODE_1",
                              "user_code": "ABCD-EFGH",
                              "verification_uri": "https://microsoft.com/devicelogin",
                              "expires_in": 600,
                              "interval": 1,
                              "message": "Enter ABCD-EFGH"
                            }
                            """.trimIndent(),
                        )
                    "/common/oauth2/v2.0/token" -> {
                        val body = request.body.readUtf8()
                        val (code, json) = if (body.contains("device_code")) {
                            when (pollCounter.incrementAndGet()) {
                                1 -> 400 to """{"error":"authorization_pending"}"""
                                else -> 200 to """{"access_token":"AT_DEV_1","refresh_token":"RT_DEV_1","expires_in":3600}"""
                            }
                        } else if (body.contains("refresh_token=REVOKED_RT")) {
                            400 to """{"error":"invalid_grant","error_description":"Token has been revoked"}"""
                        } else {
                            Thread.sleep(60) // widen race window so all 10 threads arrive concurrently
                            val n = refreshCounter.incrementAndGet()
                            200 to """{"access_token":"AT_REFRESHED_$n","refresh_token":"RT_DEV_2","expires_in":3600}"""
                        }
                        MockResponse()
                            .setResponseCode(code)
                            .setHeader("Content-Type", "application/json")
                            .setBody(json)
                    }
                    "/v1.0/me" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody("""{"displayName":"Contoso Work","mail":"alex@contoso.com"}""")
                    "/v1.0/me/drive" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody("""{"id":"DRV_BIZ","driveType":"business","quota":{"total":5497558138880,"used":137438953472}}""")
                    else -> MockResponse().setResponseCode(404)
                }
        }
        srv.start(InetAddress.getByName("127.0.0.1"), 0)
        val base = "http://127.0.0.1:${srv.port}"

        val store = OneDriveAccountStore(ctx, cipher = FakeXorCipher())
        val auth = OneDriveAuthManager(
            store = store,
            authBaseUrl = "$base/common/oauth2/v2.0",
            graphBaseUrl = "$base/v1.0",
            clientOverride = OkHttpClient(),
        )
        val clientId = "12345678-1234-1234-1234-1234567890ab"
        val session = auth.startDeviceCode(clientId)
        assertEquals("ABCD-EFGH", session.userCode)
        val acc = auth.pollDeviceCode(session, aliasLabel = "", pollIntervalOverrideMillis = 50L)
        assertEquals("alex@contoso.com", acc.accountId)
        assertEquals("OneDrive · Work", acc.sidebarTitle)
        assertTrue(pollCounter.get() >= 2)

        // Expire the access token and fire 10 concurrent threads requesting validAccessToken
        store.updateTokens(
            "alex@contoso.com",
            OneDriveTokens("EXPIRED_AT", "RT_DEV_1", expiresAtMillis = 1_000L),
        )
        val pool = Executors.newFixedThreadPool(10)
        try {
            val results = pool.invokeAll((1..10).map {
                Callable { auth.validAccessToken("alex@contoso.com") }
            }).map { it.get() }
            assertEquals("Expected single-flight token refresh", 1, refreshCounter.get())
            assertTrue(results.all { it == "AT_REFRESHED_1" })
        } finally {
            pool.shutdownNow()
        }

        // Revoked refresh token must throw RemoteAuthException
        store.updateTokens(
            "alex@contoso.com",
            OneDriveTokens("EXPIRED_AT", "REVOKED_RT", expiresAtMillis = 1_000L),
        )
        try {
            auth.invalidateAccessToken("alex@contoso.com")
            auth.validAccessToken("alex@contoso.com")
            fail("Expected RemoteAuthException on invalid_grant")
        } catch (e: RemoteAuthException) {
            assertEquals("onedrive://alex@contoso.com", e.host)
        }
    }

    @Test
    fun loopbackListenersBindOnlyLoopbackAddressesKeepLocalhostRedirectAndAcceptIpv4AndIpv6() = runBlocking {
        // 1. Direct listener group inspection: zero wildcard (0.0.0.0 / ::) sockets, all share one port
        OneDriveAuthManager.bindLoopbackListeners().use { group ->
            assertTrue("Expected at least 1 bound loopback socket", group.sockets.isNotEmpty())
            for (srv in group.sockets) {
                assertEquals(group.port, srv.localPort)
                assertNotNull(srv.inetAddress)
                assertTrue("Bound address ${srv.inetAddress} must be loopback", srv.inetAddress.isLoopbackAddress)
                assertFalse("Bound address ${srv.inetAddress} must never be wildcard 0.0.0.0/::", srv.inetAddress.isAnyLocalAddress)
            }
        }

        // 2. End-to-end OAuth callback over explicit IPv4 (127.0.0.1) AND IPv6 ([::1]) while redirect_uri remains http://localhost:<port>
        val srv = MockWebServer()
        server = srv
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.requestUrl?.encodedPath) {
                    "/common/oauth2/v2.0/token" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody("""{"access_token":"AT_DUAL","refresh_token":"RT_DUAL","expires_in":3600}""")
                    "/v1.0/me" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody("""{"displayName":"Dual Loopback","userPrincipalName":"dual@outlook.com"}""")
                    "/v1.0/me/drive" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody("""{"id":"DRV_DUAL","driveType":"personal","quota":{"total":1000,"used":100}}""")
                    else -> MockResponse().setResponseCode(404)
                }
        }
        srv.start(InetAddress.getByName("127.0.0.1"), 0)
        val base = "http://127.0.0.1:${srv.port}"

        val store = OneDriveAccountStore(ctx, cipher = FakeXorCipher())
        val auth = OneDriveAuthManager(
            store = store,
            authBaseUrl = "$base/common/oauth2/v2.0",
            graphBaseUrl = "$base/v1.0",
            clientOverride = OkHttpClient(),
        )
        val clientId = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"

        var boundSocketCount = 0
        var hasIpv6Socket = false
        val accIpv4 = auth.authorizeViaLoopbackInternal(
            clientIdInput = clientId,
            timeoutMillis = 10_000L,
            clientReadTimeoutMs = 150,
            onListenersBound = { group ->
                boundSocketCount = group.sockets.size
                hasIpv6Socket = group.sockets.any { it.inetAddress is java.net.Inet6Address }
                assertTrue(group.sockets.all { it.inetAddress.isLoopbackAddress && !it.inetAddress.isAnyLocalAddress })
            },
            onLaunchBrowser = { authUrl ->
                val query = URL(authUrl).query.split('&').associate {
                    val idx = it.indexOf('=')
                    URLDecoder.decode(it.substring(0, idx), "UTF-8") to URLDecoder.decode(it.substring(idx + 1), "UTF-8")
                }
                val redirectUri = query.getValue("redirect_uri")
                assertTrue("redirect_uri must stay http://localhost:<port> for Entra compatibility, got $redirectUri", redirectUri.startsWith("http://localhost:"))
                val port = URL(redirectUri).port
                val state = query.getValue("state")
                Thread {
                    // 1. Idle preconnect that exceeds clientReadTimeoutMs (150ms) -> must NOT abort sign-in:
                    val timedOutPreconnect = java.net.Socket("127.0.0.1", port)
                    Thread.sleep(230L)
                    // 2. Client TCP RST preconnect + concurrent held-open idle preconnect -> must NOT head-of-line block:
                    val rstPreconnect = java.net.Socket("127.0.0.1", port)
                    rstPreconnect.setSoLinger(true, 0)
                    rstPreconnect.close()
                    val heldOpenPreconnect = java.net.Socket("127.0.0.1", port)
                    try {
                        val cb = URL("http://127.0.0.1:$port/?code=CODE_V4&state=$state").openConnection() as HttpURLConnection
                        assertEquals(200, cb.responseCode)
                        cb.disconnect()
                    } finally {
                        runCatching { timedOutPreconnect.close() }
                        runCatching { heldOpenPreconnect.close() }
                    }
                }.start()
            },
        )
        assertEquals("dual@outlook.com", accIpv4.accountId)
        assertTrue(boundSocketCount >= 1)

        if (hasIpv6Socket) {
            val accIpv6 = auth.authorizeViaLoopbackInternal(
                clientIdInput = clientId,
                timeoutMillis = 10_000L,
                onLaunchBrowser = { authUrl ->
                    val query = URL(authUrl).query.split('&').associate {
                        val idx = it.indexOf('=')
                        URLDecoder.decode(it.substring(0, idx), "UTF-8") to URLDecoder.decode(it.substring(idx + 1), "UTF-8")
                    }
                    val port = URL(query.getValue("redirect_uri")).port
                    val state = query.getValue("state")
                    Thread {
                        val cb = URL("http://[::1]:$port/?code=CODE_V6&state=$state").openConnection() as HttpURLConnection
                        assertEquals(200, cb.responseCode)
                        cb.disconnect()
                    }.start()
                },
            )
            assertEquals("dual@outlook.com", accIpv6.accountId)
        }
    }
}
