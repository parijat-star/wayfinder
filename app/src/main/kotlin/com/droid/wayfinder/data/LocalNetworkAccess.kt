// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * Signaled when a local-network connection or file operation is blocked by Android 17+ Local Network
 * Protections (`ACCESS_LOCAL_NETWORK`), either lexically before connecting or via kernel `EPERM`/`EACCES`
 * at runtime (for example on split-horizon DNS hosts that resolve to private LAN IPs).
 */
class LocalNetworkBlockedException(
    message: String,
    cause: Throwable? = null,
) : java.io.IOException(message, cause)

/**
 * Pure lexical classifier and runtime permission helper for Android 17 (API 37+) Local Network Protections.
 *
 * All host and path classification is strictly lexical (zero DNS lookups or socket I/O) so UI tabs,
 * tree expansion, and connection dialogs can decide instantaneously on the main thread whether an
 * address targets a local-network peer (`ACCESS_LOCAL_NETWORK`) versus loopback or the public Internet.
 */
object LocalNetworkAccess {
    const val PERMISSION_ACCESS_LOCAL_NETWORK: String = "android.permission.ACCESS_LOCAL_NETWORK"

    private val LAN_DOMAIN_SUFFIXES = listOf(
        ".local",
        ".home.arpa",
        ".lan",
        ".internal",
        ".intranet",
        ".localdomain",
        ".home",
    )

    @Volatile
    internal var hasPermissionOverride: (() -> Boolean)? = null

