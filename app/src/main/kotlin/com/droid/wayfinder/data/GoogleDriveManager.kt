// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.accounts.AccountManager
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract

object GoogleDriveManager {
    const val DOCS_AUTHORITY = "com.google.android.apps.docs.storage"
    const val DEFAULT_DRIVE_ROOT_ID = "1"
    private val EMAIL_REGEX = Regex("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}")
    private val MULTI_USER_CONTENT_PREFIX = Regex("(?i)content://\\d+@")
    private val DRIVE_ACCOUNT_ID_REGEX = Regex("acc=(\\d+);")

    private val DRIVE_AUTHORITY_REGEX = Regex("^(?:\\d+@)?com\\.google\\.android\\.apps\\.docs\\.storage$", RegexOption.IGNORE_CASE)

    /** True when [uriString] has a `content://` authority matching [DOCS_AUTHORITY] (with optional `<userId>@` prefix). */
    internal fun isDriveDocumentUri(uriString: String?): Boolean {
        if (uriString.isNullOrBlank()) return false
        val parsed = runCatching { Uri.parse(uriString) }.getOrNull() ?: return false
        if (!parsed.scheme.equals("content", ignoreCase = true)) return false
        val authority = parsed.authority ?: return false
        return DRIVE_AUTHORITY_REGEX.matches(authority)
    }

    fun extractEmail(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val cleaned = MULTI_USER_CONTENT_PREFIX.replace(text, "content://")
        return EMAIL_REGEX.findAll(cleaned)
            .map { it.value }
            .firstOrNull { candidate ->
                val domain = candidate.substringAfter('@')
                !domain.equals(DOCS_AUTHORITY, ignoreCase = true)
            }
    }

    /**
     * Extracts the numeric per-account root ID (`"1"`, `"2"`, ...) from a Google Drive
     * `com.google.android.apps.docs.storage` document or tree URI (`acc=<id>;<doc>`).
     */
    fun extractDriveAccountRootId(uriString: String?): String? {
        if (uriString.isNullOrBlank()) return null
        val parsed = runCatching { Uri.parse(uriString) }.getOrNull()
        val treeOrDocId = parsed?.let {
            runCatching { DocumentsContract.getTreeDocumentId(it) }.getOrNull()
                ?: runCatching { DocumentsContract.getDocumentId(it) }.getOrNull()
        }.orEmpty()
        val candidate = treeOrDocId.ifEmpty { Uri.decode(uriString) }
        return DRIVE_ACCOUNT_ID_REGEX.find(candidate)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
    }

    /** Extracts the subfolder display name suffix from a Drive mount label, or `""` when top-level / absent. */
    fun extractDriveSubfolderName(label: String, email: String? = null): String {
        val trimmed = label.trim()
        val suffix = if (trimmed.contains('·')) trimmed.substringAfterLast('·').trim() else ""
        if (suffix.isNotEmpty() &&
            !suffix.equals("Drive", ignoreCase = true) &&
            !suffix.equals("Google Drive", ignoreCase = true) &&
            (email == null || !suffix.equals(email, ignoreCase = true)) &&
            extractEmail(suffix) == null
        ) {
            return suffix
        }
        return ""
    }

    /**
     * Formats a mounted Google Drive folder title for the sidebar (e.g. `"Drive · Projects"`
     * from `"Drive (alex@example.com) · Projects"` or `"Google Drive · Projects"`), keeping
     * `"Drive"` when no subfolder name is present or when the folder name is `"My Drive"` / the email itself.
     */
    fun formatDriveMountTitle(label: String, email: String? = null): String {
        val suffix = extractDriveSubfolderName(label, email)
        if (suffix.isNotEmpty() && !suffix.equals("My Drive", ignoreCase = true)) {
            return "Drive · $suffix"
        }
        return "Drive"
    }

