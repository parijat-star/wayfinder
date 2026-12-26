// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.commons.Factory
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.auth.Authenticator
import com.hierynomus.smbj.auth.NtlmAuthenticator
import com.hierynomus.smbj.common.SMBRuntimeException
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.rapid7.client.dcerpc.mssrvs.ServerService
import com.rapid7.client.dcerpc.transport.SMBTransportFactories
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.EnumSet
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Thrown when a server needs (other) credentials; [host] is the credential key (see [ServerAddress.credKey]). */
open class RemoteAuthException(
    val host: String,
    cause: Throwable? = null,
    message: String = if (host.contains('@') ||
        host.startsWith("dropbox://", ignoreCase = true) ||
        host.startsWith("onedrive://", ignoreCase = true) ||
        host.startsWith("gdrive://", ignoreCase = true)
    ) {
        "Sign in required"
    } else {
        "Sign in required for $host"
    },
) : IOException(message, cause)

class SmbAuthException(host: String, cause: Throwable? = null) : RemoteAuthException(host, cause)

/**
 * SMB2/3 file system on top of smbj. Paths look like `smb://host/share/dir/file`, or `smb://host:port/share/...`
 * for servers that don't listen on 445. Sessions and shares are keyed by that authority.
 */
class SmbFileSystem(
    private val creds: CredentialProvider,
    private val client: SMBClient = SMBClient(secureConfig()),
    private val serverServiceFactory: (Session) -> ServerService = { s ->
        ServerService(SMBTransportFactories.SRVSVC.getTransport(s))
    },
    private val allowLegacyCheck: (String) -> Boolean = { false },
    private val legacyClient: SMBClient? = null,
) : RemoteFileSystem {

    companion object {
        /** Default hardened SMB 3.x configuration: signing and encryption required, SMBv1 negotiate off. */
        internal fun secureConfig(): SmbConfig = SmbConfig.builder()
            .withTimeout(20, TimeUnit.SECONDS)
            // Keep smbj's default soTimeout = 0 so DirectTcpTransport's background reader thread does not drop idle mounts after 60s.
            .withDialects(SMB2Dialect.SMB_3_1_1, SMB2Dialect.SMB_3_0_2, SMB2Dialect.SMB_3_0)
            .withSigningRequired(true)
            .withEncryptData(true)
            .withMultiProtocolNegotiate(false)
            // Kerberos/SPNEGO depend on JDK classes missing on Android; NTLM is what home/office shares use.
            .withAuthenticators(listOf<Factory.Named<Authenticator>>(NtlmAuthenticator.Factory()))
            .build()

        /** Per-server opt-in legacy SMB 2/3 configuration: allows unsigned/unencrypted SMB2 and guest sign-in, still with SMBv1 off. */
        internal fun legacyConfig(): SmbConfig = SmbConfig.builder()
            .withTimeout(20, TimeUnit.SECONDS)
            .withDialects(
                SMB2Dialect.SMB_3_1_1,
                SMB2Dialect.SMB_3_0_2,
                SMB2Dialect.SMB_3_0,
                SMB2Dialect.SMB_2_1,
                SMB2Dialect.SMB_2_0_2,
            )
            .withSigningRequired(false)
            .withEncryptData(false)
            .withMultiProtocolNegotiate(false)
            .withAuthenticators(listOf<Factory.Named<Authenticator>>(NtlmAuthenticator.Factory()))
            .build()
    }

    private class NonRetryableSmbException(message: String, cause: Throwable? = null) : IOException(message, cause)

    private val defaultLegacyClient: SMBClient by lazy { SMBClient(legacyConfig()) }
    private val sessions = HashMap<String, Session>()
    private val shares = HashMap<String, DiskShare>()

    /** Canonical lowercased `credKey` so `smb://NAS:445/...`, `smb://nas/...`, and `disconnect("nas")` share one cache entry. */
    private fun canonicalCacheKey(hostOrKey: String): String {
        val raw = if (hostOrKey.startsWith("smb://", ignoreCase = true)) {
            hostOrKey.substring("smb://".length).substringBefore('/')
        } else {
            hostOrKey.substringBefore('/')
        }
        val (server, port) = RemoteUri.splitAuthority(raw, Protocol.SMB.defaultPort)
        return RemoteUri.credKey(Protocol.SMB, server, port).lowercase(Locale.ROOT)
    }

    /**
     * SMB path for a relative path. A local name containing `\` (legal on Android) would become extra path
     * components on the server, and `..` would climb up: both are refused.
     */
    private fun win(rel: String): String {
        val segs = rel.split('/').filter { it.isNotEmpty() }
        if (segs.any { !FsPath.isSafeName(it) || it.contains('\\') }) {
            throw NonRetryableSmbException("This name isn't allowed on SMB shares")
        }
        return segs.joinToString("\\")
    }

    @Synchronized
    private fun session(host: String): Session {
        val cacheKey = canonicalCacheKey(host)
        sessions[cacheKey]?.let { s -> if (s.connection.isConnected) return s else drop(cacheKey) }
        // [host] is the path authority: "nas" (port 445) or "nas:1445" / "[fe80::1]:1445".
        val (server, port) = RemoteUri.splitAuthority(host, Protocol.SMB.defaultPort)
        // Credentials are keyed by the bare host on 445 (as in earlier versions), by host:port otherwise.
        val credKey = RemoteUri.credKey(Protocol.SMB, server, port)
        val legacy = allowLegacyCheck(credKey)
        val cred = creds.get(credKey)
        if (cred == null || (!legacy && cred.user.isBlank())) {
            throw SmbAuthException(credKey)
        }
        val activeClient = if (legacy) (legacyClient ?: defaultLegacyClient) else client
        val conn: Connection = try {
            activeClient.connect(server.removePrefix("[").removeSuffix("]"), port)
        } catch (e: Exception) {
            throw IOException("Can't reach $host. Check the address and your network.", e)
        }
        val pwd = if (cred.user.isBlank()) null else cred.password.toCharArray()
        val ctx = if (pwd == null) {
            AuthenticationContext.guest()
        } else {
            AuthenticationContext(cred.user, pwd, cred.domain)
        }
        try {
            val s = conn.authenticate(ctx)
            if (!legacy) {
                val sctx = s.sessionContext
                if (s.isAnonymous || s.isGuest) {
                    runCatching { s.close() }
                    throw NonRetryableSmbException("Refusing unauthenticated SMB session to $host")
                }
                if (sctx == null || !sctx.isEncryptData || sctx.encryptionKey == null || sctx.decryptionKey == null || sctx.signingKey == null) {
                    runCatching { s.close() }
                    throw NonRetryableSmbException("SMB server $host did not negotiate SMB 3 encryption")
                }
                // smbj clears signingRequired when SMB2_SESSION_FLAG_ENCRYPT_DATA is set, leaving
                // unsigned cleartext responses accepted by SMB2SignatureVerificationPacketHandler.
                sctx.isSigningRequired = true
            }
            sessions[cacheKey] = s
            return s
        } catch (e: NonRetryableSmbException) {
            runCatching { conn.close() }
            throw e
        } catch (e: Exception) {
            runCatching { conn.close() }
            if (e is SMBApiException || e.javaClass.simpleName.contains("Auth", true)) {
                throw SmbAuthException(credKey, e)
            }
            throw IOException("Sign-in to $host failed: ${e.message}", e)
        } finally {
            pwd?.fill('\u0000')
        }
    }

    @Synchronized
    private fun drop(host: String) {
        val cacheKey = canonicalCacheKey(host)
        shares.keys.filter { it.startsWith("$cacheKey/") }.forEach { runCatching { shares.remove(it)?.close() } }
        val s = sessions.remove(cacheKey)
        val conn = runCatching { s?.connection }.getOrNull()
        runCatching { s?.close() }
        runCatching { conn?.close(true) }
    }

    @Synchronized
    override fun disconnect(key: String) = drop(key)

    @Synchronized
    private fun share(p: SmbPath): DiskShare {
        val hostKey = canonicalCacheKey(p.host)
        val key = "$hostKey/${p.share}"
        shares[key]?.let { if (it.isConnected) return it }
        val s = session(p.host)
        try {
            val d = s.connectShare(p.share) as DiskShare
            shares[key] = d
            return d
        } catch (e: SMBApiException) {
            throw IOException("Can't open share \"${p.share}\": ${e.status.name.removePrefix("STATUS_").lowercase().replace('_', ' ')}", e)
        }
    }

    private fun <T> withShare(path: String, block: (DiskShare, SmbPath) -> T): T {
        val p = FsPath.parseSmb(path)
        require(p.share != null) { "No share in $path" }
        val hostKey = canonicalCacheKey(p.host)
        fun retryReconnect(): T {
            drop(hostKey)
            return try {
                block(share(p), p)
            } catch (e2: SMBApiException) {
                throw IOException(describe(e2), e2)
            } catch (e2: SMBRuntimeException) {
                throw IOException(e2.cause?.message ?: e2.message ?: "SMB transport error", e2)
            }
        }
        val hadCached = synchronized(this) {
            shares.containsKey("$hostKey/${p.share}") || sessions.containsKey(hostKey)
        }
        try {
            return block(share(p), p)
        } catch (e: SmbAuthException) {
            throw e
        } catch (e: NonRetryableSmbException) {
            throw e
        } catch (e: SMBApiException) {
            throw IOException(describe(e), e)
        } catch (e: SMBRuntimeException) {
            // smbj wraps TransportException / Broken pipe in SMBRuntimeException.
            if (!hadCached) {
                throw IOException(e.cause?.message ?: e.message ?: "SMB transport error", e)
            }
            return retryReconnect()
        } catch (e: IOException) {
            // Connection may have gone stale: reconnect once if we reused a cached session/share.
            if (!hadCached) throw e
            return retryReconnect()
        }
    }

    private fun describe(e: SMBApiException) =
        e.status.name.removePrefix("STATUS_").lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }

    private fun listShares(host: String): List<FileEntry> {
        val s = session(host)
        try {
            val svc = serverServiceFactory(s)
            return svc.shares1
                .filter { (it.type and 0xFFFF) == 0 && (it.type ushr 31) == 0 && !it.netName.endsWith("$") && FsPath.isSafeName(it.netName) && !it.netName.contains('\\') }
                .map { FileEntry("smb://$host/${it.netName}", it.netName, true, isShare = true, isHidden = false) }
        } catch (e: SMBApiException) {
            throw IOException("Couldn't list shares on $host: ${describe(e)}. Enter a share name, e.g. smb://$host/share", e)
        } catch (e: Exception) {
            throw IOException("Couldn't list shares on $host. Enter a share name, e.g. smb://$host/share", e)
        }
    }

    override fun list(path: String): List<FileEntry> {
        val p = FsPath.parseSmb(path)
        if (p.share == null) return listShares(p.host)
        return withShare(path) { sh, sp ->
            // Names come from the server: drop anything that could climb out of this folder when copied locally.
            sh.list(win(sp.rel)).filter { FsPath.isSafeName(it.fileName) && !it.fileName.contains('\\') }.map { info ->
                val attrs = info.fileAttributes
                val isLink = (attrs and FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value) != 0L
                val dir = !isLink && (attrs and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
                FileEntry(
                    path = FsPath.child(FsPath.normalize(path), info.fileName),
                    name = info.fileName, isDir = dir,
                    size = if (dir) 0 else info.endOfFile.coerceAtLeast(0L),
                    modified = info.lastWriteTime.toEpochMillis(),
                    isHidden = (attrs and FileAttributes.FILE_ATTRIBUTE_HIDDEN.value) != 0L,
                    isLink = isLink,
                )
            }
        }
    }

    override fun stat(path: String): FileEntry? {
        val p = FsPath.parseSmb(path)
        if (p.share == null) return FileEntry(path, p.host, true, isServer = true)
        if (p.rel.isEmpty()) return FileEntry(path, p.share, true, isShare = true)
        return withShare(path) { sh, sp ->
            val rel = win(sp.rel)
            if (!sh.fileExists(rel) && !sh.folderExists(rel)) null
            else {
                val info = sh.getFileInformation(rel)
                val attrs = info.basicInformation.fileAttributes
                val isLink = (attrs and FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value) != 0L
                val dir = !isLink && (attrs and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
                FileEntry(
                    path,
                    FsPath.name(path),
                    dir,
                    if (dir) 0 else info.standardInformation.endOfFile.coerceAtLeast(0L),
                    info.basicInformation.lastWriteTime.toEpochMillis(),
                    isLink = isLink,
                )
            }
        }
    }

    override fun mkdir(path: String) = withShare(path) { sh, sp ->
        if (!sh.folderExists(win(sp.rel))) sh.mkdir(win(sp.rel))
    }

    override fun createFile(path: String) = withShare(path) { sh, sp ->
        sh.openFile(
            win(sp.rel), EnumSet.of(AccessMask.GENERIC_WRITE), null, SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_CREATE, null,
        ).close()
    }

    override fun delete(path: String) {
        if (FsPath.parseSmb(path).rel.isEmpty()) throw IOException("Cannot delete SMB share root")
        withShare(path) { sh, sp ->
            deleteTree(sh, win(sp.rel), depth = 0)
        }
    }

    private fun deleteTree(sh: DiskShare, rel: String, depth: Int) {
        if (depth > FsPath.MAX_DEPTH) throw NonRetryableSmbException("Folder nesting is too deep to delete")
        sh.open(
            rel,
            EnumSet.of(AccessMask.FILE_READ_ATTRIBUTES, AccessMask.DELETE),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            EnumSet.of(SMB2CreateOptions.FILE_OPEN_REPARSE_POINT),
        ).use { entry ->
            val attrs = entry.fileInformation.basicInformation.fileAttributes
            val isLink = (attrs and FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value) != 0L
            val isDir = (attrs and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
            if (isLink || !isDir) {
                entry.deleteOnClose()
                return
            }
        }
        for (info in sh.list(rel)) {
            val name = info.fileName
            if (name == "." || name == "..") continue
            if (!FsPath.isSafeName(name) || name.contains('\\')) {
                throw NonRetryableSmbException("Unsafe name on SMB share")
            }
            val childRel = if (rel.isEmpty()) name else "$rel\\$name"
            deleteTree(sh, childRel, depth + 1)
        }
        sh.open(
            rel,
            EnumSet.of(AccessMask.DELETE),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            EnumSet.of(SMB2CreateOptions.FILE_OPEN_REPARSE_POINT, SMB2CreateOptions.FILE_DIRECTORY_FILE),
        ).use { it.deleteOnClose() }
    }

    override fun rename(path: String, newName: String): String {
        if (!FsPath.isSafeName(newName)) throw IOException("Invalid name")
        val dst = FsPath.child(FsPath.parent(path)!!, newName)
        if (!move(path, dst)) throw IOException("Couldn't rename")
        return dst
    }

    override fun move(src: String, dstPath: String): Boolean {
        val a = FsPath.parseSmb(src)
        val b = FsPath.parseSmb(dstPath)
        if (!FsPath.isSmb(dstPath) || a.host != b.host || a.share != b.share || a.share == null || a.rel.isEmpty()) return false
        return withShare(src) { sh, sp ->
            val rel = win(sp.rel)
            if (sh.fileExists(win(b.rel)) || sh.folderExists(win(b.rel))) return@withShare false
            val dir = sh.folderExists(rel)
            val opts = if (dir) EnumSet.of(SMB2CreateOptions.FILE_DIRECTORY_FILE) else EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)
            sh.open(rel, EnumSet.of(AccessMask.DELETE), null, SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, opts).use {
                it.rename(win(b.rel))
            }
            true
        }
    }

    override fun openInput(path: String): InputStream {
        val p = FsPath.parseSmb(path)
        val f = withShare(path) { sh, _ ->
            sh.openFile(
                win(p.rel), EnumSet.of(AccessMask.GENERIC_READ), null, SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN, null,
            )
        }
        return object : FilterInputStream(f.inputStream.buffered(256 * 1024)) {
            override fun close() = try { super.close() } finally { runCatching { f.close() } }
        }
    }

    override fun openOutput(path: String): OutputStream {
        val p = FsPath.parseSmb(path)
        val f = withShare(path) { sh, _ ->
            sh.openFile(
                win(p.rel), EnumSet.of(AccessMask.GENERIC_WRITE), null, SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OVERWRITE_IF, null,
            )
        }
        return object : FilterOutputStream(f.outputStream.buffered(256 * 1024)) {
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            override fun close() = try { super.close() } finally { runCatching { f.close() } }
        }
    }
}
