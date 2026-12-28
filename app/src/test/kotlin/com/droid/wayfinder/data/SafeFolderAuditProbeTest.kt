// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Audit proof & regression tests covering Safe Folder data-loss, security, and edge-case findings
 * (C1, C2, C4, H2, H3, H4, H5, H6, M1, M2, M4, M5, M6, M8, L1, L2, L3, L5, L6).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SafeFolderAuditProbeTest {
  @get:Rule val temp = TemporaryFolder()

  private lateinit var storageRoot: File
  private lateinit var docsDir: File
  private lateinit var dlDir: File
  private lateinit var vaultRoot: File

  @Before
  fun setUp() {
    SafeFolderManager.clearInstancesForTesting()
    SafeFolderDragGrantRegistry.clearForTesting()
    storageRoot = temp.newFolder("shared")
    docsDir = File(storageRoot, "Documents").apply { mkdirs() }
    dlDir = File(storageRoot, "Download").apply { mkdirs() }
    vaultRoot = File(temp.newFolder("app_files"), SafeFolderManager.VAULT_DIR_NAME)
  }

  @After
  fun tearDown() {
    SafeFolderManager.clearInstancesForTesting()
    SafeFolderDragGrantRegistry.clearForTesting()
  }

  private fun manager(
    usableSpace: () -> Long = { 1L shl 34 },
    headroom: Long = 0L,
  ) =
    SafeFolderManager(
      vaultRoot,
      usableSpaceProvider = { usableSpace() },
      freeSpaceHeadroomBytes = headroom,
    )

  private fun vaultContains(name: String): Boolean =
    vaultRoot.walkTopDown().any { it.isFile && it.name == name }

  /** P1 (C1): a partially-failed source delete must never also delete the verified vault copy. */
  @Test
  fun probe1_partialSourceDeleteFailureMustNotLoseData() = runBlocking {
    val src = File(docsDir, "Taxes").apply { mkdirs() }
    File(src, "a_return.pdf").writeText("RETURN-2025")
    val locked = File(src, "z_locked").apply { mkdirs() }
    File(locked, "b_w2.pdf").writeText("W2")
    locked.setWritable(false, false) // children of this dir cannot be unlinked -> delete is partial
    var threw = false
    try {
      manager().moveIntoSafeFolder(listOf(src.path), listOf(storageRoot.path))
    } catch (e: IOException) {
      threw = true
    } finally {
      locked.setWritable(true, true)
    }
    val inSource = File(src, "a_return.pdf").exists()
    val inVault = vaultContains("a_return.pdf")
    assertTrue("move should have failed (threw=$threw)", threw)
    assertTrue(
      "DATA LOSS: a_return.pdf exists neither in source ($inSource) nor in vault ($inVault)",
      inSource || inVault,
    )
  }

  /**
   * P2 (H3): `safe://<name>` addressing must not silently pick an arbitrary item when two top-level
   * items share a name.
   */
  @Test
  fun probe2_ambiguousTopLevelNameMustNotDeleteArbitraryItem() = runBlocking {
    val m = manager()
    File(docsDir, "id.jpg").writeText("FROM-DOCS")
    File(dlDir, "id.jpg").writeText("FROM-DOWNLOADS")
    m.moveIntoSafeFolder(
      listOf(File(docsDir, "id.jpg").path, File(dlDir, "id.jpg").path),
      listOf(storageRoot.path),
    )
    val fs = SafeFileSystem(m, null) { true }
    val deleted = runCatching { fs.delete("safe://id.jpg") }.isSuccess
    val remaining = m.list(FsPath.SAFE_ROOT).size
    assertTrue(
      "AMBIGUITY: delete(\"safe://id.jpg\") succeeded=$deleted and removed an arbitrary one of two same-named items (remaining=$remaining)",
      !deleted && remaining == 2,
    )
  }

  /**
   * P6 (C2): a file written into the source folder after the copy started must not be deleted with
   * the source.
   */
  @Test
  fun probe6_filesCreatedInSourceDuringMoveMustNotBeDeleted() = runBlocking {
    val src = File(docsDir, "Camera").apply { mkdirs() }
    val big = File(src, "video.mp4")
    big.outputStream().use { o ->
      val buf = ByteArray(1 shl 20)
      repeat(48) { o.write(buf) }
    }
    val expected = big.length()
    val late = File(src, "new_photo.jpg")
    val fired = java.util.concurrent.atomic.AtomicBoolean(false)
    val writer = Thread {
      val deadline = System.currentTimeMillis() + 20_000
      while (System.currentTimeMillis() < deadline) {
        val copying =
          vaultRoot.walkTopDown().any {
            it.isFile && it.name == "video.mp4" && it.length() in 1 until expected
          }
        if (copying) {
          late.writeText("taken while the move was running")
          fired.set(true)
          return@Thread
        }
        Thread.sleep(1)
      }
    }
      .apply { start() }
    manager().moveIntoSafeFolder(listOf(src.path), listOf(storageRoot.path))
    writer.join()
    assertTrue("race not triggered; rerun", fired.get())
    val survived = late.exists() || vaultContains("new_photo.jpg")
    assertTrue(
      "DATA LOSS: new_photo.jpg (created mid-move) is in neither source nor vault",
      survived,
    )
  }

  /**
   * P3 (H4): if the failed-attempt counter cannot be persisted, verification must fail closed (no
   * unlimited guessing).
   */
  @Test
  fun probe3_bruteForceCounterMustFailClosedWhenPersistFails() {
    val ctx = ApplicationProvider.getApplicationContext<Context>()
    ctx
      .getSharedPreferences(SafeFolderAuth.PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .clear()
      .commit()
    val real = JceAesGcmTestCipher()
    var encryptWorks = true
    val flaky =
      object : TokenCipher {
        override fun encrypt(plain: String): String? =
          if (encryptWorks) real.encrypt(plain) else null

        override fun decrypt(encoded: String): String? = real.decrypt(encoded)
      }
    val auth =
      SafeFolderAuth(
        ctx,
        flaky,
        iterations = 1_000,
        nowEpochMs = { 1_700_000_000_000L },
        nowElapsedMs = { 500_000L },
      )
    assertTrue(auth.setup(SafeLockType.Pin, "4815", "4815"))
    encryptWorks = false // e.g. transient Keystore failure
    val results = (0 until 30).map { i -> auth.verify("%04d".format(i)) }
    val everThrottled = results.any {
      it is SafeVerifyResult.CooldownActive || it is SafeVerifyResult.StorageCorrupted
    }
    assertTrue(
      "RATE LIMIT BYPASS: 30 wrong PINs accepted without cooldown when counter persist fails: ${results.distinct()}",
      everThrottled,
    )
  }

  /**
   * C4: forContext returns a single process-wide manager, recovery is non-destructive and skips
   * active slots.
   */
  @Test
  fun c4_singletonManagerAndNonDestructiveRecoveryPromoteCommittedPayloads() = runBlocking {
    val ctx = ApplicationProvider.getApplicationContext<Context>()
    assertSame(SafeFolderManager.forContext(ctx), SafeFolderManager.forContext(ctx))

    val m = manager()
    // Case 1: power loss after .meta commit but before .staging unlink -> MUST promote!
    val slot1 = File(m.itemsDir, "slot_" + "1".repeat(32)).apply { mkdirs() }
    File(slot1, "payload").apply { mkdirs() }.let { File(it, "committed.pdf").writeText("KEEP-1") }
    File(slot1, ".meta")
      .writeText(
        """{"v":1,"rootName":"committed.pdf","origPath":"","addedAtMs":1,"origModifiedMs":1,"isDir":false}""",
      )
    File(slot1, ".staging")
      .writeText(
        """{"v":1,"rootName":"committed.pdf","origPath":"","origModifiedMs":1,"isDir":false,"copyOnly":false}""",
      )

    // Case 2: power loss dropped .meta on committed slot (no .staging) -> MUST reconstruct .meta!
    val slot2 = File(m.itemsDir, "slot_" + "2".repeat(32)).apply { mkdirs() }
    File(slot2, "payload").apply { mkdirs() }.let { File(it, "recovered.txt").writeText("KEEP-2") }

    // Case 3: power loss while .staging present and local origPath is ALREADY gone -> MUST promote!
    val missingOrig = File(docsDir, "already_deleted.txt").path
    val slot3 = File(m.itemsDir, "slot_" + "3".repeat(32)).apply { mkdirs() }
    File(slot3, "payload")
      .apply { mkdirs() }
      .let { File(it, "already_deleted.txt").writeText("KEEP-3") }
    File(slot3, ".staging")
      .writeText(
        """{"v":1,"rootName":"already_deleted.txt","origPath":"$missingOrig","origModifiedMs":1,"isDir":false,"copyOnly":false}""",
      )

    // Case 4: incomplete .staging where local origPath STILL exists -> safe to sweep!
    val existingOrig = File(docsDir, "still_here.txt").apply { writeText("ORIG") }
    val slot4 = File(m.itemsDir, "slot_" + "4".repeat(32)).apply { mkdirs() }
    File(slot4, "payload")
      .apply { mkdirs() }
      .let { File(it, "still_here.txt").writeText("PARTIAL") }
    File(slot4, ".staging")
      .writeText(
        """{"v":1,"rootName":"still_here.txt","origPath":"${existingOrig.path}","origModifiedMs":1,"isDir":false,"copyOnly":false}""",
      )

    m.recoverIncompleteTransfers(knownStorageRoots = listOf(storageRoot.path), force = true)
    val listedNames = m.list(FsPath.SAFE_ROOT).map { it.name }.toSet()
    assertEquals(setOf("committed.pdf", "recovered.txt", "already_deleted.txt"), listedNames)
    assertFalse("Incomplete slot whose original still exists should be swept", slot4.exists())

    // Concurrent recovery during an active move-in must never touch the active slot.
    val bigFile =
      File(docsDir, "concurrent.bin").apply { writeBytes(ByteArray(4 * 1024 * 1024) { 0x33 }) }
    val moveJob = async { m.moveIntoSafeFolder(listOf(bigFile.path), listOf(storageRoot.path)) }
    repeat(5) {
      m.recoverIncompleteTransfers(knownStorageRoots = listOf(storageRoot.path), force = true)
      Thread.sleep(2)
    }
    val moved = moveJob.await()
    assertEquals(1, moved.size)
    assertTrue(vaultContains("concurrent.bin"))
  }

  /** H2: multi-item partial failure preserves succeeded items in SafeFolderPartialMoveException. */
  @Test
  fun h2_partialBatchMoveCarriesSucceededItemsAndFailures() = runBlocking {
    val m = manager()
    val good = File(docsDir, "good.txt").apply { writeText("GOOD-DATA") }
    val badAndroid =
      File(storageRoot, "Android/data/other.app/file.bin").apply {
        parentFile?.mkdirs()
        writeText("APP-DATA")
      }

    try {
      m.moveIntoSafeFolder(listOf(good.path, badAndroid.path), listOf(storageRoot.path))
      fail("Expected SafeFolderPartialMoveException")
    } catch (e: SafeFolderPartialMoveException) {
      assertEquals(1, e.moved.size)
      assertEquals("good.txt", e.moved.single().name)
      assertEquals(1, e.failures.size)
      assertFalse("Succeeded file must have moved out of public storage", good.exists())
      assertTrue("Blocked Android/data file must remain untouched", badAndroid.isFile)
      assertTrue("Succeeded file must be in vault", vaultContains("good.txt"))
    }
  }

  /**
   * H4 + L4 + L6: exponential escalation, reboot clock-skew immunity, weak-PIN check,
   * InvalidNewCredential.
   */
  @Test
  fun h4_l4_l6_authHardeningEscalationRebootAndInvalidNewCredential() {
    assertEquals(600_000, SafeFolderAuth.DEFAULT_PBKDF2_ITERATIONS)
    assertTrue(SafeFolderAuth.isWeakPin(SafeLockType.Pin, "1234"))
    assertFalse(SafeFolderAuth.isWeakPin(SafeLockType.Pin, "123456"))

    val ctx = ApplicationProvider.getApplicationContext<Context>()
    ctx
      .getSharedPreferences(SafeFolderAuth.PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .clear()
      .commit()
    var epoch = 1_700_000_000_000L
    var elapsed = 100_000L
    var bootCount = 7
    val auth =
      SafeFolderAuth(
        context = ctx,
        cipher = JceAesGcmTestCipher(),
        iterations = 1_000,
        nowEpochMs = { epoch },
        nowElapsedMs = { elapsed },
        bootCountProvider = { bootCount },
      )
    assertTrue(auth.setup(SafeLockType.Pin, "987654", "987654"))

    // L6: invalid new credential returns InvalidNewCredential rather than WrongCredential(0,0).
    val invalidNew = auth.changeLock("987654", SafeLockType.Pin, "12", "12")
    assertTrue(invalidNew is SafeVerifyResult.InvalidNewCredential)

    // Exponential escalation: 5->30s, 10->1m, 15->5m, 20->15m, 25->1h, 30->4h.
    assertEquals(30_000L, SafeFolderAuth.cooldownDurationForFailures(5))
    assertEquals(60_000L, SafeFolderAuth.cooldownDurationForFailures(10))
    assertEquals(300_000L, SafeFolderAuth.cooldownDurationForFailures(15))
    assertEquals(900_000L, SafeFolderAuth.cooldownDurationForFailures(20))
    assertEquals(3_600_000L, SafeFolderAuth.cooldownDurationForFailures(25))
    assertEquals(14_400_000L, SafeFolderAuth.cooldownDurationForFailures(30))

    // Trigger 30s cooldown, then simulate device reboot + wall clock jumped +1 day forward:
    // cooldown must NOT be bypassed by wall-clock manipulation!
    repeat(5) { auth.verify("000000") }
    assertEquals(30_000L, auth.remainingCooldownMs())
    bootCount = 8
    elapsed = 5_000L
    epoch += 86_400_000L
    assertEquals(30_000L, auth.remainingCooldownMs())
    assertTrue(auth.verify("987654") is SafeVerifyResult.CooldownActive)
  }

  /**
   * H5 + L1 + L5 + M8: hidden volume staging cleanup, explicitDestDir validation, and accurate
   * isDir flag.
   */
  @Test
  fun h5_m8_l1_stagingCleanupExplicitDestValidationAndIsDirFlag() = runBlocking {
    val m = manager()
    val folder = File(docsDir, "Trips").apply { mkdirs() }
    File(folder, "itinerary.txt").writeText("Day 1")
    val moved = m.moveIntoSafeFolder(listOf(folder.path), listOf(storageRoot.path)).single()

    // M8: explicitDestDir pointing to Android/data or outside valid roots must be rejected.
    val badDest = File(storageRoot, "Android/data/evil").apply { mkdirs() }
    try {
      m.moveOutOfSafeFolder(
        listOf(moved.safePath),
        dlDir,
        listOf(storageRoot.path),
        explicitDestDir = badDest,
      )
      fail("Expected unsafe explicitDestDir to be rejected")
    } catch (_: IOException) {
      // Expected
    }

    // H5: orphaned staging fragment in <root>/.wayfinder-staging/ is swept by recovery.
    val volStaging = File(storageRoot, SafeFolderManager.VOLUME_STAGING_DIR_NAME).apply { mkdirs() }
    val staleFrag = File(volStaging, "stage_deadbeef.tmp").apply { writeText("orphaned plaintext") }
    m.recoverIncompleteTransfers(knownStorageRoots = listOf(storageRoot.path), force = true)
    assertFalse("Orphaned staging fragment must be swept on startup", staleFrag.exists())

    // L1: restored folder reports isDir = true (previously always false because checked after
    // delete!).
    val restored =
      m.moveOutOfSafeFolder(listOf(moved.safePath), dlDir, listOf(storageRoot.path)).single()
    assertTrue("Restored folder must report isDir=true", restored.isDir)
    assertTrue(File(volStaging, ".nomedia").exists())
  }

  /**
   * H6: AES-256 encrypted backup ZIP export & Keystore-corruption lock recreation preserve files.
   */
  @Test
  fun h6_encryptedZipExportAndCorruptedLockRecreation() = runBlocking {
    val m = manager()
    val doc = File(docsDir, "secret.txt").apply { writeText("TOP-SECRET-CONTENT") }
    m.moveIntoSafeFolder(listOf(doc.path), listOf(storageRoot.path))

    val exportedZip =
      m.exportEncryptedBackupZip(
        destDir = dlDir,
        password = "ExportPass#2026",
        validRestoreRoots = listOf(storageRoot.path),
      )
    assertTrue(exportedZip.isFile)
    assertTrue("Original item must remain in Safe Folder after export", vaultContains("secret.txt"))

    // Verify the exported ZIP requires the password and decrypts cleanly via Wayfinder's
    // ZipFileSystem.
    val zipFs = ZipFileSystem()
    val innerPath = "${exportedZip.path}!/secret.txt"
    assertTrue(zipFs.needsPassword(innerPath))
    zipFs.setPassword(exportedZip.path, "ExportPass#2026")
    val extractedText = zipFs.openInput(innerPath).bufferedReader().use { it.readText() }
    assertEquals("TOP-SECRET-CONTENT", extractedText)

    // Verify Keystore corruption recovery keeps files intact while resetting only the lock
    // verifier.
    val ctx = ApplicationProvider.getApplicationContext<Context>()
    ctx
      .getSharedPreferences(SafeFolderAuth.PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .clear()
      .commit()
    val auth = SafeFolderAuth(ctx, JceAesGcmTestCipher(), iterations = 1_000)
    assertTrue(auth.setup(SafeLockType.Pin, "1111", "1111"))
    ctx
      .getSharedPreferences(SafeFolderAuth.PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString("auth_record_v1", "corrupted")
      .commit()
    assertTrue(auth.isCorrupted())
    assertTrue(
      auth.recreateLockAfterCorruption(SafeLockType.Password, "Recovered99!", "Recovered99!"),
    )
    assertEquals(SafeVerifyResult.Verified, auth.verify("Recovered99!"))
    assertTrue(
      "Files must remain intact after recreating corrupted lock",
      vaultContains("secret.txt"),
    )
  }

  /**
   * M5 + M6 + M2 + M4 + L2 + L3: copyOnly, single-phase subfolder move-in with origin, Android/
   * block, headroom, activeTab remap, index exclusion.
   */
  @Test
  fun m5_m6_m2_m4_l2_l3_hardeningChecks() = runBlocking {
    val m = manager()

    // M2: Android/** is blocked; top-level standard folders are flagged.
    assertTrue(
      SafeFolderManager.isStandardTopLevelFolder(
        File(storageRoot, "DCIM").path,
        listOf(storageRoot.path),
      ),
    )
    assertFalse(
      SafeFolderManager.isStandardTopLevelFolder(
        File(docsDir, "nested.txt").path,
        listOf(storageRoot.path),
      ),
    )

    // M5: copyOnly keeps original file intact while adding to Safe Folder.
    val orig = File(docsDir, "keep_copy.txt").apply { writeText("COPY-ME") }
    val copied =
      m.moveIntoSafeFolder(listOf(orig.path), listOf(storageRoot.path), copyOnly = true).single()
    assertTrue("copyOnly must preserve the original source file", orig.isFile)
    assertTrue(copied.copyOnly)
    assertTrue(vaultContains("keep_copy.txt"))

    // M6: direct single-phase move into a Safe Folder subfolder preserves the item's true original
    // path.
    val subFolderSafe = m.mkdir("${FsPath.SAFE_ROOT}TaxArchive")
    val receipt = File(dlDir, "invoice.txt").apply { writeText("INV-99") }
    val movedIntoSub =
      m.moveIntoSafeFolder(
          sources = listOf(receipt.path),
          validLocalOriginRoots = listOf(storageRoot.path),
          targetSafeDir = subFolderSafe,
          copyOnly = false,
        )
        .single()
    assertFalse(receipt.exists())
    assertEquals(receipt.path, m.originalPathOf(movedIntoSub.safePath))
    val restored =
      m.moveOutOfSafeFolder(listOf(movedIntoSub.safePath), docsDir, listOf(storageRoot.path))
        .single()
    assertEquals(receipt.path, restored.restoredPath)
    assertEquals("INV-99", File(restored.restoredPath).readText())

    // M4: streaming write re-checks vault headroom periodically.
    var avail = 4 * 1024 * 1024L
    val tightManager = manager(usableSpace = { avail }, headroom = 2 * 1024 * 1024L)
    val out = tightManager.openOutput("${FsPath.SAFE_ROOT}stream.bin")
    try {
      avail = 512 * 1024L
      out.write(ByteArray(2 * 1024 * 1024))
      fail("Expected SafeFolderInsufficientSpaceException during streaming write")
    } catch (_: SafeFolderInsufficientSpaceException) {
      (out as? AbortableOutputStream)?.abort()
    }

    // L2: Settings.saveTabsAndActive remaps activeTab accurately when safe:// tabs are filtered
    // out.
    val ctx = ApplicationProvider.getApplicationContext<Context>()
    val settings = Settings(ctx)
    settings.saveTabsAndActive(
      rawTabs = listOf(FsPath.SAFE_ROOT, docsDir.path, dlDir.path),
      rawActiveIndex = 2,
    )
    assertEquals(listOf(docsDir.path, dlDir.path), settings.tabs)
    assertEquals(1, settings.activeTab)

    // L3: isExcludedFromIndexes never falsely hides ordinary public folders named "safe_folder".
    assertFalse(
      SafeFolderManager.isExcludedFromIndexes(File(storageRoot, "safe_folder/my_doc.txt").path),
    )
    assertTrue(SafeFolderManager.isExcludedFromIndexes(FsPath.SAFE_ROOT))
    assertTrue(SafeFolderManager.isExcludedFromIndexes(File(vaultRoot, "items/slot_x/a.txt").path))
    assertTrue(
      SafeFolderManager.isExcludedFromIndexes(
        "/data/user/0/com.droid.wayfinder/files/safe_folder/items/a",
      ),
    )
  }
}
