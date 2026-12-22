// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.net.Uri
import com.droid.wayfinder.BuildConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Active PKCE code-paste session when signing in via Dropbox's no-redirect flow (`redirect_uri` omitted),
 * allowing sign-in from any browser or secondary device without registering a redirect URI.
 */
data class DropboxCodeSession(
    val appKey: String,
    val authorizeUrl: String,
    val codeVerifier: String,
)

internal data class DropboxAuthResult(
    val account: DropboxAccount,
    val migratedFromAccountId: String? = null,
)

private data class DropboxTokenExchange(
    val tokens: DropboxTokens,
    val accountId: String,
)

private data class DropboxProfile(
    val dropboxAccountId: String,
    val email: String,
    val displayName: String,
    val accountType: String,
    val rootNamespaceId: String,
    val teamName: String,
    val teamId: String,
)

internal data class DropboxRedirectResult(
    val code: String?,
    val state: String?,
    val error: String?,
    val errorDescription: String?,
)

/**
 * In-memory handoff channel between [com.droid.wayfinder.DropboxOAuthCallbackActivity] and
 * [DropboxAuthManager.authorizeViaRedirect]. Only accepts a callback when an interactive sign-in
 * coroutine is actively awaiting one, and never persists callback query parameters to disk.
 */
internal object DropboxOAuthCallbackBus {
    private class PendingRedirect(
        val expectedState: String,
        val expectedScheme: String,
        val deferred: CompletableDeferred<DropboxRedirectResult>,
    )

    private val pending = AtomicReference<PendingRedirect?>(null)

    fun register(
        deferred: CompletableDeferred<DropboxRedirectResult>,
        expectedState: String,
        expectedScheme: String = DropboxAuthManager.REDIRECT_SCHEME,
    ) {
        pending.getAndSet(PendingRedirect(expectedState, expectedScheme, deferred))?.deferred?.cancel()
    }

    fun unregister(deferred: CompletableDeferred<DropboxRedirectResult>) {
        while (true) {
            val current = pending.get() ?: return
            if (current.deferred !== deferred) return
            if (pending.compareAndSet(current, null)) return
        }
    }

    fun deliver(
        uri: Uri?,
        expectedScheme: String = DropboxAuthManager.REDIRECT_SCHEME,
    ): Boolean {
        if (uri == null) return false
        if (!uri.scheme.equals(expectedScheme, ignoreCase = true) ||
            !uri.host.equals(DropboxAuthManager.REDIRECT_HOST, ignoreCase = true)
        ) {
            return false
        }
        val entry = pending.get() ?: return false
        if (!uri.scheme.equals(entry.expectedScheme, ignoreCase = true)) return false
        val returnedState = uri.getQueryParameter("state")?.take(512).orEmpty()
        if (entry.expectedState.isEmpty() || returnedState.isEmpty() ||
            !MessageDigest.isEqual(
                entry.expectedState.toByteArray(Charsets.UTF_8),
                returnedState.toByteArray(Charsets.UTF_8),
            )
        ) {
            return false
        }
        if (!pending.compareAndSet(entry, null)) return false
        return entry.deferred.complete(
            DropboxRedirectResult(
                code = uri.getQueryParameter("code")?.take(1024),
                state = returnedState,
                error = uri.getQueryParameter("error")?.take(256),
                errorDescription = uri.getQueryParameter("error_description")?.take(512),
            ),
        )
    }
}

/**
 * Dropbox OAuth 2.0 public-client manager supporting:
 * 1. **System Browser Redirect + PKCE (`S256`)** (`<packageName>.dropbox://oauth` with `token_access_type=offline`)
 * 2. **No-Redirect PKCE Code Copy/Paste** (`redirect_uri` omitted — works on any device or custom App Key with zero redirect setup)
 * 3. **Single-flight automatic `refresh_token` access-token renewal** per connected account
 */
