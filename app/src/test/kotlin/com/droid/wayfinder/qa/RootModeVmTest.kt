// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.R
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FileInfo
import com.droid.wayfinder.data.FileSystem
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.LocalFileSystem
import com.droid.wayfinder.data.RootConnection
import com.droid.wayfinder.data.RootFileSystem
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.data.pipedRootHelper
import com.droid.wayfinder.ui.BrowserViewModel
import com.droid.wayfinder.ui.Dialog
import com.droid.wayfinder.ui.SharedUi
import com.droid.wayfinder.ui.UiEvent
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.channels.Channels
import java.nio.channels.Pipe
import java.nio.file.Files
import java.util.Collections
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Root mode in the view model, with a fake root helper: the machine's own `su` is never started. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class RootModeVmTest {
    private val open = mutableListOf<VmHarness>()
    private lateinit var outside: File

    /** What root was asked for. */
    private val asked: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Shows [BLOCKED], which doesn't exist here, as a folder with one file; everything else is the real file system. */
    private val rootFs = object : FileSystem by LocalFileSystem() {
        override fun list(path: String): List<FileEntry> {
            asked += path
            return if (path == BLOCKED) listOf(FileEntry("$BLOCKED/secret", "secret", isDir = false)) else LocalFileSystem().list(path)
        }

        override fun stat(path: String): FileEntry? {
            asked += path
            return if (FsPath.isWithin(BLOCKED, path)) FileEntry(path, FsPath.name(path), isDir = path == BLOCKED) else LocalFileSystem().stat(path)
        }
    }

    private fun window(vararg extras: Pair<String, Any?>) = VmHarness(mapOf(*extras)).also { open += it }

    private fun rootOn(t: VmHarness) {
        t.vm.setRootAccess(true)
        t.until(what = "root on") { t.s.rootAccess }
        t.settle()
    }

    private fun VmHarness.text(id: Int) = app.getString(id)

    @Before
    fun setUp() {
        MainActivity.hasAccessOverride = { true }
        RootFileSystem.instance = RootFileSystem { pipedRootHelper(rootFs) }
        outside = Files.createTempDirectory("wf-root-mode").toFile().canonicalFile
    }

    @After
    fun tearDown() {
        SharedUi.setRootAccess(false)
        open.forEach { it.close() }
        RootFileSystem.instance?.disconnect()
        RootFileSystem.instance = null
        MainActivity.hasAccessOverride = null
        FileInfo.deleteTree(outside)
    }

    @Test
    fun typedPathsOutsideKnownStorageOpenOnlyInRootMode() {
        val t = window()
        val start = t.dir("Download")
        t.navigate(start.path)
        fun submit(path: String) {
            t.vm.setAddressEditing(true)
            t.vm.submitAddressInput(path, suggestionPath = null, userPickedSuggestion = false)
            t.settle()
        }
        submit(outside.path)
        assertEquals(start.path, t.s.active.path)

        rootOn(t)
        submit(outside.path)
        assertEquals(outside.path, t.s.active.path)
        submit(BLOCKED)
        assertEquals(listOf("secret"), t.names())
        // Normal storage by its other name stays normal storage.
        submit("/sdcard/Download")
        assertEquals(start.path, t.s.active.path)
        assertFalse(t.vm.needsRoot(t.s.active.path))
    }

    @Test
    fun rootTreeListsFoldersOutsideKnownStorageOnlyInRootMode() {
        val t = window()
        File(outside, "child").mkdirs()
        fun treeHasOutside() = outside.path in t.s.tree.expanded || outside.path in t.s.tree.children
        t.vm.toggleTree(outside.path)
        t.settle()
        assertFalse(treeHasOutside())

        rootOn(t)
        t.vm.toggleTree(outside.path)
        t.until(what = "tree") { t.s.tree.children[outside.path]?.map { it.name } == listOf("child") }

        // Switching root off lists the tree again without it.
        t.vm.setRootAccess(false)
        t.until(what = "tree without root") { !treeHasOutside() }
    }

    @Test
    fun wayfindersOwnFilesStayClosed() {
        val t = window()
        val prefs = File(t.app.applicationInfo.dataDir, "shared_prefs").apply { mkdirs() }
        File(prefs, "secret.xml").writeText("token")
        rootOn(t)
        t.navigate(prefs.path)
        assertTrue(t.s.active.path != prefs.path || t.s.active.error != null)
        assertTrue(t.names().none { it == "secret.xml" })
        assertTrue(asked.none { FsPath.isWithin(prefs.path, it) })
    }

    /** `launchMode="standard"`: a VIEW from another app usually starts a new window with its path. */
    @Test
    fun aWindowAnotherAppOpenedNeverUsesRoot() {
        rootOn(window())
        val t = window(BrowserViewModel.EXTRA_NEW_WINDOW to true, BrowserViewModel.EXTRA_PATH to BLOCKED)
        asked.clear()
        fun assertClosed(what: String) {
            t.settle()
            assertTrue(what, t.s.tabs.filter { it.external }.all { it.entries.isEmpty() && it.error != null })
            assertEquals(what, emptyList<String>(), asked.toList())
        }
        assertTrue(t.s.active.external)
        assertClosed("cold start")
        t.vm.refreshAll()
        assertClosed("refresh")
        t.vm.duplicateTab(t.s.activeId)
        assertEquals(listOf(true, true), t.s.tabs.map { it.external })
        assertClosed("duplicate")
        t.vm.setQuery("sec")
        assertClosed("search")

        // Going there is the user's own choice, which gets its own tab.
        t.vm.setQuery("")
        t.navigate(BLOCKED)
        assertEquals(listOf("secret"), t.names())
        assertFalse(t.s.active.external)
    }

    @Test
    fun aPathAnotherAppSendsToARunningWindowNeverUsesRoot() {
        val t = window()
        rootOn(t)
        t.navigate(BLOCKED)
        asked.clear()
        t.vm.openExternalPath(BLOCKED)
        t.settle()
        assertTrue(t.s.active.external)
        assertEquals(emptyList<FileEntry>(), t.s.active.entries)
        assertEquals("the user's own tab is untouched", listOf("secret"), t.s.tabs.first { !it.external && it.path == BLOCKED }.entries.map { it.name })
        assertEquals(emptyList<String>(), asked.toList())
    }

    @Test
    fun rootTabsComeBackAfterARestartButNotOtherAppsTabs() {
        rootOn(window())
        Settings(open.first().app).apply { tabs = listOf(BLOCKED, outside.path); externalTabs = listOf(outside.path) }
        val t = window()
        assertEquals(listOf(BLOCKED to false, outside.path to true), t.s.tabs.map { it.path to it.external })
        assertEquals(listOf("secret"), t.names())

        Settings(t.app).externalTabs = listOf(BLOCKED, outside.path)
        assertTrue(window().s.tabs.none { it.path == BLOCKED })
    }

    @Test
    fun aFolderTheUserOpensInANewWindowUsesRoot() {
        rootOn(window())
        val t = window(BrowserViewModel.EXTRA_NEW_WINDOW to true, BrowserViewModel.EXTRA_PATH to BLOCKED, BrowserViewModel.EXTRA_USER_PATH to true)
        assertEquals(listOf("secret"), t.names())
    }

    @Test
    fun filePickersHaveNoRoot() {
        rootOn(window())
        asked.clear()
        val t = window(BrowserViewModel.EXTRA_PICKER to true)
        assertFalse(t.s.rootAccess)
        t.navigate(BLOCKED)
        assertTrue(t.names().isEmpty())
        assertEquals(emptyList<String>(), asked.toList())
    }

    @Test
    fun turningRootOffClosesRootFoldersInEveryWindow() {
        val first = window()
        rootOn(first)
        val second = window(BrowserViewModel.EXTRA_NEW_WINDOW to true)
        for (t in listOf(first, second)) { t.navigate(BLOCKED); assertEquals(listOf("secret"), t.names()) }
        val copy = File(first.app.cacheDir, "root-open/1/secret").apply { parentFile!!.mkdirs(); writeText("secret") }

        first.vm.setRootAccess(false)
        for (t in listOf(first, second)) {
            t.until(what = "root off") { !t.s.rootAccess && t.s.active.entries.isEmpty() && t.s.active.error != null }
        }
        first.until(what = "copies wiped") { !copy.exists() }
        asked.clear()
        second.vm.refreshAll()
        second.settle()
        assertEquals(emptyList<String>(), asked.toList())
    }

    @Test
    fun whileTheRootManagerAsksTheSwitchCanBeTurnedBack() {
        var prompts = 0
        RootFileSystem.instance = RootFileSystem {
            prompts++
            RootConnection(Channels.newInputStream(Pipe.open().source()), ByteArrayOutputStream()) // Never answers.
        }
        val t = window()
        t.vm.setRootAccess(true)
        t.vm.setRootAccess(true) // A double tap asks once.
        t.until(what = "asking") { t.s.rootStarting && prompts == 1 }
        t.vm.setRootAccess(false)
        t.until(what = "given up") { !t.s.rootStarting }
        t.settle()
        assertFalse(t.s.rootAccess || Settings(t.app).rootAccess)
        assertEquals(1, prompts)
        assertEquals("giving up isn't an error", emptyList<String>(), t.toasts())
    }

    @Test
    fun withoutSuTheSwitchStaysOffAndSaysWhy() {
        RootFileSystem.instance = RootFileSystem { throw IOException("no su") }
        val t = window()
        t.vm.setRootAccess(true)
        t.until(what = "refusal") { t.s.rootError != null }
        assertFalse(t.s.rootAccess || t.s.rootStarting || Settings(t.app).rootAccess)
        t.vm.setRootAccess(false)
        t.until(what = "the next choice clears it") { t.s.rootError == null }
    }

    @Test
    fun deletingDroppingAndUndoingInRootFoldersAskFirst() {
        val t = window()
        val file = t.file("Download/a.txt")
        val rootFile = File(outside, "b.txt").apply { writeText("b") }
        rootOn(t)

        t.navigate(outside.path)
        t.vm.setSelection(setOf(rootFile.path))
        t.vm.requestDelete()
        assertEquals(Dialog.Delete(listOf(rootFile.path), root = true), t.s.dialog)
        t.vm.dismissDialog()

        t.vm.dropOn(FsPath.TRASH_ROOT, listOf(rootFile.path), copy = false)
        t.until(what = "explained") { t.text(R.string.toast_root_no_trash) in t.toasts() }
        assertTrue(rootFile.exists())

        t.vm.dropOn(outside.path, listOf(file.path), copy = true)
        t.settle()
        val drop = t.s.dialog as Dialog.RootTransfer
        assertEquals(Dialog.RootTransfer(listOf(file.path), outside.path, move = false), drop)
        val copy = File(outside, "a.txt")
        assertFalse(copy.exists())
        t.vm.confirmRootTransfer(drop)
        t.until(what = "copied") { copy.exists() && t.s.canUndo }
        t.settle()

        t.vm.undo()
        assertEquals(Dialog.Delete(listOf(copy.path), root = true), t.s.dialog)
        assertTrue(copy.exists())
        t.vm.confirmDelete(listOf(copy.path))
        t.until(what = "undone") { !copy.exists() && !t.s.canUndo }
        assertTrue(file.exists())
    }

    @Test
    fun otherAppsGetCopiesAndArchivesSayWhyTheyStayClosed() {
        val t = window()
        val file = File(outside, "b.txt").apply { writeText("b") }
        val zip = File(outside, "c.zip").apply { writeText("zip") }
        rootOn(t)
        t.navigate(outside.path)
        t.vm.setSelection(setOf(file.path))
        t.vm.share()
        t.until(what = "shared") { t.events.any { it is UiEvent.Share } }
        val shared = File((t.events.first { it is UiEvent.Share } as UiEvent.Share).paths.single())
        assertTrue(FsPath.isWithin(File(t.app.cacheDir, "root-open").path, shared.path))
        assertEquals("b", shared.readText())

        t.vm.open(t.s.active.entries.single { it.path == zip.path })
        t.until(what = "explained") { t.text(R.string.toast_root_archive) in t.toasts() }
        assertEquals(outside.path, t.s.active.path)
    }

    private companion object { const val BLOCKED = "/data/adb" }
}