    fun isRuntimePermissionEnforced(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = sdkInt >= 37

    fun hasPermission(context: Context, sdkInt: Int = Build.VERSION.SDK_INT): Boolean {
        hasPermissionOverride?.let { return it() }
        if (!isRuntimePermissionEnforced(sdkInt)) return true
        return ContextCompat.checkSelfPermission(context, PERMISSION_ACCESS_LOCAL_NETWORK) ==
            PackageManager.PERMISSION_GRANTED
    }

    /**
     * Classifies whether [rawHost] targets a local-network peer under Android 17's Local Network Definition:
     * - IPv4 private (RFC 1918), link-local (`169.254.0.0/16`), CGNAT (`100.64.0.0/10`), multicast (`224.0.0.0/4`),
     *   and broadcast (`255.255.255.255`) -> `true`; loopback (`127.0.0.0/8`), unspecified (`0.0.0.0/8`),
     *   and public IPv4 -> `false`.
     * - IPv6 link-local (`fe80::/10`), site-local (`fec0::/10`), ULA (`fc00::/7`), multicast (`ff00::/8`),
     *   scoped zone addresses (`%iface`), and IPv4-mapped local addresses (`::ffff:192.168.x.y`) -> `true`;
     *   loopback (`::1`), unspecified (`::`), and global unicast -> `false`.
     * - Single-label NetBIOS/LAN names (`nas`, `DESKTOP-9ABC`) and mDNS/LAN domains (`.local`, `.home.arpa`,
     *   `.lan`, etc.) -> `true`; `localhost` / `*.localhost` and public multi-label domains -> `false`.
     */
    fun isLocalNetworkHost(rawHost: String): Boolean {
        val trimmed = rawHost.trim()
        if (trimmed.isEmpty() || trimmed.length > 1024) return false
        if (trimmed.any { it <= ' ' || it == '\u007f' || it == '/' || it == '\\' || it == '?' || it == '#' || it == '@' }) {
            return false
        }

        val unbracketed = if (trimmed.startsWith("[")) {
            if (!trimmed.endsWith("]") || trimmed.length < 3) return false
            val inner = trimmed.substring(1, trimmed.length - 1)
            if ('[' in inner || ']' in inner) return false
            inner
        } else {
            if ('[' in trimmed || ']' in trimmed) return false
            trimmed
        }

        val pctIdx = unbracketed.indexOf('%')
        val hasZone = pctIdx >= 0
        val rawAddr = if (hasZone) unbracketed.substring(0, pctIdx) else unbracketed
        val zonePart = if (hasZone) unbracketed.substring(pctIdx + 1) else ""
        if (hasZone && (zonePart.isEmpty() || ':' !in rawAddr)) return false

        val addrPart = rawAddr.trimEnd('.').lowercase(Locale.ROOT)
        if (addrPart.isEmpty()) return false
        if (addrPart == "localhost" || addrPart.endsWith(".localhost")) return false

        if (':' in addrPart) {
            val words = parseIpv6Words(addrPart) ?: return false
            return isLocalIpv6(words, hasZone)
        }

        parseIpv4Address(addrPart)?.let { octets ->
            return isLocalIpv4(octets[0], octets[1], octets[2], octets[3])
        }
        if (addrPart.all { it in '0'..'9' || it == '.' }) {
            return false
        }

        val labels = addrPart.split('.')
        if (labels.any { lbl ->
                lbl.isEmpty() ||
                    lbl.length > 63 ||
                    lbl.startsWith('-') ||
                    lbl.endsWith('-') ||
                    !lbl.all { ch -> ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '_' }
            }
        ) {
            return false
        }
        if (labels.size > 1 && labels.last().all { it in '0'..'9' }) {
            return false
        }
        if (labels.size == 1) return true
        return LAN_DOMAIN_SUFFIXES.any { suffix -> addrPart.endsWith(suffix) }
    }

    /**
     * Extracts the server host from a direct network filesystem path (`smb://`, `dav(s)://`, `ftp(s)://`),
     * or returns `null` for local, virtual, archive, SAF, DocumentsProvider, and cloud OAuth paths.
     */
    fun hostOfRemotePath(path: String): String? {
        val proto = RemoteUri.protocolOf(path) ?: return null
        val rest = path.substringAfter("://", "")
        if (rest.isEmpty()) return null
        val authority = rest.substringBefore('/').substringAfterLast('@')
        if (authority.isBlank()) return null
        val (host, _) = RemoteUri.splitAuthority(authority, proto.defaultPort)
        return host.takeIf { it.isNotBlank() && RemoteUri.isValidHost(it) }
    }

    @Suppress("UNUSED_PARAMETER")
    fun requiresPermission(protocol: Protocol, host: String): Boolean = isLocalNetworkHost(host)

    fun requiresPermissionForServerPath(path: String): Boolean =
        hostOfRemotePath(path)?.let(::isLocalNetworkHost) == true

    /**
     * Detects kernel / Bionic socket denials (`EPERM`, `EACCES`, [SecurityException], [java.net.SocketException],
     * [LocalNetworkBlockedException]) thrown on Android 17+ when `ACCESS_LOCAL_NETWORK` is ungranted or revoked
     * (including split-horizon DNS names that resolve to private LAN addresses at connect time), without matching
     * protocol-level server errors wrapped in plain [java.io.IOException]s (such as FTP `550 Permission denied`).
     */
    fun isKernelLocalNetworkDenial(t: Throwable): Boolean =
        generateSequence(t) { it.cause }.any { cause ->
            cause is LocalNetworkBlockedException ||
                cause is SecurityException ||
                (cause is android.system.ErrnoException &&
                    (cause.errno == android.system.OsConstants.EPERM ||
                        cause.errno == android.system.OsConstants.EACCES)) ||
                (cause is java.net.SocketException &&
                    cause.message?.let { msg ->
                        msg.contains("EPERM", ignoreCase = true) ||
                            msg.contains("EACCES", ignoreCase = true) ||
                            msg.contains("Operation not permitted", ignoreCase = true) ||
                            msg.contains("Permission denied", ignoreCase = true)
                    } == true)
        }

    private fun isLocalIpv4(o0: Int, o1: Int, o2: Int, o3: Int): Boolean = when {
        o0 == 127 || o0 == 0 -> false
        o0 == 10 -> true
        o0 == 172 && o1 in 16..31 -> true
        o0 == 192 && o1 == 168 -> true
        o0 == 169 && o1 == 254 -> true
        o0 == 100 && o1 in 64..127 -> true
        o0 in 224..239 -> true
        o0 == 255 && o1 == 255 && o2 == 255 && o3 == 255 -> true
        else -> false
    }

    private fun isLocalIpv6(words: IntArray, hasZone: Boolean): Boolean {
        val isAllZeroPrefix = words[0] == 0 && words[1] == 0 && words[2] == 0 &&
            words[3] == 0 && words[4] == 0
        if (isAllZeroPrefix && words[5] == 0 && words[6] == 0 && (words[7] == 0 || words[7] == 1)) {
            // Unspecified (::) and loopback (::1) never require local network permission.
            return false
        }
        if (isAllZeroPrefix && words[5] == 0xffff) {
            val o0 = (words[6] ushr 8) and 0xff
            val o1 = words[6] and 0xff
            val o2 = (words[7] ushr 8) and 0xff
            val o3 = words[7] and 0xff
            return isLocalIpv4(o0, o1, o2, o3)
        }
        if (hasZone) return true
        val w0 = words[0]
        return when {
            (w0 and 0xffc0) == 0xfe80 -> true // fe80::/10 link-local
            (w0 and 0xffc0) == 0xfec0 -> true // fec0::/10 site-local
            (w0 and 0xfe00) == 0xfc00 -> true // fc00::/7 unique local (ULA)
            (w0 and 0xff00) == 0xff00 -> true // ff00::/8 multicast
            else -> false
        }
    }

    /**
     * Parses canonical 4-octet decimal IPv4 literals (`a.b.c.d`, used in RFC 4291 IPv6 embedded IPv4 suffixes).
     */
    private fun parseCanonicalIpv4Octets(s: String): IntArray? {
        val parts = s.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for (i in 0..3) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3 || (p.length > 1 && p[0] == '0') || !p.all { it in '0'..'9' }) return null
            val v = p.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[i] = v
        }
        return out
    }

    /**
     * Parses standalone IPv4 literals including POSIX `inet_aton` non-standard numeric forms accepted by
     * `InetAddress` / Bionic (`a.b.c.d`, 3-part `192.168.1`, 2-part `10.1`, 1-part 32-bit `3232235777`,
     * and octal/hex parts such as `0300.0250.0.1` or `0xc0a80101`).
     */
    private fun parseIpv4Address(s: String): IntArray? {
        parseCanonicalIpv4Octets(s)?.let { return it }
        val parts = s.split('.')
        if (parts.isEmpty() || parts.size > 4 || parts.any { it.isEmpty() }) return null
        val values = LongArray(parts.size)
        for (i in parts.indices) {
            values[i] = parseInetAtonPart(parts[i]) ?: return null
        }
        for (i in 0 until parts.lastIndex) {
            if (values[i] !in 0L..255L) return null
        }
        val last = values[parts.lastIndex]
        val packed: Long = when (parts.size) {
            1 -> {
                if (last !in 0L..0xFFFF_FFFFL) return null
                last
            }
            2 -> {
                if (last !in 0L..0x00FF_FFFFL) return null
                (values[0] shl 24) or last
            }
            3 -> {
                if (last !in 0L..0x0000_FFFFL) return null
                (values[0] shl 24) or (values[1] shl 16) or last
            }
            4 -> {
                if (last !in 0L..0x0000_00FFL) return null
                (values[0] shl 24) or (values[1] shl 16) or (values[2] shl 8) or last
            }
            else -> return null
        }
        return intArrayOf(
            ((packed ushr 24) and 0xFFL).toInt(),
            ((packed ushr 16) and 0xFFL).toInt(),
            ((packed ushr 8) and 0xFFL).toInt(),
            (packed and 0xFFL).toInt(),
        )
    }

    private fun parseInetAtonPart(part: String): Long? {
        if (part.isEmpty()) return null
        return when {
            part.startsWith("0x") -> {
                val hex = part.substring(2)
                if (hex.isEmpty() || hex.length > 8) return null
                if (!hex.all { (it in '0'..'9') || (it in 'a'..'f') }) return null
                hex.toLongOrNull(16)
            }
            part.length > 1 && part[0] == '0' -> {
                if (part.length > 12 || !part.all { it in '0'..'7' }) return null
                part.toLongOrNull(8)
            }
            else -> {
                if (part.length > 10 || !part.all { it in '0'..'9' }) return null
                part.toLongOrNull(10)
            }
        }
    }

    private fun parseIpv6Words(addr: String): IntArray? {
        val firstDouble = addr.indexOf("::")
        if (firstDouble >= 0 && addr.indexOf("::", firstDouble + 1) >= 0) return null
        if (firstDouble < 0 && (addr.startsWith(':') || addr.endsWith(':'))) return null

        val rawLeft: List<String>
        val rawRight: List<String>
        if (firstDouble >= 0) {
            val leftStr = addr.substring(0, firstDouble)
            val rightStr = addr.substring(firstDouble + 2)
            if (leftStr.startsWith(':') || rightStr.endsWith(':')) return null
            rawLeft = if (leftStr.isEmpty()) emptyList() else leftStr.split(':')
            rawRight = if (rightStr.isEmpty()) emptyList() else rightStr.split(':')
        } else {
            rawLeft = addr.split(':')
            rawRight = emptyList()
        }

        val leftWords = ArrayList<Int>(8)
        val rightWords = ArrayList<Int>(8)

        fun appendTokens(tokens: List<String>, target: MutableList<Int>, allowTrailingIpv4: Boolean): Boolean {
            for ((idx, tok) in tokens.withIndex()) {
                val isLast = idx == tokens.lastIndex
                if (allowTrailingIpv4 && isLast && '.' in tok) {
                    val v4 = parseCanonicalIpv4Octets(tok) ?: return false
                    target += ((v4[0] shl 8) or v4[1])
                    target += ((v4[2] shl 8) or v4[3])
                } else {
                    val w = parseHex16(tok) ?: return false
                    target += w
                }
            }
            return true
        }

        if (firstDouble >= 0) {
            if (!appendTokens(rawLeft, leftWords, allowTrailingIpv4 = false)) return null
            if (!appendTokens(rawRight, rightWords, allowTrailingIpv4 = true)) return null
            val totalExplicit = leftWords.size + rightWords.size
            if (totalExplicit > 7) return null
            val out = IntArray(8)
            for (i in leftWords.indices) out[i] = leftWords[i]
            val rightStart = 8 - rightWords.size
            for (i in rightWords.indices) out[rightStart + i] = rightWords[i]
            return out
        } else {
            if (!appendTokens(rawLeft, leftWords, allowTrailingIpv4 = true)) return null
            if (leftWords.size != 8) return null
            return leftWords.toIntArray()
        }
    }

    private fun parseHex16(s: String): Int? {
        if (s.isEmpty() || s.length > 4) return null
        var value = 0
        for (ch in s) {
            val digit = when (ch) {
                in '0'..'9' -> ch - '0'
                in 'a'..'f' -> ch - 'a' + 10
                in 'A'..'F' -> ch - 'A' + 10
                else -> return null
            }
            value = (value shl 4) or digit
        }
        return value
    }
}
