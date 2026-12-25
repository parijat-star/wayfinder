// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.security

import com.droid.wayfinder.data.BooklightAppSearch
import com.droid.wayfinder.data.DirectoryIndex
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.IndexedDirectory
import com.droid.wayfinder.data.Marks
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class BooklightAppSearchFuzzTest {

    @Test
    fun planDocumentsAndResolveTargetNeverCrashOrLeakSensitiveTokensUnderAdversarialInputs() {
        val rng = Random(0xB00C_2026L)
        val secretKey = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"
        val primaryRoot = "/storage/emulated/0"
        val trashRoot = "/storage/emulated/0/.Wayfinder-Trash"

        val nastyAtoms = listOf(
            "\u0000", "\u202E", "\u2066", "\uD83D", "\uDE00", "../", "/../",
            "ftp://admin:hunter2@10.0.0.5/secret.txt",
            "gdrive://victim@corp.example.com/12345",
            "smb://192.168.50.9/private/payroll.xlsx",
            "/data/data/com.droid.wayfinder/shared_prefs/settings.xml",
            "/storage/emulated/0/Android/data/com.bank/token.json",
            "/storage/emulated/0/Android/media/com.whatsapp/sticker.webp",
            "/storage/emulated/0/Projects/app/build/classes.dex",
            "/storage/emulated/0/Projects/web/node_modules/pkg/index.js",
            "/storage/emulated/0/Documents/draft.tmp",
            "/storage/emulated/0/Documents/.trashed-99-secret.pdf",
            "/storage/emulated/0/Documents/.nomedia",
            "/storage/emulated/0/.Wayfinder-Trash/trashed.pdf",
            "/storage/emulated/0/.trash-storage/android-trashed.pdf",
            "/storage/emulated/0/.Trash/linux-trashed.txt",
            "/storage/emulated/0/.Trashes/501/mac-trashed.jpg",
            "/storage/emulated/0/.Trash-1000/files/fd-trashed.md",
            "\r\n\t",
        )

        repeat(150) { iter ->
            val files = List(12) { idx ->
                val atom = nastyAtoms[(iter + idx) % nastyAtoms.size]
                val path = when ((iter + idx) % 5) {
                    0 -> "$primaryRoot/Docs/${atom}file_$idx.txt"
                    1 -> atom
                    2 -> "gdrive://victim@corp.example.com/folder_$idx"
                    3 -> "smb://192.168.50.9/share/doc_$idx.pdf"
                    else -> "$primaryRoot/Folder_$idx/report_$iter.md"
                }
                FileEntry(
                    path = path,
                    name = "${atom}item_${idx}.txt",
                    isDir = idx % 3 == 0,
                    size = rng.nextLong(0, 200_000),
                    modified = rng.nextLong(0, 2_000_000_000_000L),
                )
            }
            val dirs = DirectoryIndex.EMPTY.withEntries(
                files.filter { it.isDir }.map { IndexedDirectory(it.path, it.name) },
            )

            val planned = BooklightAppSearch.planDocuments(
                primaryStorageRoot = primaryRoot,
                rootLabels = mapOf(
                    "gdrive://victim@corp.example.com/root" to "Drive (victim@corp.example.com)",
                    "smb://192.168.50.9/share" to "share on 192.168.50.9",
                ),
                pins = files.take(3).map { it.path },
                marks = Marks(starred = setOf(files.first().path)),
                directoryIndex = dirs,
                knownFiles = files,
                includeHidden = iter % 2 == 0,
                trashRoot = trashRoot,
                secretKey = secretKey,
                maxDocuments = 25,
            )

            assertTrue(planned.size <= 25)
            for (doc in planned) {
                assertNull("Metadata-only indexing must never populate snippet", doc.snippet)
                assertFalse("Email leaked in doc $doc", doc.subtitle.contains("victim@corp.example.com"))
                assertFalse("Password leaked in doc $doc", doc.subtitle.contains("hunter2") || doc.name.contains("hunter2"))
                assertFalse("IP leaked in subtitle $doc", doc.subtitle.contains("192.168.50.9"))
                assertFalse("Private path indexed: ${doc.targetPath}", doc.targetPath.startsWith("/data/"))
                assertFalse("Trash path indexed: ${doc.targetPath}", BooklightAppSearch.isTrashPath(doc.targetPath))
                assertFalse("Root Android path indexed: ${doc.targetPath}", doc.targetPath.startsWith("$primaryRoot/Android"))
                assertFalse("Build clutter path indexed: ${doc.targetPath}", doc.targetPath.contains("/build/") || doc.targetPath.contains("/node_modules/"))
                assertFalse(
                    "Junk item indexed: ${doc.name}",
                    doc.name.equals(".nomedia", ignoreCase = true) || (!doc.isDirectory && doc.name.endsWith(".tmp")),
                )
                for (field in listOf(doc.name, doc.subtitle, doc.keywords, doc.snippet.orEmpty())) {
                    assertFalse("Control/BiDi char remained in '$field'", field.any { c -> c < ' ' || c == '\u202E' || c == '\u2066' })
                }

                // Forged token must never resolve
                val forged = "0".repeat(64)
                assertNull(
                    BooklightAppSearch.resolveTargetPath(
                        secretKey = secretKey,
                        documentId = doc.id,
                        presentedToken = forged,
                        localFallbackPath = doc.localFallbackPath,
                        ledger = mapOf(doc.id to doc.targetPath),
                        trashRoot = trashRoot,
                        isSafeLocalTarget = { true },
                        isValidRemoteTarget = { true },
                    ),
                )
            }
        }
    }
}
