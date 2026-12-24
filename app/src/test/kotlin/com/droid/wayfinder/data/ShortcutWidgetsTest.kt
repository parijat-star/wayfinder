// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortcutWidgetsTest {

    @Test
    fun configSerializesAndParsesSpecialCharactersAndRejectsInvalidPaths() {
        val tricky = ShortcutWidgetConfig(
            path = "/storage/emulated/0/Documents/a|b\\c.pdf",
            label = "Spec | v1\\2",
            isDir = false,
        )
        val raw = tricky.serialize()
        assertEquals(tricky, ShortcutWidgetConfig.parse(raw))
        assertEquals("Spec | v1\\2", tricky.resolvedLabel())

        val folder = ShortcutWidgetConfig(
            path = "/storage/emulated/0/Download/",
            label = "",
            isDir = true,
        )
        val parsedFolder = ShortcutWidgetConfig.parse(folder.serialize())
        assertEquals(
            ShortcutWidgetConfig(path = "/storage/emulated/0/Download", label = "Download", isDir = true),
            parsedFolder,
        )
        assertEquals("Download", folder.resolvedLabel())

        // Invalid or malformed serialized strings return null safely.
        assertNull(ShortcutWidgetConfig.parse(null))
        assertNull(ShortcutWidgetConfig.parse(""))
        assertNull(ShortcutWidgetConfig.parse("X|/storage/emulated/0/Docs|Docs"))
        assertNull(ShortcutWidgetConfig.parse("F|starred://|Starred"))
        assertNull(ShortcutWidgetConfig.parse("F|/storage/emulated/0/../etc/passwd|passwd"))
        assertNull(ShortcutWidgetConfig.parse("F|/storage/emulated/0/a\u0000b.txt|a"))
    }

    @Test
    fun cloudAccountRootPathsDefaultToNeutralProviderLabelsWithoutLeakingEmail() {
        assertEquals("Google Drive", ShortcutWidgets.defaultLabelForPath("gdrive://alice.secret@gmail.com"))
        assertEquals("Google Drive", ShortcutWidgets.defaultLabelForPath("gdrive://alice.secret@gmail.com/"))
        assertEquals("Google Drive", ShortcutWidgets.defaultLabelForPath("gdrive://alice.secret@gmail.com/root"))
        assertEquals("Google Drive", ShortcutWidgets.defaultLabelForPath("gdrive://alice.secret@gmail.com/root/"))
        assertEquals("OneDrive", ShortcutWidgets.defaultLabelForPath("onedrive://alice.secret@contoso.com"))
        assertEquals("OneDrive", ShortcutWidgets.defaultLabelForPath("onedrive://alice.secret@contoso.com/"))
        assertEquals("Dropbox", ShortcutWidgets.defaultLabelForPath("dropbox://alice.secret@example.com"))
        assertEquals("Dropbox", ShortcutWidgets.defaultLabelForPath("dropbox://dbx_acct_1"))
        // Non-root cloud subfolders retain their basename.
        assertEquals("Specs", ShortcutWidgets.defaultLabelForPath("onedrive://alice.secret@contoso.com/Specs"))
        assertEquals("Projects", ShortcutWidgets.defaultLabelForPath("dropbox://alice.secret@example.com/Projects"))

        // Blank labels on cloud roots resolve to neutral provider names.
        val gdriveRoot = ShortcutWidgetConfig("gdrive://alice.secret@gmail.com/root", "", isDir = true)
        assertEquals("Google Drive", gdriveRoot.resolvedLabel())
        val onedriveBlank = ShortcutWidgetConfig("onedrive://alice.secret@contoso.com", "", isDir = true)
        assertEquals("OneDrive", onedriveBlank.resolvedLabel())
        val dropboxRoot = ShortcutWidgetConfig("dropbox://alice.secret@example.com", "", isDir = true)
        assertEquals("Dropbox", dropboxRoot.resolvedLabel())

        // Explicitly stored labels on cloud roots are preserved as-is.
        val customCloud = ShortcutWidgetConfig("onedrive://alice.secret@contoso.com", "Work Drive", isDir = true)
        assertEquals("Work Drive", customCloud.resolvedLabel())
        val storedEmail = ShortcutWidgetConfig("dropbox://dbx_acct_1", "alice.secret@example.com", isDir = true)
        assertEquals("alice.secret@example.com", storedEmail.resolvedLabel())

        // Serialized cloud root configs with blank labels parse with neutral provider labels and no raw email.
        val parsedGdrive = ShortcutWidgetConfig.parse("D|gdrive://alice.secret@gmail.com/root|")
        assertEquals("Google Drive", parsedGdrive?.label)
        val parsedOneDrive = ShortcutWidgetConfig.parse("D|onedrive://alice.secret@contoso.com|")
        assertEquals("OneDrive", parsedOneDrive?.label)
        val parsedDropbox = ShortcutWidgetConfig.parse("D|dropbox://alice.secret@example.com|")
        assertEquals("Dropbox", parsedDropbox?.label)
        for (lbl in listOf(parsedGdrive?.resolvedLabel(), parsedOneDrive?.resolvedLabel(), parsedDropbox?.resolvedLabel())) {
            assertFalse("Cloud root widget label leaked email: $lbl", lbl.orEmpty().contains("@"))
        }
        // Serialized configs with an explicitly stored label preserve it verbatim.
        assertEquals(
            "alice.secret@contoso.com",
            ShortcutWidgetConfig.parse("D|onedrive://alice.secret@contoso.com|alice.secret@contoso.com")?.label,
        )

        // Network server roots (SMB, WebDAV, FTP) default to neutral "Network share" without leaking IPs or hostnames.
        for (netRoot in listOf(
            "smb://192.168.1.50",
            "smb://office-nas.local:1445",
            "dav://intranet.local/ ",
            "davs://files.example.net:8443",
            "ftp://10.0.0.5",
            "ftps://ftp.local:2121",
        )) {
            assertEquals("Network share", ShortcutWidgets.defaultLabelForPath(netRoot.trim()))
        }
        assertEquals("Public", ShortcutWidgets.defaultLabelForPath("smb://office-nas.local/Public"))
        assertEquals("Docs", ShortcutWidgets.defaultLabelForPath("davs://files.example.net/Docs"))
        assertEquals("Network share", ShortcutWidgetConfig("smb://192.168.1.50", "", isDir = true).resolvedLabel())
        assertEquals("Office NAS", ShortcutWidgetConfig("smb://office-nas.local:1445", "Office NAS", isDir = true).resolvedLabel())
        assertEquals("Network share", ShortcutWidgetConfig.parse("D|davs://files.example.net:8443|")?.label)
    }

    @Test
    fun macVerificationIsDomainSeparatedAndTargetResolutionHandlesFilesAndFolders() {
        val secret = "test-secret-key-0123456789abcdef"
        val docPath = "/storage/emulated/0/Documents/spec.pdf"
        val folderPath = "/storage/emulated/0/Documents/Projects"
        val zipPath = "/storage/emulated/0/Download/bundle.zip"
        val apkPath = "/storage/emulated/0/Download/release.apk"
        val remoteFile = "onedrive://acc1/Specs/plan.docx"
        val remoteDir = "onedrive://acc1/Specs"
        val trash = "/storage/emulated/0/.Wayfinder-Trash"

        val mac1 = ShortcutWidgets.computeWidgetMac(secret, 10, docPath)
        val macOtherWidget = ShortcutWidgets.computeWidgetMac(secret, 11, docPath)
        val collectionItemMac = CollectionWidgets.computeItemMac(secret, WidgetCollection.Starred.id, docPath)
        assertNotEquals(mac1, macOtherWidget)
        assertNotEquals(mac1, collectionItemMac)
        assertTrue(ShortcutWidgets.verifyWidgetMac(secret, 10, docPath, mac1))
        assertFalse(ShortcutWidgets.verifyWidgetMac(secret, 11, docPath, mac1))
        assertFalse(ShortcutWidgets.verifyWidgetMac(secret, 10, docPath, collectionItemMac))
        assertFalse(ShortcutWidgets.verifyWidgetMac(secret, 0, docPath, mac1))
        assertFalse(ShortcutWidgets.verifyWidgetMac("", 10, docPath, mac1))

        fun resolve(
            widgetId: Int = 10,
            path: String,
            isDir: Boolean,
            storedPath: String = path,
            macOverride: String? = null,
        ): ShortcutWidgetAction? {
            val mac = macOverride ?: ShortcutWidgets.computeWidgetMac(secret, widgetId, path)
            val stored = ShortcutWidgetConfig(path = storedPath, label = FsPath.name(storedPath), isDir = isDir)
            return ShortcutWidgets.resolveTarget(
                secretKey = secret,
                appWidgetId = widgetId,
                targetPath = path,
                presentedMac = mac,
                storedConfig = stored,
                trashRoot = trash,
                isSafeLocalPath = { !it.contains("/data/data/") },
                isLocalDirectory = { it == folderPath },
            )
        }

        // Regular local file opens directly.
        assertEquals(ShortcutWidgetAction.OpenLocalFile(docPath), resolve(path = docPath, isDir = false))
        // Local folder opens in Wayfinder.
        assertEquals(ShortcutWidgetAction.OpenInWayfinder(folderPath, openFile = false), resolve(path = folderPath, isDir = true))
        // Browsable archive and APK open in Wayfinder.
        assertEquals(ShortcutWidgetAction.OpenInWayfinder(zipPath, openFile = false), resolve(path = zipPath, isDir = false))
        assertEquals(ShortcutWidgetAction.OpenInWayfinder(apkPath, openFile = false), resolve(path = apkPath, isDir = false))
        // Remote file opens via Wayfinder's openFile pipeline; remote folder opens directly in Wayfinder.
        assertEquals(ShortcutWidgetAction.OpenInWayfinder(remoteFile, openFile = true), resolve(path = remoteFile, isDir = false))
        assertEquals(ShortcutWidgetAction.OpenInWayfinder(remoteDir, openFile = false), resolve(path = remoteDir, isDir = true))

        // Stored config path mismatch, missing config, Trash path, and private path are rejected.
        assertNull(resolve(path = docPath, isDir = false, storedPath = folderPath))
        assertNull(
            ShortcutWidgets.resolveTarget(
                secretKey = secret,
                appWidgetId = 10,
                targetPath = docPath,
                presentedMac = mac1,
                storedConfig = null,
                trashRoot = trash,
                isSafeLocalPath = { true },
                isLocalDirectory = { false },
            ),
        )
        assertNull(resolve(path = "$trash/1/deleted.pdf", isDir = false))
        assertNull(resolve(path = "/data/data/com.droid.wayfinder/shared_prefs/secret.xml", isDir = false))

        // Archive-inner paths validate outer local archive safety via isSafeLocalPath.
        val unsafeZipInner = "/data/data/com.droid.wayfinder/files/secret.zip!/doc.pdf"
        val safeZipInner = "/storage/emulated/0/Download/archive.zip!/doc.pdf"
        assertNull(resolve(path = unsafeZipInner, isDir = false))
        assertEquals(
            ShortcutWidgetAction.OpenInWayfinder(safeZipInner, openFile = true),
            resolve(path = safeZipInner, isDir = false),
        )
    }
}
