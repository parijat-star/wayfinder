// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.data.FileInfo
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.ui.UiEvent
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Root mode in the view model. Every path here is readable without root, so no `su` is started. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class RootModeVmTest {
    private var h: VmHarness? = null
    private lateinit var outside: File

    @Before
    fun setUp() {
        MainActivity.hasAccessOverride = { true }
        outside = Files.createTempDirectory("wf-root-mode").toFile().canonicalFile
    }

    @After
    fun tearDown() {
        h?.close()
        h = null
        MainActivity.hasAccessOverride = null
        FileInfo.deleteTree(outside)
    }

    @Test
    fun typedPathsOutsideKnownStorageOpenOnlyInRootMode() {
        val t = VmHarness().also { h = it }
        val start = t.dir("Download")
        t.navigate(start.path)
        fun submit(path: String) {
            t.vm.setAddressEditing(true)
            t.vm.submitAddressInput(path, suggestionPath = null, userPickedSuggestion = false)
            t.settle()
        }
        submit(outside.path)
        assertEquals(start.path, t.s.active.path)

        Settings(t.app).rootAccess = true
        submit(outside.path)
        assertEquals(outside.path, t.s.active.path)
    }

    @Test
    fun rootTreeListsFoldersOutsideKnownStorageOnlyInRootMode() {
        val t = VmHarness().also { h = it }
        File(outside, "child").mkdirs()
        fun treeHasOutside() = outside.path in t.s.tree.expanded || outside.path in t.s.tree.children
        t.vm.toggleTree(outside.path)
        t.settle()
        assertFalse(treeHasOutside())

        Settings(t.app).rootAccess = true
        t.vm.toggleTree(outside.path)
        t.settle()
        assertEquals(listOf("child"), t.s.tree.children[outside.path]?.map { it.name })

        // Switching root off lists the tree again without it.
        t.vm.setRootAccess(false)
        t.settle()
        assertFalse(treeHasOutside())
    }

    @Test
    fun rootModeNeverSharesWayfindersOwnFiles() {
        val t = VmHarness().also { h = it }
        val prefs = File(t.app.applicationInfo.dataDir, "shared_prefs").apply { mkdirs() }
        val secret = File(prefs, "secret.xml").apply { writeText("token") }
        Settings(t.app).rootAccess = true
        t.navigate(prefs.path)
        assertEquals(prefs.path, t.s.active.path)
        t.vm.setSelection(setOf(secret.path))
        t.vm.share()
        t.until(what = "share refused") { "This file can't be shared" in t.toasts() }
        t.settle()
        assertTrue(t.events.none { it is UiEvent.Share })
    }
}
