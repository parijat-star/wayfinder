// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Connected Dropbox account metadata (Personal Basic/Plus/Professional or Dropbox Business/Team).
 *
 * [accountId] is the canonical, URL-authority-safe identifier used in `dropbox://<accountId>/...` paths
 * (derived deterministically from Dropbox's case-sensitive [dropboxAccountId] for new/migrated accounts,
 * or retaining a legacy sanitized email/ID key until migrated via the account's own token).
 * When [rootNamespaceId] is non-blank (for Dropbox Business Team Space accounts where the team root
 * differs from the member home namespace), [DropboxRestFileSystem] attaches the `Dropbox-API-Path-Root`
 * header so shared team folders appear directly under the root listing.
 */
data class DropboxAccount(
    val accountId: String,
    val email: String,
    val displayName: String = "",
    val aliasLabel: String = "",
    val accountType: String = "basic",
    val rootNamespaceId: String = "",
    val quotaUsed: Long = -1L,
    val quotaTotal: Long = -1L,
    val appKey: String = "",
    val dropboxAccountId: String = "",
    val teamName: String = "",
    val teamId: String = "",
) {
    val rootPath: String get() = "${RemoteUri.DROPBOX_SCHEME}://$accountId"

    /** True for pre-migration records persisted before verbatim Dropbox `account_id` keying. */
    val isLegacyKey: Boolean get() = dropboxAccountId.isBlank()

    val isBusiness: Boolean
        get() = accountType.equals("business", ignoreCase = true) || rootNamespaceId.isNotBlank()

    val sidebarTitle: String
        get() {
            val custom = aliasLabel.trim()
            if (custom.isNotEmpty()) return custom
            val team = teamName.trim()
            if (team.isNotEmpty()) return "Dropbox · $team"
            return if (isBusiness) "Dropbox · Team" else "Dropbox"
        }

    val sidebarSubtitle: String
        get() {
            val primary = email.trim().ifBlank { displayName.trim() }
            val quota = if (quotaUsed >= 0L && quotaTotal > 0L) {
                "${formatSize(quotaUsed)} / ${formatSize(quotaTotal)}"
            } else {
                ""
            }
            return when {
                primary.isNotEmpty() && quota.isNotEmpty() -> "$primary · $quota"
                primary.isNotEmpty() -> primary
                else -> quota
            }
        }

    /** Human-readable label that disambiguates multiple workspaces sharing the same email address. */
    val displayLabel: String
        get() {
            val title = sidebarTitle
            val cleanEmail = email.trim()
            val cleanName = displayName.trim()
            val hasQualifier = aliasLabel.trim().isNotEmpty() || teamName.trim().isNotEmpty() || isBusiness
            return when {
                cleanEmail.isNotEmpty() && hasQualifier -> "$title ($cleanEmail)"
                cleanEmail.isNotEmpty() -> cleanEmail
                cleanName.isNotEmpty() && hasQualifier -> "$title ($cleanName)"
                cleanName.isNotEmpty() -> cleanName
                else -> title
            }
        }
}

data class DropboxTokens(
    val accessToken: String,
    val refreshToken: String,
    val expiresAtMillis: Long,
)

/**
 * Persists connected [DropboxAccount] profiles and hardware-encrypted OAuth 2.0 refresh tokens.
 *
 * `dropbox_accounts.xml` is explicitly excluded from Android cloud backup and device-to-device
 * transfer in `res/xml/backup_rules.xml` and `res/xml/data_extraction_rules.xml`.
 */
class DropboxAccountStore(
    context: Context,
    private val cipher: TokenCipher = KeystoreTokenCipher(alias = KEYSTORE_ALIAS),
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val sessionTokens = ConcurrentHashMap<String, DropboxTokens>()

    companion object {
        const val PREFS_NAME = "dropbox_accounts"
        const val KEYSTORE_ALIAS = "wayfinder_dropbox"
        private const val PREFIX_ACC = "acc_"
        private const val PREFIX_TOK = "tok_"
        private const val PREFIX_DBID_KEY = "dbid-"
        private const val KEY_DEFAULT_APP_KEY = "default_app_key"
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        /**
         * Derives a canonical, bounded, strictly lowercase URL-authority key from a verbatim
         * Dropbox `account_id` (e.g. `dbid:...`). Hashing the exact UTF-8 string preserves Dropbox's
         * case sensitivity and prevents truncation or RFC 3986 host-case collisions while remaining
         * safe for `dropbox://<accountId>/...` paths.
         */
        fun accountKeyForDropboxId(rawDropboxAccountId: String): String {
            val trimmed = rawDropboxAccountId.trim()
            require(trimmed.isNotEmpty()) { "Dropbox account_id must not be blank" }
            val digest = MessageDigest.getInstance("SHA-256").digest(trimmed.toByteArray(Charsets.UTF_8))
            val hex = CharArray(digest.size * 2)
            for (i in digest.indices) {
                val v = digest[i].toInt() and 0xFF
                hex[i * 2] = HEX_CHARS[v ushr 4]
                hex[i * 2 + 1] = HEX_CHARS[v and 0x0F]
            }
            return PREFIX_DBID_KEY + String(hex)
        }

        /** Sanitizes an account key (canonical `dbid-...` or legacy email/ID) into a safe lowercase authority segment. */
        fun sanitizeAccountKey(raw: String): String =
            raw.trim().lowercase(Locale.ROOT)
                .replace(':', '-')
                .filter { ch ->
                    (ch in 'a'..'z') || (ch in '0'..'9') || ch == '@' || ch == '.' || ch == '-' || ch == '_' || ch == '+'
                }
                .take(128)

        fun isValidAccountKey(key: String): Boolean =
            key.isNotEmpty() &&
                key.length <= 128 &&
                key != "." &&
                key != ".." &&
                key.all { ch ->
                    (ch in 'a'..'z') || (ch in '0'..'9') || ch == '@' || ch == '.' || ch == '-' || ch == '_' || ch == '+'
                }
    }

    var defaultAppKey: String
        get() = prefs.getString(KEY_DEFAULT_APP_KEY, null)?.trim()?.takeIf { it.isNotEmpty() }
            ?: DropboxAuthManager.BUNDLED_PUBLIC_APP_KEY
        set(value) {
            prefs.edit().putString(KEY_DEFAULT_APP_KEY, value.trim()).apply()
        }

    @Synchronized
    fun accounts(): List<DropboxAccount> =
        prefs.all.keys
            .filter { it.startsWith(PREFIX_ACC) }
            .mapNotNull { prefKey ->
                val raw = prefs.getString(prefKey, null) ?: return@mapNotNull null
                decodeAccount(raw)
            }
            .sortedWith(
                compareBy<DropboxAccount, String>(String.CASE_INSENSITIVE_ORDER) { it.sidebarTitle }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.email }
                    .thenBy { it.accountId },
            )

    @Synchronized
    fun findByDropboxAccountId(rawDropboxAccountId: String): DropboxAccount? {
        val trimmed = rawDropboxAccountId.trim()
        if (trimmed.isEmpty()) return null
        return accounts().firstOrNull { it.dropboxAccountId == trimmed }
    }

    @Synchronized
    fun getAccount(accountId: String): DropboxAccount? {
        val key = sanitizeAccountKey(accountId)
        if (!isValidAccountKey(key)) return null
        val raw = prefs.getString(PREFIX_ACC + key, null) ?: return null
        return decodeAccount(raw)
    }

    @Synchronized
    fun getTokens(accountId: String): DropboxTokens? {
        val key = sanitizeAccountKey(accountId)
        if (!isValidAccountKey(key)) return null
        sessionTokens[key]?.let { return it }
        val encRefresh = prefs.getString(PREFIX_TOK + key, null)?.takeIf { it.isNotBlank() } ?: return null
        val refresh = cipher.decrypt(encRefresh)?.takeIf { it.isNotBlank() } ?: return null
        val hydrated = DropboxTokens(accessToken = "", refreshToken = refresh, expiresAtMillis = 0L)
        sessionTokens[key] = hydrated
        return hydrated
    }

    @Synchronized
    fun save(account: DropboxAccount, tokens: DropboxTokens) {
        val key = sanitizeAccountKey(account.accountId)
        require(isValidAccountKey(key)) { "Invalid Dropbox account key" }
        val normalized = account.copy(
            accountId = key,
            email = account.email.trim(),
            dropboxAccountId = account.dropboxAccountId.trim(),
            teamName = account.teamName.trim(),
            teamId = account.teamId.trim(),
        )
        sessionTokens[key] = tokens
        val editor = prefs.edit().putString(PREFIX_ACC + key, encodeAccount(normalized))
        if (tokens.refreshToken.isNotBlank()) {
            val enc = cipher.encrypt(tokens.refreshToken)
            if (!enc.isNullOrBlank()) {
                editor.putString(PREFIX_TOK + key, enc)
            } else {
                // Never persist plaintext refresh tokens if Keystore encryption is unavailable.
                editor.remove(PREFIX_TOK + key)
            }
        }
        editor.apply()
    }

    @Synchronized
    fun updateTokens(accountId: String, tokens: DropboxTokens) {
        val key = sanitizeAccountKey(accountId)
        if (!isValidAccountKey(key) || !prefs.contains(PREFIX_ACC + key)) return
        val prev = sessionTokens[key]
        val mergedRefresh = tokens.refreshToken.ifBlank { prev?.refreshToken.orEmpty() }
        val merged = tokens.copy(refreshToken = mergedRefresh)
        sessionTokens[key] = merged
        if (mergedRefresh.isNotBlank()) {
            val enc = cipher.encrypt(mergedRefresh)
            if (!enc.isNullOrBlank()) {
                prefs.edit().putString(PREFIX_TOK + key, enc).apply()
            }
        }
    }

    @Synchronized
    fun invalidateAccessToken(accountId: String) {
        val key = sanitizeAccountKey(accountId)
        val cur = sessionTokens[key] ?: getTokens(key) ?: return
        sessionTokens[key] = cur.copy(accessToken = "", expiresAtMillis = 0L)
    }

    @Synchronized
    fun updateQuota(
        accountId: String,
        accountType: String?,
        rootNamespaceId: String?,
        used: Long,
        total: Long,
        email: String? = null,
        displayName: String? = null,
        teamName: String? = null,
        teamId: String? = null,
        dropboxAccountId: String? = null,
    ) {
        val existing = getAccount(accountId) ?: return
        val updated = existing.copy(
            email = email?.trim()?.takeIf { it.isNotEmpty() } ?: existing.email,
            displayName = displayName?.trim()?.takeIf { it.isNotEmpty() } ?: existing.displayName,
            accountType = accountType?.takeIf { it.isNotBlank() } ?: existing.accountType,
            rootNamespaceId = rootNamespaceId ?: existing.rootNamespaceId,
            quotaUsed = if (used >= 0L) used else existing.quotaUsed,
            quotaTotal = if (total > 0L) total else existing.quotaTotal,
            dropboxAccountId = dropboxAccountId?.trim()?.takeIf { it.isNotEmpty() } ?: existing.dropboxAccountId,
            teamName = teamName?.trim() ?: existing.teamName,
            teamId = teamId?.trim() ?: existing.teamId,
        )
        prefs.edit().putString(PREFIX_ACC + existing.accountId, encodeAccount(updated)).apply()
    }

    /**
     * Atomically moves a legacy account record and its encrypted/in-memory tokens from [oldAccountId]
     * to [updatedAccount]'s canonical key. If the destination key already exists, preserves the
     * destination's existing tokens (unless absent) while merging non-blank metadata and deleting the
     * superseded legacy entry. Returns `true` when [oldAccountId] was moved to a distinct key.
     */
    @Synchronized
    fun migrateAccountKey(oldAccountId: String, updatedAccount: DropboxAccount): Boolean {
        val oldKey = sanitizeAccountKey(oldAccountId)
        val newKey = sanitizeAccountKey(updatedAccount.accountId)
        if (!isValidAccountKey(oldKey) || !isValidAccountKey(newKey)) return false
        val oldAccount = getAccount(oldKey) ?: return false
        if (oldKey == newKey) {
            val normalized = updatedAccount.copy(
                accountId = oldKey,
                email = updatedAccount.email.trim(),
                dropboxAccountId = updatedAccount.dropboxAccountId.trim(),
                teamName = updatedAccount.teamName.trim(),
                teamId = updatedAccount.teamId.trim(),
            )
            prefs.edit().putString(PREFIX_ACC + oldKey, encodeAccount(normalized)).apply()
            return false
        }
        val existingTarget = getAccount(newKey)
        val mergedAlias = updatedAccount.aliasLabel.trim()
            .ifBlank { existingTarget?.aliasLabel?.trim().orEmpty() }
            .ifBlank { oldAccount.aliasLabel.trim() }
        val mergedAccount = updatedAccount.copy(
            accountId = newKey,
            email = updatedAccount.email.trim().ifBlank { existingTarget?.email.orEmpty() }.ifBlank { oldAccount.email },
            displayName = updatedAccount.displayName.trim()
                .ifBlank { existingTarget?.displayName.orEmpty() }
                .ifBlank { oldAccount.displayName },
            aliasLabel = mergedAlias,
            appKey = updatedAccount.appKey.trim()
                .ifBlank { existingTarget?.appKey.orEmpty() }
                .ifBlank { oldAccount.appKey },
            dropboxAccountId = updatedAccount.dropboxAccountId.trim()
                .ifBlank { existingTarget?.dropboxAccountId.orEmpty() },
            teamName = updatedAccount.teamName.trim().ifBlank { existingTarget?.teamName.orEmpty() },
            teamId = updatedAccount.teamId.trim().ifBlank { existingTarget?.teamId.orEmpty() },
            quotaUsed = if (updatedAccount.quotaUsed >= 0L) {
                updatedAccount.quotaUsed
            } else {
                existingTarget?.quotaUsed?.takeIf { it >= 0L } ?: oldAccount.quotaUsed
            },
            quotaTotal = if (updatedAccount.quotaTotal > 0L) {
                updatedAccount.quotaTotal
            } else {
                existingTarget?.quotaTotal?.takeIf { it > 0L } ?: oldAccount.quotaTotal
            },
        )
        val oldSession = sessionTokens.remove(oldKey)
        val oldEncTok = prefs.getString(PREFIX_TOK + oldKey, null)
        val editor = prefs.edit().putString(PREFIX_ACC + newKey, encodeAccount(mergedAccount))
        val targetHasTokens = existingTarget != null &&
            (sessionTokens[newKey] != null || !prefs.getString(PREFIX_TOK + newKey, null).isNullOrBlank())
        if (!targetHasTokens) {
            if (oldSession != null) {
                sessionTokens[newKey] = oldSession
            }
            if (!oldEncTok.isNullOrBlank()) {
                editor.putString(PREFIX_TOK + newKey, oldEncTok)
            } else if (oldSession != null && oldSession.refreshToken.isNotBlank()) {
                val enc = cipher.encrypt(oldSession.refreshToken)
                if (!enc.isNullOrBlank()) {
                    editor.putString(PREFIX_TOK + newKey, enc)
                }
            }
        }
        editor.remove(PREFIX_ACC + oldKey).remove(PREFIX_TOK + oldKey).apply()
        return true
    }

    @Synchronized
    fun remove(accountId: String) {
        val key = sanitizeAccountKey(accountId)
        sessionTokens.remove(key)
        prefs.edit()
            .remove(PREFIX_ACC + key)
            .remove(PREFIX_TOK + key)
            .apply()
    }

    private fun encodeAccount(a: DropboxAccount): String = JSONObject().apply {
        put("accountId", a.accountId)
        put("email", a.email)
        put("displayName", a.displayName)
        put("aliasLabel", a.aliasLabel)
        put("accountType", a.accountType)
        put("rootNamespaceId", a.rootNamespaceId)
        put("quotaUsed", a.quotaUsed)
        put("quotaTotal", a.quotaTotal)
        put("appKey", a.appKey)
        put("dropboxAccountId", a.dropboxAccountId)
        put("teamName", a.teamName)
        put("teamId", a.teamId)
    }.toString()

    private fun decodeAccount(raw: String): DropboxAccount? = runCatching {
        val obj = JSONObject(raw)
        val id = sanitizeAccountKey(obj.optString("accountId"))
        if (!isValidAccountKey(id)) return null
        val email = obj.optString("email").trim()
        DropboxAccount(
            accountId = id,
            email = email,
            displayName = obj.optString("displayName"),
            aliasLabel = obj.optString("aliasLabel"),
            accountType = obj.optString("accountType", "basic"),
            rootNamespaceId = obj.optString("rootNamespaceId"),
            quotaUsed = obj.optLong("quotaUsed", -1L),
            quotaTotal = obj.optLong("quotaTotal", -1L),
            appKey = obj.optString("appKey"),
            dropboxAccountId = obj.optString("dropboxAccountId").trim(),
            teamName = obj.optString("teamName").trim(),
            teamId = obj.optString("teamId").trim(),
        )
    }.getOrNull()
}
