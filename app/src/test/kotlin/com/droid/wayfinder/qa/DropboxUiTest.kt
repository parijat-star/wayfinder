// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.app.Application
import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.data.ColorTag
import com.droid.wayfinder.data.DropboxAccount
import com.droid.wayfinder.data.DropboxAccountStore
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.Marks
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.data.ShortcutWidgetConfig
import com.droid.wayfinder.ui.AppState
import com.droid.wayfinder.ui.BrowserViewModel
import com.droid.wayfinder.ui.ConnectDropboxDialog
import com.droid.wayfinder.ui.SharedUi
import com.droid.wayfinder.ui.Sidebar
import com.droid.wayfinder.ui.TabState
import com.droid.wayfinder.ui.paletteFolders
import com.droid.wayfinder.ui.theme.WayfinderTheme
import com.droid.wayfinder.widget.ShortcutWidgetStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-xhdpi")
class DropboxUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences(DropboxAccountStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
        ShortcutWidgetStore(app).clearAllForTests()
        SharedUi.init(app)
    }

    @After
    fun tearDown() {
        app.getSharedPreferences(DropboxAccountStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
        ShortcutWidgetStore(app).clearAllForTests()
        SharedUi.init(app)
    }

    @Test
    fun sidebarRendersConnectedDropboxPersonalAndTeamAccountsWithBreadcrumbs() {
        val vm = BrowserViewModel(app, SavedStateHandle())
        val personal = DropboxAccount(
            accountId = "alex@example.com",
            email = "alex@example.com",
            displayName = "Alex",
            aliasLabel = "Dropbox · Personal",
            accountType = "pro",
            quotaUsed = 12_884_901_888L,
            quotaTotal = 2_199_023_255_552L,
            appKey = "wayfinderappkey1",
        )
        val team = DropboxAccount(
            accountId = "alex@studio.io",
            email = "alex@studio.io",
            displayName = "Alex Studio",
            accountType = "business",
            rootNamespaceId = "99887766",
            quotaUsed = 107_374_182_400L,
            quotaTotal = 5_497_558_138_880L,
            appKey = "wayfinderappkey1",
        )
        val stateWithAccounts = AppState(
            tabs = listOf(TabState(id = 1L, path = "dropbox://alex@example.com/Design/2026")),
            activeId = 1L,
            dropboxAccounts = listOf(personal, team),
        )

        val crumbs = FsPath.breadcrumbs("dropbox://alex@example.com/Design/2026", stateWithAccounts.rootLabels)
        assertEquals(
            listOf(
                "Dropbox · Personal" to "dropbox://alex@example.com",
                "Design" to "dropbox://alex@example.com/Design",
                "2026" to "dropbox://alex@example.com/Design/2026",
            ),
            crumbs,
        )

        composeRule.setContent {
            WayfinderTheme(dark = false) {
                Box(Modifier.size(width = 320.dp, height = 960.dp)) {
                    Sidebar(vm = vm, s = stateWithAccounts, modifier = Modifier.size(width = 300.dp, height = 960.dp))
                }
            }
        }

        composeRule.onNodeWithText("Dropbox").assertIsDisplayed()
        composeRule.onNodeWithText("Beta", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("Dropbox · Personal").assertIsDisplayed()
        composeRule.onNodeWithText("Dropbox · Team").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Add Dropbox account").assertIsDisplayed()
    }

    @Test
    fun connectDropboxDialogValidatesAppKeyAndSupportsPasteSignInCodeFlow() {
        val vm = BrowserViewModel(app, SavedStateHandle())
        vm.showConnectDropboxDialog()

        composeRule.setContent {
            val s by vm.state.collectAsState()
            WayfinderTheme(dark = true) {
                ConnectDropboxDialog(vm = vm, s = s)
            }
        }

        composeRule.onNodeWithText("Connect Dropbox").assertIsDisplayed()
        composeRule.onNodeWithText("Beta", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText(
            "Beta: Shared sign-in currently supports up to 50 tester accounts.",
            substring = true,
        ).assertIsDisplayed()
        // Out of the box, the bundled Public App Key enables 1-click sign-in immediately
        assertEquals("prf937kdbc0vpc5", vm.state.value.dropboxDefaultAppKey)
        composeRule.onNodeWithText("Sign in with Dropbox").assertIsEnabled()

        // Expand Advanced to test custom App Key validation
        composeRule.onNodeWithText("Advanced: Custom Dropbox App Key").performClick()
        composeRule.onNodeWithText("Dropbox App Key").performTextClearance()
        composeRule.onNodeWithText("Sign in with Dropbox").assertIsNotEnabled()

        // Enter valid App Key -> Sign in button re-enables
        composeRule.onNodeWithText("Dropbox App Key").performTextInput("wayfinderappkey1")
        composeRule.onNodeWithText("Sign in with Dropbox").assertIsEnabled()

        // Switch to Paste Sign-In Code mode -> starts PKCE session and unlocks Authorization Code input
        composeRule.onNodeWithText("Paste Sign-In Code").performClick()
        composeRule.onNodeWithText("Get Sign-In Code").assertIsEnabled()
        composeRule.onNodeWithText("Get Sign-In Code").performClick()

        assertNotNull(vm.state.value.dropboxCodeSession)
        composeRule.onNodeWithText("Complete Sign-In").assertIsNotEnabled()

        composeRule.onNodeWithText("Authorization Code").performTextInput("VALID_DBX_AUTH_CODE_123")
        composeRule.onNodeWithText("Complete Sign-In").assertIsEnabled()
    }

    @Test
    fun sameEmailWorkspacesDisambiguateByTeamNameAndHideOpaqueAccountIds() {
        val vm = BrowserViewModel(app, SavedStateHandle())
        val acmeKey = DropboxAccountStore.accountKeyForDropboxId("dbid:ACME_1")
        val betaKey = DropboxAccountStore.accountKeyForDropboxId("dbid:BETA_2")
        val acme = DropboxAccount(
            accountId = acmeKey,
            email = "alex@example.com",
            accountType = "business",
            rootNamespaceId = "111",
            appKey = "wayfinderappkey1",
            dropboxAccountId = "dbid:ACME_1",
            teamName = "Acme Corp",
            teamId = "dbtid:1",
        )
        val beta = DropboxAccount(
            accountId = betaKey,
            email = "alex@example.com",
            accountType = "business",
            rootNamespaceId = "222",
            appKey = "wayfinderappkey1",
            dropboxAccountId = "dbid:BETA_2",
            teamName = "Beta Lab",
            teamId = "dbtid:2",
        )
        val state = AppState(
            tabs = listOf(TabState(id = 1L, path = "dropbox://$acmeKey/Specs")),
            activeId = 1L,
            dropboxAccounts = listOf(acme, beta),
            pins = listOf("dropbox://$acmeKey/Specs"),
        )

        val folders = paletteFolders(vm, state)
        val dropboxItems = folders.filter { it.description.startsWith("Dropbox •") || it.name == "Specs" }
        assertTrue(dropboxItems.isNotEmpty())
        assertTrue(dropboxItems.any { it.name == "Dropbox · Acme Corp" && it.description == "Dropbox • alex@example.com" })
        assertTrue(dropboxItems.any { it.name == "Dropbox · Beta Lab" && it.description == "Dropbox • alex@example.com" })
        assertTrue(dropboxItems.any { it.name == "Specs" && it.description.contains("Dropbox · Acme Corp/Specs") })
        assertTrue(dropboxItems.none { it.description.contains("dbid-") || it.description.contains("dropbox://") })

        composeRule.setContent {
            WayfinderTheme(dark = false) {
                Box(Modifier.size(width = 960.dp, height = 960.dp)) {
                    Sidebar(vm = vm, s = state, modifier = Modifier.size(width = 300.dp, height = 960.dp))
                    ConnectDropboxDialog(vm = vm, s = state, reauthAccountId = acmeKey)
                }
            }
        }

        composeRule.onNodeWithText("Dropbox · Acme Corp").assertIsDisplayed()
        composeRule.onNodeWithText("Dropbox · Beta Lab").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Sign out Dropbox · Acme Corp (alex@example.com)").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Sign out Dropbox · Beta Lab (alex@example.com)").assertIsDisplayed()
        composeRule.onNodeWithText("Sign in to Dropbox · Acme Corp (alex@example.com)").assertIsDisplayed()
    }

    @Test
    fun remapDropboxAccountPathsUpdatesTabsPinsMarksAndPreservesShortcutWidgetLabel() {
        val settings = Settings(app)
        val newKey = DropboxAccountStore.accountKeyForDropboxId("dbid:MIGRATED_1")
        settings.tabs = listOf("dropbox://alex@example.com/Design")
        settings.pins = listOf("dropbox://alex@example.com/Design", "dropbox://alex@example.com.other/Keep")
        SharedUi.init(app)
        SharedUi.updateMarks {
            Marks(
                starred = setOf("dropbox://alex@example.com/Design/spec.pdf"),
                tags = mapOf("dropbox://alex@example.com/Design/spec.pdf" to setOf(ColorTag.Spec)),
            )
        }
        val widgetStore = ShortcutWidgetStore(app)
        widgetStore.save(
            42,
            ShortcutWidgetConfig(path = "dropbox://alex@example.com", label = "alex@example.com", isDir = true),
        )
        DropboxAccountStore(app).save(
            DropboxAccount(accountId = "alex@example.com", email = "alex@example.com", appKey = "wayfinderappkey1"),
            com.droid.wayfinder.data.DropboxTokens("", "", 0L),
        )

        val vm = BrowserViewModel(app, SavedStateHandle())
        try {
            vm.remapDropboxAccountPaths("alex@example.com", newKey)
            assertEquals(listOf("dropbox://$newKey/Design"), settings.tabs)
            assertEquals("dropbox://$newKey/Design", vm.state.value.tabs.first().path)
            assertTrue(settings.pins.orEmpty().contains("dropbox://$newKey/Design"))
            assertTrue(settings.pins.orEmpty().contains("dropbox://alex@example.com.other/Keep"))
            assertTrue(SharedUi.marks.value.starred.contains("dropbox://$newKey/Design/spec.pdf"))
            assertEquals(setOf(ColorTag.Spec), SharedUi.marks.value.tags["dropbox://$newKey/Design/spec.pdf"])
            val migratedWidget = widgetStore.load(42)
            assertNotNull(migratedWidget)
            assertEquals("dropbox://$newKey", migratedWidget!!.path)
            assertEquals("alex@example.com", migratedWidget.label)
            assertFalse(migratedWidget.label.contains("dbid-"))
        } finally {
            vm.javaClass.getDeclaredMethod("onCleared").apply { isAccessible = true }.invoke(vm)
        }
    }
}
