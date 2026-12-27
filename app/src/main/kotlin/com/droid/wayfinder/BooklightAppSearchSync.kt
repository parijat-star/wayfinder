// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder

import android.app.appsearch.AppSearchBatchResult
import android.app.appsearch.AppSearchManager
import android.app.appsearch.AppSearchResult
import android.app.appsearch.AppSearchSchema
import android.app.appsearch.AppSearchSession
import android.app.appsearch.BatchResultCallback
import android.app.appsearch.GenericDocument
import android.app.appsearch.PackageIdentifier
import android.app.appsearch.PutDocumentsRequest
import android.app.appsearch.RemoveByDocumentIdRequest
import android.app.appsearch.SearchResult
import android.app.appsearch.SearchSpec
import android.app.appsearch.SetSchemaRequest
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import androidx.annotation.RequiresApi
import com.droid.wayfinder.data.AppShortcuts
import com.droid.wayfinder.data.BooklightAppSearch
import com.droid.wayfinder.data.BooklightIndexedDocument
import com.droid.wayfinder.data.DropboxAccountStore
import com.droid.wayfinder.data.FileInfo
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.OneDriveAccountStore
import com.droid.wayfinder.data.RecentFiles
import com.droid.wayfinder.data.RemoteUri
import com.droid.wayfinder.data.ServerStore
import com.droid.wayfinder.data.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/** Abstraction over Android's `AppSearchManager` so indexing can be verified headlessly on the JVM. */
interface BooklightSearchStore {
    suspend fun sync(
        documents: List<BooklightIndexedDocument>,
        allowedBooklightCerts: List<ByteArray>,
    ): Boolean

    suspend fun removeByIds(ids: Collection<String>): Boolean

    suspend fun clear(): Boolean
}

/** Thread-safe in-memory [BooklightSearchStore] used exclusively in unit/Robolectric tests. */
class InMemoryBooklightSearchStore : BooklightSearchStore {
    private val map = ConcurrentHashMap<String, BooklightIndexedDocument>()
    @Volatile var allowedCerts: List<ByteArray> = emptyList()
        private set

    val documents: Map<String, BooklightIndexedDocument>
        get() = Collections.unmodifiableMap(LinkedHashMap(map))

    override suspend fun sync(
        documents: List<BooklightIndexedDocument>,
        allowedBooklightCerts: List<ByteArray>,
    ): Boolean {
        allowedCerts = allowedBooklightCerts.map { it.copyOf() }
        val nextIds = documents.mapTo(HashSet()) { it.id }
        map.keys.retainAll(nextIds)
        for (doc in documents) {
            map[doc.id] = doc
        }
        return true
    }

    override suspend fun removeByIds(ids: Collection<String>): Boolean {
        for (id in ids) map.remove(id)
        return true
    }

    override suspend fun clear(): Boolean {
        map.clear()
        allowedCerts = emptyList()
        return true
    }
}

private object UnsupportedBooklightSearchStore : BooklightSearchStore {
    override suspend fun sync(
        documents: List<BooklightIndexedDocument>,
        allowedBooklightCerts: List<ByteArray>,
    ): Boolean = false

    override suspend fun removeByIds(ids: Collection<String>): Boolean = false

    override suspend fun clear(): Boolean = false
}

/**
 * Production Android 12+ (`API 31+`) `PlatformStorage` implementation backed by [AppSearchManager].
 *
 * Stores structured [BooklightIndexedDocument] records inside `system_server`'s central Icing index so
 * Booklight (`com.meridian11.books.booklight`) can query Wayfinder items via `GlobalSearchSession`
 * with sub-millisecond latency even when Wayfinder's process is not running.
 */
@RequiresApi(Build.VERSION_CODES.S)
class PlatformAppSearchStore(context: Context) : BooklightSearchStore {
    private val appContext = context.applicationContext ?: context
    private val mutex = Mutex()
    private val knownDocIds = HashSet<String>()
    private var hydratedKnownIds = false

    override suspend fun sync(
        documents: List<BooklightIndexedDocument>,
        allowedBooklightCerts: List<ByteArray>,
    ): Boolean = mutex.withLock {
        val manager = appContext.getSystemService(AppSearchManager::class.java) ?: return@withLock false
        val session = openSession(manager) ?: return@withLock false
        try {
            val schemaOk = setSchema(session, buildSetSchemaRequest(allowedBooklightCerts))
            if (!schemaOk) return@withLock false

            if (documents.isEmpty()) {
                val cleared = clearNamespace(session)
                if (cleared) {
                    knownDocIds.clear()
                    hydratedKnownIds = true
                }
                return@withLock cleared
            }

            if (!hydratedKnownIds) {
                val persistedIds = loadPersistedDocIds(session)
                if (persistedIds != null) {
                    knownDocIds.clear()
                    knownDocIds.addAll(persistedIds)
                    hydratedKnownIds = true
                } else {
                    // Fallback: wipe namespace before repopulating so stale docs from prior processes cannot survive.
                    if (!clearNamespace(session)) return@withLock false
                    knownDocIds.clear()
                    hydratedKnownIds = true
                }
            }

            val currentIds = documents.mapTo(HashSet()) { it.id }
            val staleIds = knownDocIds - currentIds
            if (staleIds.isNotEmpty()) {
                if (!removeChunks(session, staleIds)) return@withLock false
                knownDocIds.removeAll(staleIds)
            }

            val nowMs = System.currentTimeMillis()
            for (chunk in documents.chunked(PUT_BATCH_SIZE)) {
                val reqBuilder = PutDocumentsRequest.Builder()
                for (doc in chunk) {
                    reqBuilder.addGenericDocuments(toGenericDocument(doc, nowMs))
                }
                val batchOk = putBatch(session, reqBuilder.build())
                if (!batchOk) {
                    hydratedKnownIds = false
                    return@withLock false
                }
            }
            knownDocIds.clear()
            knownDocIds.addAll(currentIds)
            hydratedKnownIds = true
            true
        } finally {
            runCatching { session.close() }
        }
    }