    /**
     * Builds strictly 1-to-1 `(sqlIdToEmail, emailLowerToSqlId)` mappings across discovered system roots,
     * persisted [savedRoots], and existing [mounts] so one Google Account can never claim multiple `acc=<id>;` roots.
     */
    fun buildAccountRootMappings(
        context: Context?,
        mounts: List<SafMount> = emptyList(),
        savedRoots: Map<String, String> = emptyMap(),
    ): Pair<Map<String, String>, Map<String, String>> {
        val sqlIdToEmail = LinkedHashMap<String, String>()
        val emailToSqlId = LinkedHashMap<String, String>()

        fun bind(rawSqlId: String?, rawEmail: String?) {
            val sqlId = rawSqlId?.trim()?.takeIf { it.isNotEmpty() } ?: return
            val email = extractEmail(rawEmail)?.trim()?.takeIf { it.isNotEmpty() } ?: return
            val lower = email.lowercase()
            if (sqlId in sqlIdToEmail || lower in emailToSqlId) return
            sqlIdToEmail[sqlId] = email
            emailToSqlId[lower] = sqlId
        }

        if (context != null) {
            runCatching {
                SystemDocumentsBridge.discoverRoots(context)
                    .filter { it.authority == DOCS_AUTHORITY }
                    .forEach { r ->
                        val sqlId = extractDriveAccountRootId(r.documentId)
                            ?: r.rootId.trim().takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
                        val email = extractEmail(r.summary) ?: extractEmail(r.title)
                        bind(sqlId, email)
                    }
            }
        }

        for ((sqlId, email) in savedRoots) {
            bind(sqlId, email)
        }

        for (m in SafMount.deduplicate(mounts)) {
            if (!isDriveDocumentUri(m.uri) && !m.label.contains("Drive", ignoreCase = true)) continue
            val sqlId = extractDriveAccountRootId(m.uri)
            val email = extractEmail(m.label) ?: extractEmail(m.uri)
            bind(sqlId, email)
        }

        return sqlIdToEmail to emailToSqlId
    }

    /**
     * Repairs any Drive [SafMount]s whose label email conflicts with the 1-to-1 `acc=<id>; <-> email`
     * mapping (e.g. a second account's folder previously stamped with the primary account's email),
     * and upgrades unlabeled Drive mounts once their `acc=<id>;` owner is known.
     */
    fun sanitizeConflictingDriveMounts(
        mounts: List<SafMount>,
        sqlIdToEmail: Map<String, String>,
        emailToSqlId: Map<String, String>,
    ): List<SafMount> {
        if (mounts.isEmpty()) return mounts
        return mounts.map { m ->
            val isDrive = isDriveDocumentUri(m.uri) ||
                (m.label.contains("Drive", ignoreCase = true) && extractDriveAccountRootId(m.uri) != null)
            if (!isDrive) return@map m
            val sqlId = extractDriveAccountRootId(m.uri) ?: return@map m
            val labelEmail = extractEmail(m.label)
            val subfolder = extractDriveSubfolderName(m.label, labelEmail)
            val knownOwner = sqlIdToEmail[sqlId]
            if (knownOwner != null) {
                val expectedLabel = buildDriveSafLabel(subfolder, knownOwner)
                if (m.label != expectedLabel) m.copy(label = expectedLabel) else m
            } else if (labelEmail != null) {
                val ownerSqlId = emailToSqlId[labelEmail.lowercase()]
                if (ownerSqlId != null && ownerSqlId != sqlId) {
                    m.copy(label = buildDriveSafLabel(subfolder, null))
                } else {
                    m
                }
            } else {
                m
            }
        }
    }

