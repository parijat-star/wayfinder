// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.security

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import com.droid.wayfinder.data.AbortableOutputStream
import com.droid.wayfinder.data.CacheJanitor
import com.droid.wayfinder.data.CredentialProvider
import com.droid.wayfinder.data.FtpFileSystem
import com.droid.wayfinder.data.FtpMapping
import com.droid.wayfinder.data.NetworkDiscovery
import com.droid.wayfinder.data.Protocol
import com.droid.wayfinder.data.RemoteAuthException
import com.droid.wayfinder.data.RemoteUri
import com.droid.wayfinder.data.SavedServer
import com.droid.wayfinder.data.SecretBox
import com.droid.wayfinder.data.ServerEntryCodec
import com.droid.wayfinder.data.ServerStore
import com.droid.wayfinder.data.SmbCred
import com.droid.wayfinder.data.WebDavFileSystem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NetworkTransportSecurityTest {

    @Test
    fun ftpCleartextPolicyAndPerServerOptInAndFtpsDataChannelVerification() {
        val creds = CredentialProvider { SmbCred("alice", "secret") }

        // Default policy blocks cleartext FTP to non-loopback hosts (including raw IPs) when not explicitly opted in.
        val blockedFs = FtpFileSystem(creds = creds)
        for (target in listOf("ftp://files.example.com/pub", "ftp://192.168.1.50/pub", "ftp://diskstation/pub")) {
            val blocked = assertThrows(IOException::class.java) {
                blockedFs.list(target)
            }
            assertTrue(blocked.message!!.contains("Cleartext FTP is disabled"))
            assertFalse("Error should not echo raw path", blocked.message!!.contains("/pub"))
        }

        // Explicit per-server cleartext opt-in permits that specific raw-IP server only.
        val optedInFs = FtpFileSystem(
            creds = CredentialProvider { null },
            allowCleartextServer = { key -> key == "ftp://192.168.1.50" },
        )
        // Opted-in raw-IP server passes cleartext check and reaches null-cred fail-closed check (RemoteAuthException).
        val authErr = assertThrows(RemoteAuthException::class.java) {
            optedInFs.list("ftp://192.168.1.50/pub")
        }
        assertEquals("ftp://192.168.1.50", authErr.host)

        // Another non-opted-in raw-IP server is still blocked by cleartext policy.
        val otherBlocked = assertThrows(IOException::class.java) {
            optedInFs.list("ftp://192.168.1.51/pub")
        }
        assertTrue(otherBlocked.message!!.contains("Cleartext FTP is disabled"))

        // FTPS client enables endpoint checking and hostname verification.
        val ftpsClient = blockedFs.createFtpsClient("ftps.example.com")
        assertTrue(ftpsClient.isEndpointCheckingEnabled)
        assertNotNull(ftpsClient.hostnameVerifier)

        // Non-SSL data socket is closed and rejected.
        var plainClosed = false
        val plainSocket = object : Socket() {
            override fun close() {
                plainClosed = true
            }
        }
        assertThrows(SSLHandshakeException::class.java) {
            FtpFileSystem.verifyFtpsDataSocket(plainSocket, "ftps.example.com", HostnameVerifier { _, _ -> true })
        }
        assertTrue(plainClosed)

        // SSL data socket whose hostname fails verification is closed and rejected.
        var sslClosed = false
        val fakeSslSocket = object : SSLSocket() {
            override fun close() {
                sslClosed = true
            }
            override fun getSupportedCipherSuites(): Array<String> = emptyArray()
            override fun getEnabledCipherSuites(): Array<String> = emptyArray()
            override fun setEnabledCipherSuites(suites: Array<out String>?) {}
            override fun getSupportedProtocols(): Array<String> = emptyArray()
            override fun getEnabledProtocols(): Array<String> = emptyArray()
            override fun setEnabledProtocols(protocols: Array<out String>?) {}
            override fun getSession(): SSLSession? = null
            override fun addHandshakeCompletedListener(listener: javax.net.ssl.HandshakeCompletedListener?) {}
            override fun removeHandshakeCompletedListener(listener: javax.net.ssl.HandshakeCompletedListener?) {}
            override fun startHandshake() {}
            override fun setUseClientMode(mode: Boolean) {}
            override fun getUseClientMode(): Boolean = true
            override fun setNeedClientAuth(need: Boolean) {}
            override fun getNeedClientAuth(): Boolean = false
            override fun setWantClientAuth(want: Boolean) {}
            override fun getWantClientAuth(): Boolean = false
            override fun setEnableSessionCreation(flag: Boolean) {}
            override fun getEnableSessionCreation(): Boolean = true
        }
        assertThrows(SSLHandshakeException::class.java) {
            FtpFileSystem.verifyFtpsDataSocket(fakeSslSocket, "ftps.example.com", HostnameVerifier { _, _ -> false })
        }
        assertTrue(sslClosed)

        // Matching hostname passes verification.
        val ok = FtpFileSystem.verifyFtpsDataSocket(fakeSslSocket, "ftps.example.com", HostnameVerifier { host, _ ->
            host == "ftps.example.com"
        })
        assertEquals(fakeSslSocket, ok)
    }

    @Test
    fun ftpRejectsInvalidPathsAuthoritiesRootsAndSymlinkRecursionWithoutEchoingSecrets() {
        val fs = FtpFileSystem(CredentialProvider { SmbCred("alice", "secret") })

        // Invalid FTP authorities / schemes never echo userinfo or raw paths.
        val secret = "SuperSecretPass99"
        for (bad in listOf(
            "http://user:$secret@example.com/pub",
            "ftp://user:$secret@example.com/pub",
            "ftp://example.com?$secret/pub",
            "ftp://example.com#$secret/pub",
            "ftp://bad host/pub",
            "ftp:///pub",
        )) {
            val e = assertThrows("Expected IOException for $bad", IOException::class.java) {
                fs.list(bad)
            }
            assertFalse("Must not echo secret in error: ${e.message}", e.message.orEmpty().contains(secret))
            assertFalse("Must not echo raw path in error: ${e.message}", e.message.orEmpty().contains("/pub"))
        }

        // FtpMapping.serverPath rejects traversal and backslash segments without echoing raw path.
        for (badPath in listOf(
            "ftp://example.com/pub/../secret.txt",
            "ftp://example.com/pub/./secret.txt",
            "ftp://example.com/pub/sub\\secret.txt",
        )) {
            val e = assertThrows("Expected IOException for $badPath", IOException::class.java) {
                FtpMapping.serverPath(badPath)
            }
            assertEquals("Invalid path", e.message)
        }

        // Server root delete / rename / move are refused before network I/O.
        assertThrows(IOException::class.java) { fs.delete("ftp://example.com") }
        assertThrows(IOException::class.java) { fs.delete("ftp://example.com/") }
        assertThrows(IOException::class.java) { fs.rename("ftp://example.com", "renamed") }
        assertFalse(fs.move("ftp://example.com", "ftp://example.com/sub"))
        assertFalse(fs.move("ftp://example.com/a", "ftp://example.com"))

        // Top-level symlink to a directory is unlinked with deleteFile, never traversed.
        val deletedFiles = mutableListOf<String>()
        val removedDirs = mutableListOf<String>()
        var listed = false
        val fakeClient = object : FTPClient() {
            override fun isConnected(): Boolean = true
            override fun sendNoOp(): Boolean = true
            override fun mlistFile(pathname: String?): FTPFile = FTPFile().apply {
                name = "linkdir"
                type = FTPFile.SYMBOLIC_LINK_TYPE
                link = "/victim/"
            }
            override fun listFiles(pathname: String?): Array<FTPFile> {
                listed = true
                return emptyArray()
            }
            override fun deleteFile(pathname: String?): Boolean {
                if (pathname != null) deletedFiles += pathname
                return true
            }
            override fun removeDirectory(pathname: String?): Boolean {
                if (pathname != null) removedDirs += pathname
                return true
            }
            override fun getReplyCode(): Int = 250
        }
        val idleField = FtpFileSystem::class.java.getDeclaredField("idle").apply { isAccessible = true }
        val featField = FtpFileSystem::class.java.getDeclaredField("features").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (idleField.get(fs) as HashMap<String, ArrayDeque<FTPClient>>)["ftp://example.com"] = ArrayDeque(listOf(fakeClient))
        @Suppress("UNCHECKED_CAST")
        (featField.get(fs) as HashMap<String, Boolean>)["ftp://example.com"] = true

        fs.delete("ftp://example.com/linkdir")
        assertEquals(listOf("/linkdir"), deletedFiles)
        assertTrue("Symlink directory must not be recursively removed", removedDirs.isEmpty())
        assertFalse("Symlink directory must not be listed during delete", listed)

        // Canonicalized disconnect evicts mixed-case / default-port key.
        var disconnected = false
        val discClient = object : FTPClient() {
            override fun disconnect() {
                disconnected = true
            }
        }
        @Suppress("UNCHECKED_CAST")
        (idleField.get(fs) as HashMap<String, ArrayDeque<FTPClient>>)["ftp://example.com"] = ArrayDeque(listOf(discClient))
        fs.disconnect("FTP://EXAMPLE.COM:21")
        assertTrue(disconnected)
    }

    @Test
    fun webDavCleartextOptInAbortableSpoolAndRootGuards() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val server = MockWebServer()
        val requests = mutableListOf<RecordedRequest>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                synchronized(requests) { requests += request }
                return MockResponse().setResponseCode(201)
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            // Default WebDavFileSystem blocks cleartext dav:// to non-loopback hosts (raw LAN IPs and hostnames).
            val defaultFs = WebDavFileSystem(CredentialProvider { SmbCred("u", "p") }, context)
            for (target in listOf("dav://192.168.1.20:5005/files", "dav://diskstation/files", "dav://nas.local/files")) {
                val cleartextErr = assertThrows(IOException::class.java) {
                    defaultFs.list(target)
                }
                assertTrue(cleartextErr.message!!.contains("Cleartext WebDAV is disabled"))
            }

            // Explicit per-server opt-in allows a raw-IP dav:// server through the code gate (reaching auth check),
            // while another raw-IP server without opt-in remains rejected.
            val optedInDavFs = WebDavFileSystem(
                creds = CredentialProvider { null },
                context = context,
                allowCleartextCheck = { key -> key == "dav://192.168.1.20:5005" },
            )
            val rawIpAuthErr = assertThrows(RemoteAuthException::class.java) {
                optedInDavFs.list("dav://192.168.1.20:5005/files")
            }
            assertEquals("dav://192.168.1.20:5005", rawIpAuthErr.host)
            val otherRawIpErr = assertThrows(IOException::class.java) {
                optedInDavFs.list("dav://192.168.1.21:5005/files")
            }
            assertTrue(otherRawIpErr.message!!.contains("Cleartext WebDAV is disabled"))

            // Invalid authorities in openOutput fail upfront without echoing credentials.
            val secret = "DavSecret123"
            val authErr = assertThrows(IOException::class.java) {
                defaultFs.openOutput("dav://user:$secret@127.0.0.1:${server.port}/file.txt")
            }
            assertFalse(authErr.message.orEmpty().contains(secret))

            // Root delete / rename are refused before network I/O.
            val beforeRoot = synchronized(requests) { requests.size }
            assertThrows(IOException::class.java) { defaultFs.delete("dav://127.0.0.1:${server.port}") }
            assertThrows(IOException::class.java) { defaultFs.rename("dav://127.0.0.1:${server.port}", "x") }
            assertEquals(beforeRoot, synchronized(requests) { requests.size })

            // Null creds fail closed on openOutput before creating a temp file or issuing HTTP.
            val nullCredFs = WebDavFileSystem(CredentialProvider { null }, context)
            assertThrows(RemoteAuthException::class.java) {
                nullCredFs.openOutput("dav://127.0.0.1:${server.port}/up.txt")
            }
            assertEquals(beforeRoot, synchronized(requests) { requests.size })

            // openOutput spools to context.cacheDir and AbortableOutputStream skips PUT + removes temp file.
            val beforeAbort = synchronized(requests) { requests.size }
            val out = defaultFs.openOutput("dav://127.0.0.1:${server.port}/aborted.txt")
            assertTrue("WebDAV output stream must implement AbortableOutputStream", out is AbortableOutputStream)
            out.write("partial data".toByteArray())
            val spooled = context.cacheDir.listFiles { f -> f.name.startsWith("wf-dav") && f.name.endsWith(".part") }.orEmpty()
            assertTrue("Spooled temp file must live in app cacheDir", spooled.isNotEmpty())
            (out as AbortableOutputStream).abort()
            out.close()
            assertEquals("Aborted upload must not send HTTP PUT", beforeAbort, synchronized(requests) { requests.size })
            val remaining = context.cacheDir.listFiles { f -> f.name.startsWith("wf-dav") && f.name.endsWith(".part") }.orEmpty()
            assertTrue("Aborted upload temp file must be deleted", remaining.isEmpty())

            // CacheJanitor cleans up stale wf-dav*.part files.
            val stale = File(context.cacheDir, "wf-dav-stale.part").apply {
                writeText("stale")
                setLastModified(System.currentTimeMillis() - 48L * 3600L * 1000L)
            }
            CacheJanitor.pruneStaleCaches(context.cacheDir, nowMillis = System.currentTimeMillis())
            assertFalse("CacheJanitor must sweep stale wf-dav*.part files", stale.exists())
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test
    fun remoteUriAndServerStoreCanonicalizeKeysAndPersistLegacyAndCleartextSettings() {
        assertEquals("nas.local", RemoteUri.credKey(Protocol.SMB, "NAS.LOCAL", 445))
        assertEquals("nas.local:1445", RemoteUri.credKey(Protocol.SMB, "NAS.LOCAL", 1445))
        assertEquals("ftp://files.local", RemoteUri.credKeyOf("ftp://FILES.LOCAL:21/pub"))
        assertEquals("davs://cloud.local", RemoteUri.credKeyOf("davs://CLOUD.LOCAL:443/dav"))
        assertEquals("dav://nas.local", RemoteUri.canonicalizeCredKey("DAV://NAS.LOCAL:80/base"))
        assertEquals("nas.local", RemoteUri.canonicalizeCredKey("NAS.LOCAL:445"))

        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = ServerStore(context)

        // Legacy 9-field encoded entry decodes with allowLegacy = false by default.
        val decodedOld = ServerEntryCodec.decode("nas.local", "alice\tWORK\t\tSMB\t445\tmedia\tNAS\t0\t1")!!
        assertFalse(decodedOld.allowLegacy)

        // Saving with allowLegacy = true persists and queries via canonicalized keys.
        store.save(
            SavedServer(
                key = "NAS.LOCAL:445",
                user = "",
                domain = "",
                hasPassword = false,
                protocol = Protocol.SMB,
                host = "NAS.LOCAL",
                port = 445,
                path = "Public",
                guest = true,
                allowLegacy = true,
            ),
            SmbCred("", "", ""),
            remember = false,
        )
        assertTrue(store.isLegacyAllowed("nas.local"))
        assertTrue(store.isLegacyAllowed("NAS.LOCAL:445"))
        assertFalse(store.isCleartextAllowed("nas.local"))

        // Explicit plain FTP and DAV servers report isCleartextAllowed = true; FTPS/DAVS report false.
        store.save(
            SavedServer(
                key = "FTP://192.168.1.50:21",
                user = "bob",
                domain = "",
                hasPassword = false,
                protocol = Protocol.FTP,
                host = "192.168.1.50",
                port = 21,
            ),
            SmbCred("bob", ""),
            remember = false,
        )
        assertTrue(store.isCleartextAllowed("ftp://192.168.1.50"))
        assertTrue(store.isCleartextAllowed("FTP://192.168.1.50:21"))

        store.save(
            SavedServer(
                key = "davs://secure.local:443",
                user = "bob",
                domain = "",
                hasPassword = false,
                protocol = Protocol.DAVS,
                host = "secure.local",
                port = 443,
            ),
            SmbCred("bob", ""),
            remember = false,
        )
        assertFalse(store.isCleartextAllowed("davs://secure.local"))

        // Forget works across case/port aliases.
        store.forget("NAS.LOCAL:445")
        assertFalse(store.isLegacyAllowed("nas.local"))
        assertNull(store.get("nas.local"))
    }

    @Test
    fun networkDiscoveryRespectsSubnetPrefixCapsAt24AndRestrictsToPrivateLanTransports() {
        // /30 subnet (4 addresses: .0 network, .1 self, .2 host, .3 broadcast) -> only .2.
        assertEquals(listOf("192.168.1.2"), NetworkDiscovery.computeSubnetHosts("192.168.1.1", 30))

        // /28 subnet (14 usable hosts minus self = 13).
        val slash28 = NetworkDiscovery.computeSubnetHosts("10.0.0.5", 28)
        assertEquals(13, slash28.size)
        assertFalse("10.0.0.0" in slash28)
        assertFalse("10.0.0.5" in slash28)
        assertFalse("10.0.0.15" in slash28)
        assertTrue("10.0.0.1" in slash28)
        assertTrue("10.0.0.14" in slash28)

        // Wider subnet (/16) is capped at /24 (253 peers).
        val slash16 = NetworkDiscovery.computeSubnetHosts("10.20.30.40", 16)
        assertEquals(253, slash16.size)
        assertTrue(slash16.all { it.startsWith("10.20.30.") })
        assertFalse("10.20.30.40" in slash16)

        // Invalid prefix lengths return empty.
        assertTrue(NetworkDiscovery.computeSubnetHosts("192.168.1.1", 31).isEmpty())
        assertTrue(NetworkDiscovery.computeSubnetHosts("192.168.1.1", 0).isEmpty())

        // Transport and RFC 1918 checks via detectLocalSubnet().
        val context = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val discovery = NetworkDiscovery(context, scope)
        val detect = NetworkDiscovery::class.java.getDeclaredMethod("detectLocalSubnet").apply { isAccessible = true }
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val activeNet: Network = cm.activeNetwork!!
        val laCtor = LinkAddress::class.java.getConstructor(InetAddress::class.java, Int::class.javaPrimitiveType!!)

        fun configure(ip: String, prefix: Int, vararg transports: Int) {
            val lp = LinkProperties()
            lp.setLinkAddresses(listOf(laCtor.newInstance(InetAddress.getByName(ip), prefix)))
            shadowOf(cm).setLinkProperties(activeNet, lp)
            val caps = ShadowNetworkCapabilities.newInstance().apply {
                transports.forEach { shadowOf(this).addTransportType(it) }
            }
            shadowOf(cm).setNetworkCapabilities(activeNet, caps)
        }

        // Public IPv4 on Wi-Fi is rejected.
        configure("8.8.8.8", 24, NetworkCapabilities.TRANSPORT_WIFI)
        assertNull(detect.invoke(discovery))

        // Private IPv4 on VPN (even alongside Wi-Fi) is rejected.
        configure("10.0.0.5", 24, NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.TRANSPORT_VPN)
        assertNull(detect.invoke(discovery))

        // Private IPv4 on Cellular is rejected.
        configure("10.0.0.5", 24, NetworkCapabilities.TRANSPORT_CELLULAR)
        assertNull(detect.invoke(discovery))

        // Private RFC 1918 IPv4 on Wi-Fi or Ethernet is accepted with its prefix length.
        configure("192.168.50.12", 28, NetworkCapabilities.TRANSPORT_WIFI)
        assertEquals("192.168.50.12" to 28, detect.invoke(discovery))

        configure("172.16.0.4", 24, NetworkCapabilities.TRANSPORT_ETHERNET)
        assertEquals("172.16.0.4" to 24, detect.invoke(discovery))
    }

    @Test
    fun networkSecurityConfigDocumentsPerConnectionCleartextEnforcementAndTrustsSystemCasOnly() {
        val xml = File("src/main/res/xml/network_security_config.xml").readText()
        assertTrue(xml.contains("""<base-config cleartextTrafficPermitted="true">"""))
        assertTrue(xml.contains("""<certificates src="system" />"""))
        assertFalse(xml.contains("""src="user""""))
        assertTrue(xml.contains("enforced per connection in code"))
    }
}