    override suspend fun removeByIds(ids: Collection<String>): Boolean = mutex.withLock {
        if (ids.isEmpty()) return@withLock true
        val manager = appContext.getSystemService(AppSearchManager::class.java) ?: return@withLock false
        val session = openSession(manager) ?: return@withLock false
        try {
            val ok = removeChunks(session, ids)
            if (ok) knownDocIds.removeAll(ids.toSet())
            ok
        } finally {
            runCatching { session.close() }
        }
    }

    override suspend fun clear(): Boolean = mutex.withLock {
        val manager = appContext.getSystemService(AppSearchManager::class.java) ?: return@withLock false
        val session = openSession(manager) ?: return@withLock false
        try {
            // Revoke external package visibility and clear all indexed documents in our namespace.
            val schemaOk = setSchema(session, buildSetSchemaRequest(emptyList()))
            val clearOk = clearNamespace(session)
            if (clearOk) {
                knownDocIds.clear()
                hydratedKnownIds = true
            }
            schemaOk && clearOk
        } finally {
            runCatching { session.close() }
        }
    }

    private suspend fun loadPersistedDocIds(session: AppSearchSession): Set<String>? {
        val spec = SearchSpec.Builder()
            .addFilterNamespaces(BooklightAppSearch.NAMESPACE)
            .addFilterSchemas(BooklightAppSearch.SCHEMA_TYPE)
            .addProjection(BooklightAppSearch.SCHEMA_TYPE, emptyList())
            .setResultCountPerPage(PUT_BATCH_SIZE)
            .build()
        val searchResults = runCatching { session.search("", spec) }.getOrNull() ?: return null
        val ids = HashSet<String>()
        try {
            while (true) {
                val page = suspendCancellableCoroutine<List<SearchResult>?> { cont ->
                    searchResults.getNextPage(EXECUTOR) { result ->
                        if (cont.isActive) {
                            cont.resume(if (result.isSuccess) result.resultValue.orEmpty() else null)
                        }
                    }
                } ?: return null
                if (page.isEmpty()) break
                for (sr in page) {
                    val id = sr.genericDocument.id
                    if (id.isNotBlank()) ids += id
                }
            }
            return ids
        } finally {
            runCatching { searchResults.close() }
        }
    }

    private suspend fun openSession(manager: AppSearchManager): AppSearchSession? =
        suspendCancellableCoroutine { cont ->
            val searchCtx = AppSearchManager.SearchContext.Builder(BooklightAppSearch.DATABASE_NAME).build()
            manager.createSearchSession(searchCtx, EXECUTOR) { result: AppSearchResult<AppSearchSession> ->
                if (!cont.isActive) {
                    if (result.isSuccess) runCatching { result.resultValue?.close() }
                    return@createSearchSession
                }
                cont.resume(if (result.isSuccess) result.resultValue else null)
            }
        }

    private suspend fun setSchema(session: AppSearchSession, request: SetSchemaRequest): Boolean =
        suspendCancellableCoroutine { cont ->
            session.setSchema(request, EXECUTOR, EXECUTOR) { result ->
                if (cont.isActive) cont.resume(result.isSuccess)
            }
        }