class DropboxAuthManager(
    private val store: DropboxAccountStore,
    private val authorizeBaseUrl: String = DEFAULT_AUTHORIZE_URL,
    private val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    clientOverride: OkHttpClient? = null,
    val redirectScheme: String = REDIRECT_SCHEME,
) {
    val redirectUri: String
        get() = "$redirectScheme://$REDIRECT_HOST"
    private val http: OkHttpClient = clientOverride ?: OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val refreshLocks = ConcurrentHashMap<String, Any>()

    companion object {
        const val DEFAULT_AUTHORIZE_URL = "https://www.dropbox.com/oauth2/authorize"
        const val DEFAULT_API_BASE_URL = "https://api.dropboxapi.com"
        const val DEFAULT_CONTENT_BASE_URL = "https://content.dropboxapi.com"
        const val BUNDLED_PUBLIC_APP_KEY = BuildConfig.DROPBOX_APP_KEY
        const val REDIRECT_SCHEME = "${BuildConfig.APPLICATION_ID}.dropbox"
        const val REDIRECT_HOST = "oauth"
        const val REDIRECT_URI = "$REDIRECT_SCHEME://$REDIRECT_HOST"

        fun redirectScheme(packageName: String): String = "$packageName.dropbox"

        fun redirectUri(packageName: String): String = "${redirectScheme(packageName)}://$REDIRECT_HOST"
        const val SCOPES = "files.metadata.read files.content.read files.content.write account_info.read"
        const val APP_CONSOLE_URL = "https://www.dropbox.com/developers/apps"

        private val APP_KEY_REGEX = Regex("^[A-Za-z0-9_-]{8,64}$")
        private val AUTH_CODE_REGEX = Regex("^[\\x21-\\x7E]{8,1024}$")

        fun isValidAppKey(appKey: String): Boolean = APP_KEY_REGEX.matches(appKey.trim())

        fun isValidAuthorizationCode(code: String): Boolean = AUTH_CODE_REGEX.matches(code.trim())
    }

    fun effectiveAppKey(explicit: String? = null): String =
        explicit?.trim()?.takeIf { it.isNotEmpty() }
            ?: store.defaultAppKey.takeIf { it.isNotEmpty() }
            ?: BUNDLED_PUBLIC_APP_KEY

    /**
     * Runs an interactive browser OAuth 2.0 Authorization Code + PKCE (`S256`) flow using [REDIRECT_URI],
     * verifies the returned `state` token in constant time, exchanges the code for offline tokens, and
     * fetches the account's Dropbox profile, namespace info, and storage quota.
     */
    suspend fun authorizeViaRedirect(
        appKeyInput: String,
        aliasLabel: String = "",
        timeoutMillis: Long = 180_000L,
        reauthAccountId: String? = null,
        forceReapprove: Boolean = false,
        onLaunchBrowser: (String) -> Unit,
    ): DropboxAccount = authorizeViaRedirectResult(
        appKeyInput = appKeyInput,
        aliasLabel = aliasLabel,
        timeoutMillis = timeoutMillis,
        reauthAccountId = reauthAccountId,
        forceReapprove = forceReapprove,
        onLaunchBrowser = onLaunchBrowser,
    ).account

    internal suspend fun authorizeViaRedirectResult(
        appKeyInput: String,
        aliasLabel: String = "",
        timeoutMillis: Long = 180_000L,
        reauthAccountId: String? = null,
        forceReapprove: Boolean = false,
        onLaunchBrowser: (String) -> Unit,
    ): DropboxAuthResult {
        val appKey = effectiveAppKey(appKeyInput)
        if (!isValidAppKey(appKey)) {
            throw IOException("Please enter a valid Dropbox App Key.")
        }
        store.defaultAppKey = appKey

        val verifier = OneDriveAuthManager.generateCodeVerifier()
        val challenge = OneDriveAuthManager.computeCodeChallengeS256(verifier)
        val expectedState = OneDriveAuthManager.generateStateToken()
        val clampedTimeoutMs = timeoutMillis.coerceIn(5_000L, 300_000L)

        val deferred = CompletableDeferred<DropboxRedirectResult>()
        DropboxOAuthCallbackBus.register(deferred, expectedState, redirectScheme)
        val authCode = try {
            val authorizeUrlBuilder = authorizeBaseUrl.toHttpUrl().newBuilder()
                .addQueryParameter("client_id", appKey)
                .addQueryParameter("response_type", "code")
                .addQueryParameter("redirect_uri", redirectUri)
                .addQueryParameter("scope", SCOPES)
                .addQueryParameter("token_access_type", "offline")
                .addQueryParameter("state", expectedState)
                .addQueryParameter("code_challenge", challenge)
                .addQueryParameter("code_challenge_method", "S256")
            if (forceReapprove) {
                authorizeUrlBuilder.addQueryParameter("force_reapprove", "true")
            }
            val authorizeUrl = authorizeUrlBuilder.build().toString()

            onLaunchBrowser(authorizeUrl)

            val callback = withTimeoutOrNull(clampedTimeoutMs) { deferred.await() }
                ?: throw IOException("Timed out waiting for Dropbox sign-in in browser.")

            val returnedState = callback.state.orEmpty()
            val stateValid = MessageDigest.isEqual(
                expectedState.toByteArray(Charsets.UTF_8),
                returnedState.toByteArray(Charsets.UTF_8),
            )
            if (!stateValid) {
                throw IOException("OAuth state mismatch (possible CSRF or stale browser tab).")
            }
            if (!callback.error.isNullOrBlank()) {
                val detail = callback.errorDescription?.takeIf { it.isNotBlank() } ?: callback.error
                throw IOException("Dropbox sign-in failed: ${appendUserLimitHint(appKey, detail)}")
            }
            val code = callback.code?.trim().orEmpty()
            if (code.isEmpty()) {
                throw IOException("No authorization code was returned from Dropbox.")
            }
            code
        } finally {
            DropboxOAuthCallbackBus.unregister(deferred)
        }

        val exchange = withContext(Dispatchers.IO) {
            exchangeAuthorizationCode(
                appKey = appKey,
                code = authCode,
                redirectUri = redirectUri,
                codeVerifier = verifier,
            )
        }
        return withContext(Dispatchers.IO) {
            fetchProfileAndPersist(appKey, aliasLabel, exchange, reauthAccountId)
        }
    }

    /**
     * Starts a no-redirect PKCE sign-in session (`redirect_uri` and `state` omitted per Dropbox's
     * manual-code OAuth specification) so the user can approve in any browser and paste the code.
     */
    fun startCodePasteSession(appKeyInput: String, forceReapprove: Boolean = false): DropboxCodeSession {
        val appKey = effectiveAppKey(appKeyInput)
        if (!isValidAppKey(appKey)) {
            throw IOException("Please enter a valid Dropbox App Key.")
        }
        store.defaultAppKey = appKey

        val verifier = OneDriveAuthManager.generateCodeVerifier()
        val challenge = OneDriveAuthManager.computeCodeChallengeS256(verifier)
        // Note: Dropbox rejects `state` when `redirect_uri` is omitted; PKCE `code_verifier` binds the session.
        val authorizeUrlBuilder = authorizeBaseUrl.toHttpUrl().newBuilder()
            .addQueryParameter("client_id", appKey)
            .addQueryParameter("response_type", "code")
            .addQueryParameter("scope", SCOPES)
            .addQueryParameter("token_access_type", "offline")
            .addQueryParameter("code_challenge", challenge)
            .addQueryParameter("code_challenge_method", "S256")
        if (forceReapprove) {
            authorizeUrlBuilder.addQueryParameter("force_reapprove", "true")
        }
        val authorizeUrl = authorizeUrlBuilder.build().toString()

        return DropboxCodeSession(
            appKey = appKey,
            authorizeUrl = authorizeUrl,
            codeVerifier = verifier,
        )
    }

    /** Exchanges a user-pasted authorization code from [session] for offline tokens and saves the account. */
    suspend fun completeCodePasteSignIn(
        session: DropboxCodeSession,
        pastedCode: String,
        aliasLabel: String = "",
        reauthAccountId: String? = null,
    ): DropboxAccount = completeCodePasteSignInResult(
        session = session,
        pastedCode = pastedCode,
        aliasLabel = aliasLabel,
        reauthAccountId = reauthAccountId,
    ).account

    internal suspend fun completeCodePasteSignInResult(
        session: DropboxCodeSession,
        pastedCode: String,
        aliasLabel: String = "",
        reauthAccountId: String? = null,
    ): DropboxAuthResult = withContext(Dispatchers.IO) {
        val trimmedCode = pastedCode.trim()
        if (!isValidAuthorizationCode(trimmedCode)) {
            throw IOException("Please paste the valid authorization code displayed by Dropbox.")
        }
        val exchange = exchangeAuthorizationCode(
            appKey = session.appKey,
            code = trimmedCode,
            redirectUri = null,
            codeVerifier = session.codeVerifier,
        )
        fetchProfileAndPersist(session.appKey, aliasLabel, exchange, reauthAccountId)
    }

    /**
     * Returns a valid Bearer `access_token` for [accountId], refreshing single-flight via `refresh_token`
     * when expired or within 60 seconds of expiration.
     */
    fun validAccessToken(accountId: String): String {
        val key = DropboxAccountStore.sanitizeAccountKey(accountId)
        val fast = store.getTokens(key)
        if (fast != null && fast.accessToken.isNotBlank() && clockMillis() + 60_000L < fast.expiresAtMillis) {
            return fast.accessToken
        }

        val lock = refreshLocks.getOrPut(key) { Any() }
        synchronized(lock) {
            val acc = store.getAccount(key)
            val current = store.getTokens(key)
                ?: throw RemoteAuthException(
                    "${RemoteUri.DROPBOX_SCHEME}://$key",
                    IOException("Not signed in to Dropbox. Please sign in again."),
                )
            if (current.accessToken.isNotBlank() && clockMillis() + 60_000L < current.expiresAtMillis) {
                return current.accessToken
            }
            if (current.refreshToken.isBlank()) {
                throw RemoteAuthException(
                    "${RemoteUri.DROPBOX_SCHEME}://$key",
                    IOException("Dropbox session expired. Please sign in again."),
                )
            }
            val appKey = effectiveAppKey(acc?.appKey)
            if (!isValidAppKey(appKey)) {
                throw RemoteAuthException(
                    "${RemoteUri.DROPBOX_SCHEME}://$key",
                    IOException("Missing Dropbox App Key."),
                )
            }

            val form = FormBody.Builder()
                .add("client_id", appKey)
                .add("grant_type", "refresh_token")
                .add("refresh_token", current.refreshToken)
                .build()
            val req = Request.Builder()
                .url("${apiBaseUrl.trimEnd('/')}/oauth2/token")
                .post(form)
                .header("Accept", "application/json")
                .build()

            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    if (resp.code == 400 || resp.code == 401) {
                        throw RemoteAuthException(
                            "${RemoteUri.DROPBOX_SCHEME}://$key",
                            IOException("Dropbox authorization expired: ${extractOAuthError(raw)}"),
                        )
                    }
                    throw IOException("Couldn't refresh Dropbox token (HTTP ${resp.code}): ${extractOAuthError(raw)}")
                }
                val refreshed = parseTokenResponse(raw, fallbackRefreshToken = current.refreshToken)
                store.updateTokens(key, refreshed.tokens)
                return refreshed.tokens.accessToken
            }
        }
    }

    fun invalidateAccessToken(accountId: String) {
        store.invalidateAccessToken(accountId)
    }

    /**
     * Migrates a legacy email/ID-keyed Dropbox account to a canonical `account_id`-derived key by
     * querying `/2/users/get_current_account` with that account's own token. Returns the migrated
     * [DropboxAccount] when the account key changed, or `null` if no migration occurred.
     */
    fun migrateLegacyAccount(accountId: String): DropboxAccount? {
        val oldKey = DropboxAccountStore.sanitizeAccountKey(accountId)
        if (!DropboxAccountStore.isValidAccountKey(oldKey)) return null
        val lock = refreshLocks.getOrPut(oldKey) { Any() }
        synchronized(lock) {
            val existing = store.getAccount(oldKey) ?: return null
            if (!existing.isLegacyKey) return null
            if (store.getTokens(oldKey) == null) return null
            val token = validAccessToken(oldKey)
            val profile = fetchCurrentAccount(token)
            if (profile.dropboxAccountId.isBlank()) return null
            val newKey = DropboxAccountStore.accountKeyForDropboxId(profile.dropboxAccountId)
            val updated = existing.copy(
                accountId = newKey,
                email = profile.email.ifBlank { existing.email },
                displayName = profile.displayName.ifBlank { existing.displayName },
                accountType = profile.accountType.ifBlank { existing.accountType },
                rootNamespaceId = profile.rootNamespaceId,
                dropboxAccountId = profile.dropboxAccountId,
                teamName = profile.teamName,
                teamId = profile.teamId,
            )
            val migrated = store.migrateAccountKey(oldKey, updated)
            return if (migrated) store.getAccount(newKey) else null
        }
    }

    /**
     * Refreshes profile metadata (including email, display name, team workspace, and team root
     * namespace) and `/2/users/get_space_usage` quota for [accountId]. If [accountId] is a legacy
     * record, performs token-verified migration to its canonical `account_id`-derived key and
     * returns the migrated [DropboxAccount].
     */
    fun refreshAccountQuota(accountId: String): DropboxAccount? {
        var activeKey = DropboxAccountStore.sanitizeAccountKey(accountId)
        val token = validAccessToken(activeKey)

        val profile = runCatching { fetchCurrentAccount(token) }.getOrNull()
        if (profile != null) {
            val lock = refreshLocks.getOrPut(activeKey) { Any() }
            synchronized(lock) {
                val existing = store.getAccount(activeKey)
                if (existing == null && profile.dropboxAccountId.isNotBlank()) {
                    // Another thread may have finished migrating this legacy record mid-refresh.
                    val canonicalKey = DropboxAccountStore.accountKeyForDropboxId(profile.dropboxAccountId)
                    if (store.getAccount(canonicalKey) != null) {
                        activeKey = canonicalKey
                    }
                }
                val current = if (existing != null) existing else store.getAccount(activeKey)
                if (current != null && current.isLegacyKey && profile.dropboxAccountId.isNotBlank()) {
                    val newKey = DropboxAccountStore.accountKeyForDropboxId(profile.dropboxAccountId)
                    val migrated = store.migrateAccountKey(
                        activeKey,
                        current.copy(
                            accountId = newKey,
                            email = profile.email.ifBlank { current.email },
                            displayName = profile.displayName.ifBlank { current.displayName },
                            accountType = profile.accountType.ifBlank { current.accountType },
                            rootNamespaceId = profile.rootNamespaceId,
                            dropboxAccountId = profile.dropboxAccountId,
                            teamName = profile.teamName,
                            teamId = profile.teamId,
                        ),
                    )
                    if (migrated) {
                        activeKey = newKey
                    }
                } else {
                    store.updateQuota(
                        accountId = activeKey,
                        accountType = profile.accountType,
                        rootNamespaceId = profile.rootNamespaceId,
                        used = -1L,
                        total = -1L,
                        email = profile.email,
                        displayName = profile.displayName,
                        teamName = profile.teamName,
                        teamId = profile.teamId,
                        dropboxAccountId = profile.dropboxAccountId,
                    )
                }
            }
        }

        val spaceReq = Request.Builder()
            .url("${apiBaseUrl.trimEnd('/')}/2/users/get_space_usage")
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .post("null".toRequestBody(jsonMedia))
            .build()
        http.newCall(spaceReq).execute().use { resp ->
            if (!resp.isSuccessful) return store.getAccount(activeKey)
            val body = resp.body?.string() ?: return store.getAccount(activeKey)
            val json = JSONObject(body)
            val (used, total) = parseSpaceUsage(json)
            store.updateQuota(
                accountId = activeKey,
                accountType = profile?.accountType,
                rootNamespaceId = profile?.rootNamespaceId,
                used = used,
                total = total,
            )
        }
        return store.getAccount(activeKey)
    }

    private fun exchangeAuthorizationCode(
        appKey: String,
        code: String,
        redirectUri: String?,
        codeVerifier: String,
    ): DropboxTokenExchange {
        val formBuilder = FormBody.Builder()
            .add("client_id", appKey)
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("code_verifier", codeVerifier)
        if (!redirectUri.isNullOrBlank()) {
            formBuilder.add("redirect_uri", redirectUri)
        }
        val req = Request.Builder()
            .url("${apiBaseUrl.trimEnd('/')}/oauth2/token")
            .post(formBuilder.build())
            .header("Accept", "application/json")
            .build()

        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val detail = appendUserLimitHint(appKey, extractOAuthError(raw))
                throw IOException("Failed to exchange Dropbox authorization code (HTTP ${resp.code}): $detail")
            }
            return parseTokenResponse(raw)
        }
    }

    internal fun appendUserLimitHint(appKey: String, detail: String): String {
        val isUserLimit = detail.contains("user limit", ignoreCase = true) ||
            detail.contains("max_users", ignoreCase = true) ||
            detail.contains("additional users", ignoreCase = true) ||
            detail.contains("user_limit", ignoreCase = true)
        return if (BUNDLED_PUBLIC_APP_KEY.isNotEmpty() && appKey == BUNDLED_PUBLIC_APP_KEY && isUserLimit) {
            "$detail (Tip: expand \"Advanced: Custom Dropbox App Key\" to connect with your own free key.)"
        } else {
            detail
        }
    }

    private fun parseTokenResponse(raw: String, fallbackRefreshToken: String = ""): DropboxTokenExchange {
        val json = JSONObject(raw)
        val access = json.optString("access_token")
        if (access.isBlank()) throw IOException("Dropbox token response did not include an access_token")
        val refresh = json.optString("refresh_token").ifBlank { fallbackRefreshToken }
        val expiresInSec = json.optLong("expires_in", 14_400L).coerceAtLeast(60L)
        val accountId = json.optString("account_id").trim()
        return DropboxTokenExchange(
            tokens = DropboxTokens(
                accessToken = access,
                refreshToken = refresh,
                expiresAtMillis = clockMillis() + expiresInSec * 1000L,
            ),
            accountId = accountId,
        )
    }

    private fun fetchCurrentAccount(accessToken: String): DropboxProfile {
        val meReq = Request.Builder()
            .url("${apiBaseUrl.trimEnd('/')}/2/users/get_current_account")
            .header("Authorization", "Bearer $accessToken")
            .header("Accept", "application/json")
            .post("null".toRequestBody(jsonMedia))
            .build()
        http.newCall(meReq).execute().use { resp ->
            if (!resp.isSuccessful) {
                val errBody = resp.body?.string().orEmpty()
                throw IOException("Signed in, but couldn't read Dropbox account profile (HTTP ${resp.code}): ${extractOAuthError(errBody)}")
            }
            val json = JSONObject(resp.body?.string().orEmpty().ifBlank { "{}" })
            val team = json.optJSONObject("team")
            return DropboxProfile(
                dropboxAccountId = json.optString("account_id").trim(),
                email = json.optString("email").trim().takeIf { it.contains("@") }.orEmpty(),
                displayName = json.optJSONObject("name")?.optString("display_name")?.trim().orEmpty(),
                accountType = json.optJSONObject("account_type")?.optString(".tag", "basic")?.ifBlank { "basic" } ?: "basic",
                rootNamespaceId = parseTeamRootNamespace(json.optJSONObject("root_info")),
                teamName = team?.optString("name")?.trim().orEmpty(),
                teamId = team?.optString("id")?.trim().orEmpty(),
            )
        }
    }

    private fun fetchProfileAndPersist(
        appKey: String,
        aliasLabel: String,
        exchange: DropboxTokenExchange,
        reauthAccountId: String? = null,
    ): DropboxAuthResult {
        val tokens = exchange.tokens
        val profile = fetchCurrentAccount(tokens.accessToken)
        val rawDropboxAccountId = profile.dropboxAccountId.ifBlank { exchange.accountId }
        if (rawDropboxAccountId.isBlank()) {
            throw IOException("Signed in, but Dropbox did not return an account_id for this account.")
        }

        var quotaUsed = -1L
        var quotaTotal = -1L
        val spaceReq = Request.Builder()
            .url("${apiBaseUrl.trimEnd('/')}/2/users/get_space_usage")
            .header("Authorization", "Bearer ${tokens.accessToken}")
            .header("Accept", "application/json")
            .post("null".toRequestBody(jsonMedia))
            .build()
        runCatching {
            http.newCall(spaceReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    val json = JSONObject(resp.body?.string().orEmpty().ifBlank { "{}" })
                    val (used, total) = parseSpaceUsage(json)
                    quotaUsed = used
                    quotaTotal = total
                }
            }
        }

        val accountId = DropboxAccountStore.accountKeyForDropboxId(rawDropboxAccountId)
        val existingTarget = store.getAccount(accountId)
        // Never match or overwrite a legacy record by email during a brand-new sign-in. Only migrate
        // a specific legacy record when the user explicitly re-authenticated it and no existing
        // canonical record already owns the returned account_id.
        val reauthKey = reauthAccountId?.let(DropboxAccountStore::sanitizeAccountKey)
            ?.takeIf(DropboxAccountStore::isValidAccountKey)
        val legacyReauthAcc = reauthKey?.let { store.getAccount(it) }?.takeIf { it.isLegacyKey }
        val willMigrateLegacy = legacyReauthAcc != null &&
            legacyReauthAcc.accountId != accountId &&
            existingTarget == null &&
            legacyReauthAcc.email.isNotBlank() &&
            profile.email.isNotBlank() &&
            legacyReauthAcc.email.equals(profile.email, ignoreCase = true)
        val effectiveAlias = aliasLabel.trim()
            .ifBlank { existingTarget?.aliasLabel?.trim().orEmpty() }
            .ifBlank { if (willMigrateLegacy) legacyReauthAcc.aliasLabel.trim() else "" }
        val account = DropboxAccount(
            accountId = accountId,
            email = profile.email,
            displayName = profile.displayName,
            aliasLabel = effectiveAlias,
            accountType = profile.accountType,
            rootNamespaceId = profile.rootNamespaceId,
            quotaUsed = quotaUsed,
            quotaTotal = quotaTotal,
            appKey = appKey,
            dropboxAccountId = rawDropboxAccountId,
            teamName = profile.teamName,
            teamId = profile.teamId,
        )
        store.save(account, tokens)
        val migratedFrom = if (willMigrateLegacy && store.migrateAccountKey(legacyReauthAcc.accountId, account)) {
            legacyReauthAcc.accountId
        } else {
            null
        }
        return DropboxAuthResult(account = store.getAccount(accountId) ?: account, migratedFromAccountId = migratedFrom)
    }

    private fun parseTeamRootNamespace(rootInfo: JSONObject?): String {
        if (rootInfo == null) return ""
        val rootNs = rootInfo.optString("root_namespace_id").trim()
        val homeNs = rootInfo.optString("home_namespace_id").trim()
        val tag = rootInfo.optString(".tag")
        // Only pin Dropbox-API-Path-Root when the account operates in a distinct Team Space root.
        return if (rootNs.isNotEmpty() && (tag.equals("team", ignoreCase = true) || (homeNs.isNotEmpty() && rootNs != homeNs))) {
            rootNs
        } else {
            ""
        }
    }

    private fun parseSpaceUsage(json: JSONObject): Pair<Long, Long> {
        val topUsed = json.optLong("used", -1L)
        val alloc = json.optJSONObject("allocation") ?: return topUsed to -1L
        if (alloc.optString(".tag").equals("team", ignoreCase = true)) {
            val memberCap = alloc.optLong("user_within_team_space_allocated", 0L)
            if (memberCap > 0L) {
                val memberUsed = alloc.optLong("user_within_team_space_used_cached", topUsed)
                return memberUsed to memberCap
            }
            return alloc.optLong("used", topUsed) to alloc.optLong("allocated", -1L)
        }
        return topUsed to alloc.optLong("allocated", -1L)
    }

    private fun extractOAuthError(raw: String): String = runCatching {
        val j = JSONObject(raw)
        j.optString("error_description").takeIf { it.isNotBlank() }
            ?: j.optString("error_summary").takeIf { it.isNotBlank() }
            ?: j.optJSONObject("error")?.optString(".tag")?.takeIf { it.isNotBlank() }
            ?: j.optString("error").takeIf { it.isNotBlank() }
            ?: raw.take(180)
    }.getOrDefault(raw.take(180))
}
