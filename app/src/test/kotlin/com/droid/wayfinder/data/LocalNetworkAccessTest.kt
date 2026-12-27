// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.Context
import android.net.nsd.NsdManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalNetworkAccessTest {

    @After
    fun tearDown() {
        LocalNetworkAccess.hasPermissionOverride = null
    }

    @Test
    fun classifiesRfc1918LinkLocalCgnatMulticastAndBroadcastIpv4AsLocalNetwork() {
        // RFC 1918 private networks
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("10.0.0.1"))
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("10.255.255.254"))
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("172.16.0.1"))
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("172.31.255.254"))
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("192.168.0.1"))
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("192.168.50.200"))

        // Link-local & CGNAT (100.64.0.0/10 per Android 17 Local Network Definition)
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("169.254.10.20"))
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("100.64.0.1"))
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("100.115.92.2"))
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("100.127.255.254"))

        // Multicast & IPv4 broadcast
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("224.0.0.251"))
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("239.255.255.250"))
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("255.255.255.255"))

        // Boundary public IPv4s and loopback must NOT require local network permission
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("127.0.0.1"))
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("127.0.1.1"))
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("0.0.0.0"))
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("172.15.255.255"))
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("172.32.0.1"))
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("100.63.255.255"))
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("100.128.0.1"))
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("192.169.1.1"))
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("8.8.8.8"))
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("93.184.216.34"))

        // Non-standard POSIX inet_aton numeric IPv4 forms (shorthand, 32-bit integer, octal, hex)
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("192.168.1")) // 192.168.0.1
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("10.1")) // 10.0.0.1
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("3232235777")) // 192.168.1.1
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("0xc0a80101")) // 192.168.1.1
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("0xc0.0xa8.0x01.0x32")) // 192.168.1.50
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("0300.0250.0.1")) // 192.168.0.1
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("012.0.0.1")) // octal 10.0.0.1 on Bionic/POSIX
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("127.1")) // 127.0.0.1 loopback
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("2130706433")) // 127.0.0.1 loopback
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("134744072")) // 8.8.8.8 public
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("192.168.08.1")) // invalid octal digit
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("999.999.999.999"))
    }

    @Test
    fun classifiesIpv6LinkLocalUlaMulticastAndMappedAddressesAccurately() {
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("fe80::1"))
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("[fe80::1%wlan0]"))
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("fd00::1234"))
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("[fc00:1:2::3]"))
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("ff02::fb"))
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("::ffff:192.168.1.50"))
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("[::ffff:10.0.0.5]"))

        // Loopback, unspecified, and public IPv6 must NOT require local network permission
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("::1"))
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("[::1]"))
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("::"))
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("::ffff:127.0.0.1"))
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("::ffff:8.8.8.8"))
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("2001:4860:4860::8888"))
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("[2606:4700:4700::1111]"))
    }

    @Test
    fun classifiesMdnsSingleLabelLanHostsVersusPublicInternetDomains() {
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("nas"))
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("DESKTOP-9ABC"))
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("synology.local"))
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("synology.local."))
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("printer.home.arpa"))
        assertTrue(LocalNetworkAccess.isLocalNetworkHost("fileserver.lan"))

        assertFalse(LocalNetworkAccess.isLocalNetworkHost("localhost"))
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("api.localhost"))
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("nextcloud.example.com"))
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("ftp.gnu.org"))
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("graph.microsoft.com"))
        assertFalse(LocalNetworkAccess.isLocalNetworkHost(""))
        assertFalse(LocalNetworkAccess.isLocalNetworkHost("   "))
    }

    @Test
    fun classifiesRemotePathsExcludingCloudSafAndPublicWebDavFtp() {
        assertTrue(LocalNetworkAccess.requiresPermissionForServerPath("smb://192.168.1.50/media/movies"))
        assertTrue(LocalNetworkAccess.requiresPermissionForServerPath("smb://nas:1445/share"))
        assertTrue(LocalNetworkAccess.requiresPermissionForServerPath("smb://nas.local/share"))
        assertTrue(LocalNetworkAccess.requiresPermissionForServerPath("ftp://192.168.1.20:2121/DCIM"))
        assertTrue(LocalNetworkAccess.requiresPermissionForServerPath("ftps://10.0.0.12/backups"))
        assertTrue(LocalNetworkAccess.requiresPermissionForServerPath("dav://192.168.1.10:8080/dav"))
        assertTrue(LocalNetworkAccess.requiresPermissionForServerPath("davs://[fe80::1]:8443/dav"))

        assertFalse(LocalNetworkAccess.requiresPermissionForServerPath("davs://nextcloud.example.com/remote.php/dav"))
        assertFalse(LocalNetworkAccess.requiresPermissionForServerPath("ftps://ftp.example.org/pub"))
        assertFalse(LocalNetworkAccess.requiresPermissionForServerPath("ftp://127.0.0.1:2121/local"))
        assertFalse(LocalNetworkAccess.requiresPermissionForServerPath("gdrive://user@gmail.com/MyDrive"))
        assertFalse(LocalNetworkAccess.requiresPermissionForServerPath("onedrive://acc1/Documents"))
        assertFalse(LocalNetworkAccess.requiresPermissionForServerPath("dropbox://acc1/Photos"))
        assertFalse(LocalNetworkAccess.requiresPermissionForServerPath("saf://mount1/Folder"))
        assertFalse(LocalNetworkAccess.requiresPermissionForServerPath("/storage/emulated/0/Download"))
        assertFalse(LocalNetworkAccess.requiresPermissionForServerPath(FsPath.SMB_ROOT))
        assertNull(LocalNetworkAccess.hostOfRemotePath("onedrive://acc1/Documents"))
        assertEquals("192.168.1.50", LocalNetworkAccess.hostOfRemotePath("smb://192.168.1.50:445/share"))
    }

    @Test
    fun enforcesRuntimePermissionOnlyAtSdk37AndAbove() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        Shadows.shadowOf(app as android.app.Application).denyPermissions(LocalNetworkAccess.PERMISSION_ACCESS_LOCAL_NETWORK)

        assertFalse(LocalNetworkAccess.isRuntimePermissionEnforced(36))
        assertTrue(LocalNetworkAccess.isRuntimePermissionEnforced(37))
        assertTrue("SDK 36 and lower get implicit local network access from INTERNET", LocalNetworkAccess.hasPermission(app, sdkInt = 36))
        assertFalse("SDK 37 blocks local network access until ACCESS_LOCAL_NETWORK is granted", LocalNetworkAccess.hasPermission(app, sdkInt = 37))

        Shadows.shadowOf(app).grantPermissions(LocalNetworkAccess.PERMISSION_ACCESS_LOCAL_NETWORK)
        assertTrue(LocalNetworkAccess.hasPermission(app, sdkInt = 37))
    }

    @Test
    fun networkDiscoverySkipsNsdAndPort445ProbesWhenLocalNetworkPermissionDenied() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var probedCount = 0
        LocalNetworkAccess.hasPermissionOverride = { false }
        try {
            val discovery = NetworkDiscovery(
                context = app,
                scope = scope,
                localIpv4Provider = { "192.168.1.100" },
                port445Probe = { _, _ ->
                    probedCount++
                    true
                },
            )
            discovery.start()
            assertFalse("NSD discovery must not start when ACCESS_LOCAL_NETWORK is denied", discovery.isStarted)

            discovery.scan(force = true)
            assertEquals("Port-445 LAN scan must not probe any hosts when ACCESS_LOCAL_NETWORK is denied", 0, probedCount)
            assertFalse(discovery.scanning.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun isKernelLocalNetworkDenialMatchesSocketAndErrnoDenialsWithoutMatchingProtocolErrors() {
        assertTrue(
            LocalNetworkAccess.isKernelLocalNetworkDenial(
                java.io.IOException("Can't reach nas: connection failed", java.net.SocketException("socket failed: EPERM (Operation not permitted)")),
            ),
        )
        assertTrue(
            LocalNetworkAccess.isKernelLocalNetworkDenial(
                java.io.IOException("Can't reach nas", java.net.ConnectException("Permission denied")),
            ),
        )
        assertTrue(
            LocalNetworkAccess.isKernelLocalNetworkDenial(
                android.system.ErrnoException("connect", android.system.OsConstants.EPERM),
            ),
        )
        assertTrue(
            LocalNetworkAccess.isKernelLocalNetworkDenial(
                android.system.ErrnoException("connect", android.system.OsConstants.EACCES),
            ),
        )
        assertTrue(LocalNetworkAccess.isKernelLocalNetworkDenial(SecurityException("Local network access denied")))
        assertTrue(LocalNetworkAccess.isKernelLocalNetworkDenial(LocalNetworkBlockedException("Local network access needed")))

        // Plain IOExceptions carrying protocol-level "Permission denied" (e.g. FTP 550) must NOT match
        assertFalse(
            LocalNetworkAccess.isKernelLocalNetworkDenial(
                java.io.IOException("Couldn't list /pub/restricted: 550 Permission denied"),
            ),
        )
        assertFalse(
            LocalNetworkAccess.isKernelLocalNetworkDenial(
                java.io.IOException("Operation not permitted"),
            ),
        )
        assertFalse(
            LocalNetworkAccess.isKernelLocalNetworkDenial(
                android.system.ErrnoException("connect", android.system.OsConstants.ETIMEDOUT),
            ),
        )
    }

    @Test
    fun fuzzHostAndPathClassifierNeverThrowsOnArbitraryUntrustedInputs() {
        val rng = Random(0x37_17_2026L)
        val alphabet = "0123456789abcdefABCDEF:.[]%/\\?#@-_ \t\n\u0000localhsn"
        repeat(5_000) {
            val len = rng.nextInt(0, 300)
            val raw = buildString(len) {
                repeat(len) { append(alphabet[rng.nextInt(alphabet.length)]) }
            }
            // Must be total functions that never throw on malformed input
            LocalNetworkAccess.isLocalNetworkHost(raw)
            LocalNetworkAccess.hostOfRemotePath(raw)
            LocalNetworkAccess.requiresPermissionForServerPath("smb://$raw/share")
        }
    }
}