    private suspend fun putBatch(session: AppSearchSession, request: PutDocumentsRequest): Boolean =
        suspendCancellableCoroutine { cont ->
            session.put(
                request,
                EXECUTOR,
                object : BatchResultCallback<String, Void> {
                    override fun onResult(result: AppSearchBatchResult<String, Void>) {
                        if (cont.isActive) cont.resume(result.isSuccess)
                    }

                    override fun onSystemError(throwable: Throwable?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
            )
        }

    private suspend fun removeChunks(session: AppSearchSession, ids: Collection<String>): Boolean {
        for (chunk in ids.chunked(PUT_BATCH_SIZE)) {
            val req = RemoveByDocumentIdRequest.Builder(BooklightAppSearch.NAMESPACE)
                .addIds(chunk)
                .build()
            val ok = suspendCancellableCoroutine<Boolean> { cont ->
                session.remove(
                    req,
                    EXECUTOR,
                    object : BatchResultCallback<String, Void> {
                        override fun onResult(result: AppSearchBatchResult<String, Void>) {
                            if (cont.isActive) {
                                val failureCodes = result.failures.values.map { it.resultCode }
                                cont.resume(isBenignRemoveBatchResult(result.isSuccess, failureCodes))
                            }
                        }

                        override fun onSystemError(throwable: Throwable?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    },
                )
            }
            if (!ok) return false
        }
        return true
    }

    private suspend fun clearNamespace(session: AppSearchSession): Boolean =
        suspendCancellableCoroutine { cont ->
            val spec = SearchSpec.Builder()
                .addFilterNamespaces(BooklightAppSearch.NAMESPACE)
                .build()
            session.remove("", spec, EXECUTOR) { result ->
                if (cont.isActive) cont.resume(result.isSuccess)
            }
        }

    companion object {
        private const val PUT_BATCH_SIZE = 250
        private val EXECUTOR = Executors.newSingleThreadExecutor { r ->
            Thread(r, "wayfinder-appsearch").apply { isDaemon = true }
        }

        internal fun isBenignRemoveBatchResult(
            isSuccess: Boolean,
            failureResultCodes: Collection<Int>,
        ): Boolean = isSuccess ||
            (failureResultCodes.isNotEmpty() && failureResultCodes.all { it == AppSearchResult.RESULT_NOT_FOUND })

        fun buildSchema(): AppSearchSchema {
            val exactTokenizer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                AppSearchSchema.StringPropertyConfig.TOKENIZER_TYPE_VERBATIM
            } else {
                AppSearchSchema.StringPropertyConfig.TOKENIZER_TYPE_PLAIN
            }
            return AppSearchSchema.Builder(BooklightAppSearch.SCHEMA_TYPE)
                .addProperty(
                    AppSearchSchema.StringPropertyConfig.Builder(BooklightAppSearch.PROP_NAME)
                        .setCardinality(AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL)
                        .setIndexingType(AppSearchSchema.StringPropertyConfig.INDEXING_TYPE_PREFIXES)
                        .setTokenizerType(AppSearchSchema.StringPropertyConfig.TOKENIZER_TYPE_PLAIN)
                        .build(),
                )
                .addProperty(
                    AppSearchSchema.StringPropertyConfig.Builder(BooklightAppSearch.PROP_SUBTITLE)
                        .setCardinality(AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL)
                        .setIndexingType(AppSearchSchema.StringPropertyConfig.INDEXING_TYPE_PREFIXES)
                        .setTokenizerType(AppSearchSchema.StringPropertyConfig.TOKENIZER_TYPE_PLAIN)
                        .build(),
                )
                .addProperty(
                    AppSearchSchema.StringPropertyConfig.Builder(BooklightAppSearch.PROP_KEYWORDS)
                        .setCardinality(AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL)
                        .setIndexingType(AppSearchSchema.StringPropertyConfig.INDEXING_TYPE_PREFIXES)
                        .setTokenizerType(AppSearchSchema.StringPropertyConfig.TOKENIZER_TYPE_PLAIN)
                        .build(),
                )
                .addProperty(
                    AppSearchSchema.StringPropertyConfig.Builder(BooklightAppSearch.PROP_SNIPPET)
                        .setCardinality(AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL)
                        .setIndexingType(AppSearchSchema.StringPropertyConfig.INDEXING_TYPE_PREFIXES)
                        .setTokenizerType(AppSearchSchema.StringPropertyConfig.TOKENIZER_TYPE_PLAIN)
                        .build(),
                )
                .addProperty(
                    AppSearchSchema.StringPropertyConfig.Builder(BooklightAppSearch.PROP_KIND)
                        .setCardinality(AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL)
                        .setIndexingType(AppSearchSchema.StringPropertyConfig.INDEXING_TYPE_EXACT_TERMS)
                        .setTokenizerType(exactTokenizer)
                        .build(),
                )
                .addProperty(
                    AppSearchSchema.StringPropertyConfig.Builder(BooklightAppSearch.PROP_MIME_TYPE)
                        .setCardinality(AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL)
                        .setIndexingType(AppSearchSchema.StringPropertyConfig.INDEXING_TYPE_EXACT_TERMS)
                        .setTokenizerType(exactTokenizer)
                        .build(),
                )
                .addProperty(
                    AppSearchSchema.BooleanPropertyConfig.Builder(BooklightAppSearch.PROP_IS_DIRECTORY)
                        .setCardinality(AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL)
                        .build(),
                )
                .addProperty(
                    AppSearchSchema.LongPropertyConfig.Builder(BooklightAppSearch.PROP_SIZE_BYTES)
                        .setCardinality(AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL)
                        .build(),
                )
                .addProperty(
                    AppSearchSchema.LongPropertyConfig.Builder(BooklightAppSearch.PROP_LAST_MODIFIED_MILLIS)
                        .setCardinality(AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL)
                        .build(),
                )
                .addProperty(
                    AppSearchSchema.StringPropertyConfig.Builder(BooklightAppSearch.PROP_LAUNCH_TOKEN)
                        .setCardinality(AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL)
                        .build(),
                )
                .addProperty(
                    AppSearchSchema.StringPropertyConfig.Builder(BooklightAppSearch.PROP_LOCAL_FALLBACK_PATH)
                        .setCardinality(AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL)
                        .build(),
                )
                .build()
        }

        fun buildSetSchemaRequest(allowedBooklightCerts: List<ByteArray>): SetSchemaRequest {
            val builder = SetSchemaRequest.Builder()
                .addSchemas(buildSchema())
                .setVersion(BooklightAppSearch.SCHEMA_VERSION)
                .setForceOverride(true)
                .setSchemaTypeDisplayedBySystem(BooklightAppSearch.SCHEMA_TYPE, false)

            for (cert in allowedBooklightCerts) {
                if (cert.size == 32) {
                    builder.setSchemaTypeVisibilityForPackage(
                        BooklightAppSearch.SCHEMA_TYPE,
                        true,
                        PackageIdentifier(BooklightAppSearch.BOOKLIGHT_PACKAGE, cert),
                    )
                }
            }
            return builder.build()
        }

        fun toGenericDocument(doc: BooklightIndexedDocument, nowMs: Long = System.currentTimeMillis()): GenericDocument {
            val createdMs = if (doc.lastModifiedMillis > 0L) doc.lastModifiedMillis else nowMs
            val builder = GenericDocument.Builder<GenericDocument.Builder<*>>(
                BooklightAppSearch.NAMESPACE,
                doc.id,
                BooklightAppSearch.SCHEMA_TYPE,
            )
                .setScore(doc.score)
                .setCreationTimestampMillis(createdMs)
                .setPropertyString(BooklightAppSearch.PROP_NAME, doc.name)
                .setPropertyString(BooklightAppSearch.PROP_SUBTITLE, doc.subtitle)
                .setPropertyString(BooklightAppSearch.PROP_KEYWORDS, doc.keywords)
                .setPropertyString(BooklightAppSearch.PROP_KIND, doc.kind)
                .setPropertyString(BooklightAppSearch.PROP_MIME_TYPE, doc.mimeType)
                .setPropertyBoolean(BooklightAppSearch.PROP_IS_DIRECTORY, doc.isDirectory)
                .setPropertyLong(BooklightAppSearch.PROP_SIZE_BYTES, doc.sizeBytes)
                .setPropertyLong(BooklightAppSearch.PROP_LAST_MODIFIED_MILLIS, doc.lastModifiedMillis)
                .setPropertyString(BooklightAppSearch.PROP_LAUNCH_TOKEN, doc.launchToken)

            if (!doc.snippet.isNullOrBlank()) {
                builder.setPropertyString(BooklightAppSearch.PROP_SNIPPET, doc.snippet)
            }
            if (!doc.localFallbackPath.isNullOrBlank()) {
                builder.setPropertyString(BooklightAppSearch.PROP_LOCAL_FALLBACK_PATH, doc.localFallbackPath)
            }
            return builder.build()
        }
    }
}

enum class BooklightCertStatus {
    NotInstalled,
    Trusted,
    UntrustedSigner,
}

data class BooklightResolvedLaunch(
    val path: String,
    val revealInFolder: Boolean,
)

/**
 * Android framework coordinator for Wayfinder's Booklight AppSearch integration:
 *  1. Verifies Booklight's (`com.meridian11.books.booklight`) SHA-256 signing certificate against an
 *     immutable hardcoded allowlist (strictly official Google Play release key in release builds;
 *     release key plus developer debug keys in debuggable builds).
 *  2. Maintains the private `docId -> targetPath` ledger (`booklight_appsearch.xml`) so cloud/network URIs
 *     never leave Wayfinder's private data directory.
 *  3. Authenticates incoming [BooklightAppSearch.ACTION_OPEN_APPSEARCH_ITEM] and Booklight XML command intents.
 */
object BooklightAppSearchSync {
    internal const val LEDGER_PREFS = "booklight_appsearch"
    internal const val KEY_LAUNCH_SECRET = "__launch_secret__"
    private val publishMutex = Mutex()
    private val secretLock = Any()
    private val secureRandom = SecureRandom()
    internal val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pendingDisableJob = AtomicReference<Job?>(null)

    @Volatile internal var storeFactoryOverride: ((Context) -> BooklightSearchStore)? = null
    @Volatile internal var debugBuildOverride: Boolean? = null
    @Volatile internal var sdkIntOverride: Int? = null
    @Volatile internal var packageCertDigestsOverride: ((Context, String) -> List<ByteArray>)? = null
    @Volatile private var defaultStore: BooklightSearchStore? = null

    /** True on Android 12+ (`API 31+`) where `PlatformStorage` AppSearch is available (or when a test store is injected). */
    fun isSupported(): Boolean =
        storeFactoryOverride != null || (sdkIntOverride ?: Build.VERSION.SDK_INT) >= Build.VERSION_CODES.S

    fun store(context: Context): BooklightSearchStore {
        storeFactoryOverride?.let { return it(context) }
        if (!isSupported()) return UnsupportedBooklightSearchStore
        defaultStore?.let { return it }
        return synchronized(this) {
            defaultStore ?: createDefaultStore(context).also { defaultStore = it }
        }
    }

    private fun createDefaultStore(context: Context): BooklightSearchStore =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PlatformAppSearchStore(context)
        } else {
            UnsupportedBooklightSearchStore
        }

    internal fun isDebuggableBuild(context: Context): Boolean =
        debugBuildOverride ?: ((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)

    /**
     * Returns the current per-enablement launch secret from [LEDGER_PREFS], or `null` when
     * Booklight search has been disabled / cleared (revoking all previously issued launch tokens).
     */
    internal fun currentLaunchSecret(context: Context): String? = synchronized(secretLock) {
        val appCtx = context.applicationContext ?: context
        val prefs = appCtx.getSharedPreferences(LEDGER_PREFS, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_LAUNCH_SECRET, null)
        existing?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
    }

    /** Returns the active per-enablement launch secret, generating and persisting a fresh one if absent. */
    internal fun getOrCreateLaunchSecret(context: Context): String = synchronized(secretLock) {
        currentLaunchSecret(context)?.let { return it }
        val bytes = ByteArray(32).also(secureRandom::nextBytes)
        val generated = toHex(bytes)
        val appCtx = context.applicationContext ?: context
        appCtx.getSharedPreferences(LEDGER_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAUNCH_SECRET, generated)
            .commit()
        generated
    }

    /**
     * Acquires (or creates) the active launch secret under [publishMutex] strictly while Booklight
     * search is enabled and the calling coroutine is active, waiting for any in-flight disable wipe first.
     */
    internal suspend fun getOrCreateLaunchSecretIfEnabled(context: Context): String? {
        pendingDisableJob.get()?.join()
        return publishMutex.withLock {
            currentCoroutineContext().ensureActive()
            if (!isSupported() || !Settings(context).booklightSearchEnabled) return@withLock null
            getOrCreateLaunchSecret(context)
        }
    }

    /** Extracts `(hasMultipleSigners, sha256Digests)` of the current APK signer(s) for [packageName]. */
    private fun inspectPackageCertInfo(context: Context, packageName: String): Pair<Boolean, List<ByteArray>> {
        packageCertDigestsOverride?.let { override ->
            return false to override(context, packageName)
        }
        val pm = context.packageManager
        val pkgInfo = runCatching {
            pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        }.getOrNull() ?: return false to emptyList()

        val signingInfo = pkgInfo.signingInfo ?: return false to emptyList()
        val hasMultipleSigners = signingInfo.hasMultipleSigners()
        // Strictly inspect current APK signers only (never fall back to rotated-away signingCertificateHistory).
        val rawSigs = signingInfo.apkContentsSigners?.toList().orEmpty()
        if (rawSigs.isEmpty()) return hasMultipleSigners to emptyList()

        val seenHex = LinkedHashSet<String>()
        val out = ArrayList<ByteArray>(rawSigs.size)
        for (sig in rawSigs) {
            val bytes = runCatching { sig.toByteArray() }.getOrNull() ?: continue
            if (bytes.isEmpty()) continue
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val hex = toHex(digest)
            if (seenHex.add(hex)) {
                out += digest
            }
        }
        return hasMultipleSigners to out
    }

    /** Extracts 32-byte SHA-256 digests of all active signing certificates on an installed Booklight APK. */
    fun inspectInstalledBooklightCerts(context: Context): List<ByteArray> =
        inspectPackageCertInfo(context, BooklightAppSearch.BOOKLIGHT_PACKAGE).second

    fun isBooklightInstalled(context: Context): Boolean =
        inspectInstalledBooklightCerts(context).isNotEmpty()

    /**
     * Evaluates the installed Booklight package against Wayfinder's immutable hardcoded certificate allowlist:
     *  - Release Wayfinder builds strictly allow ONLY official Google Play Booklight.
     *  - Debuggable Wayfinder builds additionally allow Wayfinder's own local debug signing certificate.
     *  - When an unrecognized signer holds `com.meridian11.books.booklight`, returns [BooklightCertStatus.UntrustedSigner]
     *    with an empty visibility list to revoke all external AppSearch access.
     */
    fun resolveAuthorizedBooklightCerts(
        context: Context,
    ): Pair<BooklightCertStatus, List<ByteArray>> {
        val isDebug = isDebuggableBuild(context)
        val selfDebugHexes = if (isDebug) {
            inspectPackageCertInfo(context, context.packageName).second.map(::toHex)
        } else {
            emptyList()
        }
        val allowedHex = BooklightAppSearch.allowedBooklightCertHexes(
            isDebugBuild = isDebug,
            selfDebugCertHexes = selfDebugHexes,
        )
        val allowedBytes = allowedHex.mapNotNull(BooklightAppSearch::hexToSha256Bytes)

        val (hasMultipleSigners, installed) = inspectPackageCertInfo(context, BooklightAppSearch.BOOKLIGHT_PACKAGE)
        if (installed.isEmpty()) {
            return BooklightCertStatus.NotInstalled to allowedBytes
        }

        val installedHex = installed.map(::toHex)
        val trusted = if (hasMultipleSigners) {
            installedHex.all { it in allowedHex }
        } else {
            installedHex.any { it in allowedHex }
        }
        return if (trusted) {
            BooklightCertStatus.Trusted to allowedBytes
        } else {
            BooklightCertStatus.UntrustedSigner to emptyList()
        }
    }

    /**
     * Persists the private `docId -> targetPath` ledger synchronously (`commit()`) and synchronizes
     * [documents] into [store]. When Booklight search is disabled, the coroutine is cancelled, or
     * [launchSecret] has been cleared/rotated by [disableAndClear], aborts without touching disk.
     * When [BooklightCertStatus.UntrustedSigner] is detected, clears the ledger and AppSearch namespace.
     */
    suspend fun publishDocuments(
        context: Context,
        documents: List<BooklightIndexedDocument>,
        launchSecret: String? = null,
    ): Pair<Boolean, BooklightCertStatus> = publishMutex.withLock {
        currentCoroutineContext().ensureActive()
        if (!isSupported() || !Settings(context).booklightSearchEnabled) {
            return@withLock false to BooklightCertStatus.NotInstalled
        }
        val (certStatus, certs) = resolveAuthorizedBooklightCerts(context)
        if (certStatus == BooklightCertStatus.UntrustedSigner) {
            clearLedger(context)
            store(context).clear()
            return@withLock false to BooklightCertStatus.UntrustedSigner
        }
        currentCoroutineContext().ensureActive()
        val wroteLedger = synchronized(secretLock) {
            if (!Settings(context).booklightSearchEnabled) return@synchronized false
            val effectiveSecret = if (launchSecret != null) {
                if (currentLaunchSecret(context) != launchSecret) return@synchronized false
                launchSecret
            } else {
                getOrCreateLaunchSecret(context)
            }
            writeLedger(context, documents, effectiveSecret)
            true
        }
        if (!wroteLedger) {
            return@withLock false to BooklightCertStatus.NotInstalled
        }
        val ok = store(context).sync(documents, certs)
        ok to certStatus
    }

    /** Schedules [disableAndClear] on process-scoped [cleanupScope] and tracks it for rapid off/on ordering. */
    internal fun enqueueDisableAndClear(context: Context, onFinally: () -> Unit = {}): Job {
        val appCtx = context.applicationContext ?: context
        lateinit var job: Job
        job = cleanupScope.launch(start = CoroutineStart.LAZY) {
            try {
                disableAndClear(appCtx)
            } finally {
                pendingDisableJob.compareAndSet(job, null)
                onFinally()
            }
        }
        pendingDisableJob.set(job)
        job.start()
        return job
    }

    /** Wipes both the AppSearch `PlatformStorage` namespace and Wayfinder's private target ledger / launch secret. */
    suspend fun disableAndClear(context: Context): Boolean = publishMutex.withLock {
        clearLedger(context)
        runCatching {
            val appCtx = context.applicationContext ?: context
            appCtx.getSharedPreferences("settings", Context.MODE_PRIVATE)
                .edit()
                .remove("booklightTrustedCerts")
                .apply()
        }
        if (!isSupported()) return@withLock true
        store(context).clear()
    }

    private fun hasDirExclusionMarker(dirPath: String): Boolean {
        val p = runCatching { Paths.get(dirPath) }.getOrNull() ?: return false
        return runCatching {
            Files.exists(p.resolve(".nomedia"), LinkOption.NOFOLLOW_LINKS) ||
                Files.exists(p.resolve(".NOMEDIA"), LinkOption.NOFOLLOW_LINKS) ||
                Files.exists(p.resolve(".NoMedia"), LinkOption.NOFOLLOW_LINKS) ||
                Files.exists(p.resolve("pyvenv.cfg"), LinkOption.NOFOLLOW_LINKS)
        }.getOrDefault(false)
    }

    /**
     * Builds a memoized local-filesystem exclusion predicate for one Booklight index sync pass.
     *
     * Rejects files and folders inside any `.nomedia` or `pyvenv.cfg` directory tree, Cargo/Maven
     * `target/` build output directories, symlinks, non-existent/stale paths, Trash, private app
     * directories, and paths outside [allowedRoots].
     */
    internal fun createLocalExclusionFilter(
        context: Context,
        allowedRoots: Collection<String>,
        trashRoot: String? = null,
    ): (String) -> Boolean {
        val normalizedRoots = allowedRoots
            .asSequence()
            .filter { FsPath.isLocalFile(it) && !it.contains('\u0000') }
            .map(FsPath::normalize)
            .filter { it != "/" }
            .distinct()
            .sortedByDescending { it.length }
            .toList()
        val privateDirs = RecentFiles.privateAppDirs(context).map(FsPath::normalize)
        val normTrash = trashRoot?.takeIf { it.isNotBlank() }?.let(FsPath::normalize)
        val dirExcludedMemo = HashMap<String, Boolean>()

        fun isDirOrAncestorExcluded(dirPath: String, rootPath: String): Boolean {
            dirExcludedMemo[dirPath]?.let { return it }
            if (dirPath != rootPath && dirPath.contains('/')) {
                val parent = dirPath.substringBeforeLast('/').ifEmpty { "/" }
                if (parent.length >= rootPath.length && FsPath.isWithin(rootPath, parent) &&
                    isDirOrAncestorExcluded(parent, rootPath)
                ) {
                    dirExcludedMemo[dirPath] = true
                    return true
                }
            }
            val dirFile = File(dirPath)
            val excluded = (dirPath != rootPath && FileInfo.isSymlink(dirPath)) ||
                (normTrash != null && FsPath.isWithin(normTrash, dirPath)) ||
                (dirPath != rootPath && BooklightAppSearch.isTrashDirName(dirFile.name)) ||
                hasDirExclusionMarker(dirPath) ||
                (dirPath != rootPath && RecentFiles.isExcludedBuildDir(dirFile.name, dirFile.parentFile))
            dirExcludedMemo[dirPath] = excluded
            return excluded
        }

        return filter@{ rawPath ->
            if (!FsPath.isLocalFile(rawPath)) return@filter false
            val norm = FsPath.normalize(rawPath)
            if (privateDirs.any { FsPath.isWithin(it, norm) }) return@filter true
            if (normTrash != null && FsPath.isWithin(normTrash, norm)) return@filter true
            if (BooklightAppSearch.isTrashPath(norm)) return@filter true
            val matchedRoot = normalizedRoots.firstOrNull { FsPath.isWithin(it, norm) } ?: return@filter true
            if (FileInfo.isSymlink(norm)) return@filter true
            val nioPath = runCatching { Paths.get(norm) }.getOrNull() ?: return@filter true
            val attrs = runCatching {
                Files.readAttributes(nioPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            }.getOrNull() ?: return@filter true
            if (attrs.isSymbolicLink || (!attrs.isDirectory && !attrs.isRegularFile)) return@filter true
            val dirToCheck = if (attrs.isDirectory) norm else (FsPath.parent(norm) ?: matchedRoot)
            isDirOrAncestorExcluded(dirToCheck, matchedRoot)
        }
    }

    internal fun writeLedger(
        context: Context,
        documents: List<BooklightIndexedDocument>,
        launchSecret: String = getOrCreateLaunchSecret(context),
    ) {
        synchronized(secretLock) {
            val appCtx = context.applicationContext ?: context
            val prefs = appCtx.getSharedPreferences(LEDGER_PREFS, Context.MODE_PRIVATE)
            val editor = prefs.edit().clear()
            editor.putString(KEY_LAUNCH_SECRET, launchSecret)
            for (doc in documents) {
                editor.putString(doc.id, doc.targetPath)
            }
            editor.commit()
        }
    }

    internal fun readLedger(context: Context): Map<String, String> = synchronized(secretLock) {
        val appCtx = context.applicationContext ?: context
        val prefs = appCtx.getSharedPreferences(LEDGER_PREFS, Context.MODE_PRIVATE)
        val out = HashMap<String, String>()
        for ((k, v) in prefs.all) {
            if (k != KEY_LAUNCH_SECRET && v is String && k.isNotBlank() && v.isNotBlank()) {
                out[k] = v
            }
        }
        out
    }

    internal fun clearLedger(context: Context) {
        synchronized(secretLock) {
            val appCtx = context.applicationContext ?: context
            appCtx.getSharedPreferences(LEDGER_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    /** Builds the explicit launch [Intent] targeting [BooklightOpenActivity] when the user selects a Wayfinder item. */
    fun buildLaunchIntent(
        context: Context,
        documentId: String,
        launchToken: String,
        localFallbackPath: String? = null,
        revealInFolder: Boolean = true,
    ): Intent = Intent(BooklightAppSearch.ACTION_OPEN_APPSEARCH_ITEM)
        .setClass(context, BooklightOpenActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_ID, documentId)
        .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_TOKEN, launchToken)
        .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_REVEAL, revealInFolder)
        .apply {
            if (!localFallbackPath.isNullOrBlank()) {
                putExtra(BooklightAppSearch.EXTRA_APPSEARCH_LOCAL_PATH, localFallbackPath)
            }
        }

    /**
     * Authenticates and validates an incoming [BooklightAppSearch.ACTION_OPEN_APPSEARCH_ITEM] intent.
     * Supports both existing regular files and directories across local and active remote mounts.
     * Rejects all requests when Booklight search is disabled or its launch secret has been revoked.
     */
    fun resolveIncomingLaunch(
        context: Context,
        intent: Intent,
        primaryStorageRoot: String = runCatching { Environment.getExternalStorageDirectory().path }.getOrDefault("/storage/emulated/0"),
        allowedRootsOverride: List<String>? = null,
    ): BooklightResolvedLaunch? {
        if (intent.action != BooklightAppSearch.ACTION_OPEN_APPSEARCH_ITEM) return null
        if (!isSupported() || !Settings(context).booklightSearchEnabled) return null
        val secretKey = currentLaunchSecret(context) ?: return null
        val docId = runCatching { intent.getStringExtra(BooklightAppSearch.EXTRA_APPSEARCH_ID) }.getOrNull()
        val token = runCatching { intent.getStringExtra(BooklightAppSearch.EXTRA_APPSEARCH_TOKEN) }.getOrNull()
        val localFallback = runCatching { intent.getStringExtra(BooklightAppSearch.EXTRA_APPSEARCH_LOCAL_PATH) }.getOrNull()
        val reveal = runCatching { intent.getBooleanExtra(BooklightAppSearch.EXTRA_APPSEARCH_REVEAL, true) }.getOrDefault(true)

        val trashRoot = File(primaryStorageRoot, ".Wayfinder-Trash").path
        val allowedRoots = allowedRootsOverride ?: AppShortcutSync.allowedLocalStorageRoots(context, primaryStorageRoot)
        val ledger = readLedger(context)

        val resolvedPath = BooklightAppSearch.resolveTargetPath(
            secretKey = secretKey,
            documentId = docId,
            presentedToken = token,
            localFallbackPath = localFallback,
            ledger = ledger,
            trashRoot = trashRoot,
            isSafeLocalTarget = { path -> isSafeLocalFileOrDirectory(context, path, trashRoot, allowedRoots) },
            isValidRemoteTarget = { path -> isValidRemoteFileOrDirectory(context, path) },
        ) ?: return null

        return BooklightResolvedLaunch(path = resolvedPath, revealInFolder = reveal)
    }

    /** Resolves a Booklight 2.0 XML `<command>` target (`res/xml/booklight_commands.xml`) into a destination path. */
    fun resolveBooklightCommandPath(
        target: String?,
        primaryStorageRoot: String = runCatching { Environment.getExternalStorageDirectory().path }.getOrDefault("/storage/emulated/0"),
    ): String? = when (target?.trim()?.lowercase(Locale.ROOT)) {
        BooklightAppSearch.CMD_RECENTS -> FsPath.RECENTS_ROOT
        BooklightAppSearch.CMD_STARRED -> FsPath.STARRED_ROOT
        BooklightAppSearch.CMD_DOWNLOADS ->
            File(primaryStorageRoot, Environment.DIRECTORY_DOWNLOADS).path
        BooklightAppSearch.CMD_DOCUMENTS ->
            File(primaryStorageRoot, Environment.DIRECTORY_DOCUMENTS).path
        else -> null
    }

    internal fun isSafeLocalFileOrDirectory(
        context: Context,
        path: String,
        trashRoot: String? = null,
        allowedRoots: List<String> = AppShortcutSync.allowedLocalStorageRoots(context),
    ): Boolean {
        if (!AppShortcuts.isSafeLocalPathSyntax(path, trashRoot)) return false
        val norm = FsPath.normalize(path)
        if (BooklightAppSearch.isTrashPath(norm)) return false
        if (MainActivity.isPrivateAppPath(context, norm)) return false
        val matchedRoot = allowedRoots.firstOrNull { FsPath.isWithin(it, norm) } ?: return false
        if (AppShortcutSync.hasSymlinkSegment(matchedRoot, norm)) return false
        val file = File(norm)
        if (!runCatching { file.isFile || file.isDirectory }.getOrDefault(false)) return false
        val canonicalTarget = runCatching { file.canonicalPath }.getOrNull() ?: return false
        val canonicalRoot = runCatching { File(matchedRoot).canonicalPath }.getOrNull() ?: return false
        if (!FsPath.isWithin(canonicalRoot, canonicalTarget)) return false
        if (MainActivity.isPrivateAppPath(context, canonicalTarget)) return false
        if (BooklightAppSearch.isTrashPath(canonicalTarget)) return false
        if (trashRoot != null) {
            val canonicalTrash = runCatching { File(trashRoot).canonicalPath }.getOrDefault(trashRoot)
            if (FsPath.isWithin(canonicalTrash, canonicalTarget)) return false
        }
        // Reject paths inside .nomedia / pyvenv.cfg or excluded build directories up to the storage root.
        val isDir = runCatching { file.isDirectory }.getOrDefault(false)
        var cur: String? = if (isDir) canonicalTarget else FsPath.parent(canonicalTarget)
        while (cur != null && cur.length >= canonicalRoot.length && FsPath.isWithin(canonicalRoot, cur)) {
            if (hasDirExclusionMarker(cur)) return false
            val curFile = File(cur)
            if (cur != canonicalRoot && RecentFiles.isExcludedBuildDir(curFile.name, curFile.parentFile)) return false
            if (cur == canonicalRoot) break
            cur = FsPath.parent(cur)
        }
        return true
    }

    internal fun isValidRemoteFileOrDirectory(context: Context, path: String): Boolean {
        val norm = FsPath.normalize(path)
        if (!FsPath.isRemote(norm) || norm.contains('\u0000') || FsPath.isVirtual(norm) || FsPath.isZip(norm)) {
            return false
        }
        return when {
            FsPath.isSaf(norm) -> Settings(context).safMounts.any { FsPath.isWithin(it.path, norm) }
            FsPath.isOneDrive(norm) -> {
                val accountId = norm.removePrefix("${RemoteUri.ONEDRIVE_SCHEME}://").substringBefore('/')
                accountId.isNotBlank() && OneDriveAccountStore(context).getAccount(accountId) != null
            }
            FsPath.isDropbox(norm) -> {
                val accountId = norm.removePrefix("${RemoteUri.DROPBOX_SCHEME}://").substringBefore('/')
                accountId.isNotBlank() && DropboxAccountStore(context).getAccount(accountId) != null
            }
            FsPath.isGdrive(norm) -> {
                val email = norm.removePrefix("${RemoteUri.GDRIVE_SCHEME}://").substringBefore('/')
                email.isNotBlank() && email.contains('@')
            }
            FsPath.isDoc(norm) -> norm.removePrefix("${RemoteUri.DOC_SCHEME}://").contains('/')
            RemoteUri.protocolOf(norm) != null -> {
                val credKey = RemoteUri.credKeyOf(norm)
                credKey != null && ServerStore(context).saved().any { it.key == credKey && it.mounted }
            }
            else -> false
        }
    }

    private fun toHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            append("0123456789abcdef"[v ushr 4])
            append("0123456789abcdef"[v and 0x0F])
        }
    }
}