    /**
     * Builds a valid 2-segment `content://com.google.android.apps.docs.storage/root/<rootId>` URI
     * for [DocumentsContract.EXTRA_INITIAL_URI] so system `DocumentsUI` opens directly inside
     * Google Drive instead of rejecting a 1-segment `/root` URI and falling back to its last-opened
     * local folder (such as `Movies`).
     */
    fun buildInitialDriveRootUri(
        context: Context?,
        accountEmail: String?,
        mounts: List<SafMount> = emptyList(),
        savedRoots: Map<String, String> = emptyMap(),
    ): Uri {
        val docRoots = if (context != null) {
            runCatching {
                SystemDocumentsBridge.discoverRoots(context)
                    .filter { it.authority == DOCS_AUTHORITY && it.rootId.isNotBlank() }
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        if (accountEmail != null) {
            docRoots.firstOrNull { r ->
                val summaryEmail = extractEmail(r.summary) ?: r.summary?.trim()
                val titleEmail = extractEmail(r.title) ?: r.title.trim()
                summaryEmail?.equals(accountEmail, ignoreCase = true) == true ||
                    titleEmail.equals(accountEmail, ignoreCase = true)
            }?.let { match ->
                return DocumentsContract.buildRootUri(DOCS_AUTHORITY, match.rootId)
            }
        } else if (docRoots.isNotEmpty()) {
            return DocumentsContract.buildRootUri(DOCS_AUTHORITY, docRoots.first().rootId)
        }

        val (sqlIdToEmail, emailToSqlId) = buildAccountRootMappings(context, mounts, savedRoots)
        val driveMounts = mounts.filter {
            isDriveDocumentUri(it.uri) || it.label.contains("Drive", ignoreCase = true)
        }
        if (accountEmail != null) {
            emailToSqlId[accountEmail.lowercase()]?.let { existingId ->
                return DocumentsContract.buildRootUri(DOCS_AUTHORITY, existingId)
            }

            val occupiedByOtherEmails = sqlIdToEmail
                .filter { !it.value.equals(accountEmail, ignoreCase = true) }
                .keys

            if (context != null) {
                val visibleAccounts = runCatching {
                    AccountManager.get(context).getAccountsByType("com.google")
                        .mapNotNull { it.name.trim().takeIf { n -> n.contains("@") } }
                }.getOrDefault(emptyList())
                val accountIndex = visibleAccounts.indexOfFirst { it.equals(accountEmail, ignoreCase = true) }
                if (accountIndex >= 0) {
                    val candidateId = (accountIndex + 1).toString()
                    if (candidateId !in occupiedByOtherEmails) {
                        return DocumentsContract.buildRootUri(DOCS_AUTHORITY, candidateId)
                    }
                }
            }

            val fallbackId = (1..16).map { it.toString() }.firstOrNull { it !in occupiedByOtherEmails }
                ?: DEFAULT_DRIVE_ROOT_ID
            return DocumentsContract.buildRootUri(DOCS_AUTHORITY, fallbackId)
        }

        val firstKnownId = driveMounts.firstNotNullOfOrNull { extractDriveAccountRootId(it.uri) }
            ?: sqlIdToEmail.keys.firstOrNull()
            ?: DEFAULT_DRIVE_ROOT_ID
        return DocumentsContract.buildRootUri(DOCS_AUTHORITY, firstKnownId)
    }

    /**
     * Queries the root document display name of a Google Drive tree URI (which returns the
     * account email address for top-level Drive account trees like `acc=1;0`).
     */
    fun queryTreeDisplayName(context: Context, treeUri: Uri): String? = runCatching {
        val treeId = DocumentsContract.getTreeDocumentId(treeUri)
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeId)
        context.contentResolver.query(
            docUri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.trim() else null
        }
    }.getOrNull()

    /**
     * Resolves the Google account email owning [treeUri] when unambiguously known from an existing
     * `acc=<id>;` binding or a non-conflicting [explicitEmail]. Never guesses based on unrelated
     * visible accounts when the user switches accounts inside the system `DocumentsUI` picker.
     */
    fun resolveDriveAccountEmail(
        context: Context?,
        treeUri: Uri,
        explicitEmail: String? = null,
        expectedRootId: String? = null,
        mounts: List<SafMount> = emptyList(),
        savedRoots: Map<String, String> = emptyMap(),
    ): String? {
        if (treeUri.authority?.substringAfterLast('@')?.equals(DOCS_AUTHORITY, ignoreCase = true) != true) return null
        val (sqlIdToEmail, emailToSqlId) = buildAccountRootMappings(context, mounts, savedRoots)
        val sqlId = extractDriveAccountRootId(treeUri.toString())
        if (sqlId != null) {
            sqlIdToEmail[sqlId]?.let { return it }
            val candidate = explicitEmail?.trim()?.takeIf { it.isNotBlank() } ?: return null
            val existingSqlId = emailToSqlId[candidate.lowercase()]
            if (existingSqlId != null && existingSqlId != sqlId) return null
            if (expectedRootId != null && expectedRootId != sqlId) return null
            return candidate
        }
        return explicitEmail?.trim()?.takeIf { it.isNotBlank() }
    }

    /** Formats the persisted [SafMount.label] for a Google Drive tree grant. */
    fun buildDriveSafLabel(folderDisplayName: String?, accountEmail: String?): String {
        val name = folderDisplayName?.trim().orEmpty()
        val nameEmail = extractEmail(name)
        val email = accountEmail?.trim()?.takeIf { it.isNotBlank() } ?: nameEmail
        return when {
            email != null -> {
                if (name.isNotEmpty() && !name.equals(email, ignoreCase = true) && nameEmail == null) {
                    "Drive ($email) · $name"
                } else {
                    "Drive ($email)"
                }
            }
            name.isNotEmpty() && !name.equals("Google Drive", ignoreCase = true) ->
                "Google Drive · $name"
            else -> "Google Drive"
        }
    }

    /**
     * Discovers all Google Drive accounts configured on this device, mapping them to
     * any existing SAF mounts or direct DocumentsProvider roots if already granted, and keeping
     * unlinked Drive account roots separate rather than attributing them to another account.
     */
    fun discoverAccounts(
        context: Context?,
        mounts: List<SafMount>,
        savedRoots: Map<String, String> = emptyMap(),
        unlinkedLabelFormatter: ((String?) -> String)? = null,
    ): List<DriveAccount> {
        val dedupedMounts = SafMount.deduplicate(mounts)
        val (sqlIdToEmail, emailToSqlId) = buildAccountRootMappings(context, dedupedMounts, savedRoots)
        val cleanMounts = sanitizeConflictingDriveMounts(dedupedMounts, sqlIdToEmail, emailToSqlId)

        val emails = LinkedHashSet<String>()
        val uriToEmail = HashMap<String, String>()

        fun addUniqueEmail(raw: String?) {
            val trimmed = raw?.trim().orEmpty()
            if (!trimmed.contains("@") || trimmed.contains(" ")) return
            if (emails.none { it.equals(trimmed, ignoreCase = true) }) {
                emails.add(trimmed)
            }
        }

        // 1. Check accounts granted explicit per-app visibility via AccountManager.newChooseAccountIntent
        if (context != null) {
            runCatching {
                val am = AccountManager.get(context)
                am.getAccountsByType("com.google").forEach { acc -> addUniqueEmail(acc.name) }
            }
        }

        // 2. Also surface any account emails advertised by the system Drive DocumentsProvider roots
        val docRoots = if (context != null) {
            runCatching {
                SystemDocumentsBridge.discoverRoots(context).filter { it.authority == DOCS_AUTHORITY }
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        docRoots.forEach { r -> addUniqueEmail(r.summary) }

        // 3. Inspect persisted URI permissions and sanitized SAF mounts for Google Drive trees
        val candidateUris = LinkedHashSet<String>()
        cleanMounts.filter { isDriveDocumentUri(it.uri) || it.label.contains("Drive", ignoreCase = true) }.forEach { m ->
            candidateUris.add(m.uri)
            extractEmail(m.label)?.let { email ->
                addUniqueEmail(email)
                uriToEmail[m.uri] = email
            }
            extractEmail(m.uri)?.let { email ->
                addUniqueEmail(email)
                uriToEmail[m.uri] = email
            }
        }
        if (context != null) {
            runCatching {
                context.contentResolver.persistedUriPermissions
                    .filter { it.isReadPermission && it.uri.authority?.substringAfterLast('@')?.equals(DOCS_AUTHORITY, ignoreCase = true) == true }
                    .forEach { perm -> candidateUris.add(SafMount.canonicalTreeUriString(perm.uri.toString())) }
            }
            for (uriStr in candidateUris) {
                val parsed = runCatching { Uri.parse(uriStr) }.getOrNull() ?: continue
                val displayName = queryTreeDisplayName(context, parsed).orEmpty()
                val email = extractEmail(displayName)
                if (email != null) {
                    addUniqueEmail(email)
                    uriToEmail[uriStr] = email
                    extractDriveAccountRootId(uriStr)?.let { id ->
                        if (id !in sqlIdToEmail) {
                            // Top-level Drive tree display name directly reports the owning email
                            uriToEmail[uriStr] = email
                        }
                    }
                }
            }
        }

        // Map each account email to its matching SAF mounts (preserving mounted folder names) or direct doc root
        val driveMounts = cleanMounts.filter {
            isDriveDocumentUri(it.uri) || it.label.contains("Drive", ignoreCase = true)
        }
        val assignedPaths = HashSet<String>()
        val results = ArrayList<DriveAccount>()

        val explicitMatchesByEmail = LinkedHashMap<String, MutableList<SafMount>>()
        val sqlIdsByEmail = HashMap<String, MutableSet<String>>()
        for (email in emails) {
            val e = email.lowercase()
            val list = driveMounts.filter { m ->
                val mappedEmail = uriToEmail[m.uri]?.lowercase()
                val labelEmail = extractEmail(m.label)
                val uriEmail = extractEmail(m.uri)
                mappedEmail == e ||
                    labelEmail?.equals(email, ignoreCase = true) == true ||
                    uriEmail?.equals(email, ignoreCase = true) == true
            }.toMutableList()
            explicitMatchesByEmail[email] = list
            list.forEach { m ->
                assignedPaths += m.path
                extractDriveAccountRootId(m.uri)?.let { sqlId ->
                    sqlIdsByEmail.getOrPut(email) { HashSet() } += sqlId
                }
            }
        }

        // Second pass: bind unlabeled Google Drive SAF mounts ONLY when acc=<sqlId>; matches a known owner;
        // keep unmatched Drive roots as separate unlinked entries so another account's folder is never misattributed.
        val unlinkedMounts = ArrayList<SafMount>()
        for (m in driveMounts) {
            if (m.path in assignedPaths) continue
            val sqlId = extractDriveAccountRootId(m.uri)
            val matchedOwner = if (sqlId != null) {
                sqlIdToEmail[sqlId]
                    ?: emails.firstOrNull { email -> sqlIdsByEmail[email]?.contains(sqlId) == true }
            } else {
                null
            }
            if (matchedOwner != null) {
                val canonicalEmail = emails.firstOrNull { it.equals(matchedOwner, ignoreCase = true) }
                    ?: matchedOwner.also { emails.add(it) }
                explicitMatchesByEmail.getOrPut(canonicalEmail) { mutableListOf() } += m
            } else {
                unlinkedMounts += m
            }
            assignedPaths += m.path
        }

        for (email in emails) {
            val docMatch = docRoots.firstOrNull { r ->
                val summaryEmail = extractEmail(r.summary) ?: r.summary?.trim()
                val titleEmail = extractEmail(r.title) ?: r.title.trim()
                summaryEmail?.equals(email, ignoreCase = true) == true ||
                    titleEmail.equals(email, ignoreCase = true)
            }
            val docPath = docMatch?.let { "doc://${it.authority}/${it.documentId}" }
            val matchedMounts = explicitMatchesByEmail[email].orEmpty()
            if (docPath != null) {
                results += DriveAccount(
                    email = email,
                    title = "Drive",
                    mountPath = docPath,
                    isMounted = true,
                )
                for (m in matchedMounts) {
                    val formattedTitle = formatDriveMountTitle(m.label, email)
                    if (formattedTitle != "Drive") {
                        results += DriveAccount(
                            email = email,
                            title = formattedTitle,
                            mountPath = m.path,
                            isMounted = true,
                        )
                    }
                }
            } else if (matchedMounts.isNotEmpty()) {
                for (m in matchedMounts) {
                    results += DriveAccount(
                        email = email,
                        title = formatDriveMountTitle(m.label, email),
                        mountPath = m.path,
                        isMounted = true,
                    )
                }
            } else {
                results += DriveAccount(
                    email = email,
                    title = "Drive",
                    mountPath = null,
                    isMounted = false,
                )
            }
        }

        for (m in unlinkedMounts) {
            val sqlId = extractDriveAccountRootId(m.uri)
            val subtitle = unlinkedLabelFormatter?.invoke(sqlId)
                ?: if (sqlId != null) "Google Account #$sqlId · Unlinked" else "Unlinked Google Account"
            results += DriveAccount(
                email = subtitle,
                title = formatDriveMountTitle(m.label, null),
                mountPath = m.path,
                isMounted = true,
                unlinkedSqlId = sqlId ?: "",
            )
        }
        return results
    }
}
