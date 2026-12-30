// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * FIX-VERIFICATION PROBES against commit 91cc60e. Each test asserts the correct behavior; a failure
 * confirms a defect that survived (or was introduced by) the audit fixes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SafeFolderFixVerificationProbeTest {
  @get:Rule val temp = TemporaryFolder()

  private lateinit var storageRoot: File
  private lateinit var docsDir: File
  private lateinit var vaultRoot: File

  @Before
  fun setUp() {
    SafeFolderManager.clearInstancesForTesting()
    storageRoot = temp.newFolder("shared")
    docsDir = File(storageRoot, "Documents").apply { mkdirs() }
    vaultRoot = File(temp.newFolder("app_files"), SafeFolderManager.VAULT_DIR_NAME)
  }

  @After
  fun tearDown() {
    SafeFolderManager.clearInstancesForTesting()
  }

  private fun manager() =
    SafeFolderManager(vaultRoot, usableSpaceProvider = { 1L shl 34 }, freeSpaceHeadroomBytes = 0)

  private fun vaultFile(name: String): File? =
    vaultRoot.walkTopDown().firstOrNull { it.isFile && it.name == name }

  /**
   * V1 (C2 regression): a file rewritten in place (same size) while it is being copied must not be
   * deleted from the source when the vault only holds a torn/stale snapshot of it.
   */
  @Test
  fun v1_inPlaceSameSizeEditDuringCopyMustNotLoseTheEdit() = runBlocking {
    val src = File(docsDir, "Notes").apply { mkdirs() }
    val doc = File(src, "journal.db")
    val size = 48 * (1 shl 20)
    doc.outputStream().use { o ->
      val buf = ByteArray(1 shl 20) { 0x11 }
      repeat(48) { o.write(buf) }
    }
    val fired = AtomicBoolean(false)
    val writer = Thread {
      val deadline = System.currentTimeMillis() + 20_000
      while (System.currentTimeMillis() < deadline) {
        val copying =
          vaultRoot.walkTopDown().any {
            it.isFile && it.name == "journal.db" && it.length() in (2L shl 20) until size.toLong()
          }
        if (copying) {
          // Rewrite the already-copied first MiB in place (same total size) and bump mtime.
          RandomAccessFile(doc, "rw").use { raf ->
            raf.seek(0)
            raf.write(ByteArray(1 shl 20) { 0x55 })
          }
          doc.setLastModified(doc.lastModified() + 5_000)
          fired.set(true)
          return@Thread
        }
        Thread.sleep(1)
      }
    }
      .apply { start() }
    runCatching { manager().moveIntoSafeFolder(listOf(src.path), listOf(storageRoot.path)) }
    writer.join()
    assertTrue("race not triggered; rerun", fired.get())
    val sourceSurvived = doc.exists()
    val vaultHasEdit =
      vaultFile("journal.db")?.let { f -> f.inputStream().use { it.read() } == 0x55 } == true
    assertTrue(
      "DATA LOSS: in-place edit lost (source exists=$sourceSurvived, vault has edited bytes=$vaultHasEdit)",
      sourceSurvived || vaultHasEdit,
    )
  }

  /**
   * V2 (new): Forgot/corruption "Recreate lock" must only be possible when the record is truly
   * unreadable.
   */
  @Test
  fun v2_recreateLockMustRefuseWhenRecordIsStillReadable() {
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
        nowEpochMs = { 1L },
        nowElapsedMs = { 1L },
        bootCountProvider = { 1 },
      )
    assertTrue(auth.setup(SafeLockType.Pin, "482915", "482915"))
    encryptWorks = false // e.g. attacker fills internal storage so SharedPreferences.commit() fails
    val r = auth.verify("000000")
    encryptWorks = true // attacker frees space again
    val stillReadable = !auth.isCorrupted()
    val replaced = auth.recreateLockAfterCorruption(SafeLockType.Pin, "111111", "111111")
    assertTrue(
      "PIN REPLACEMENT BYPASS: verify()=$r, record readable=$stillReadable, recreateLockAfterCorruption accepted=$replaced",
      !(stillReadable && replaced),
    )
  }

  /**
   * V3: exported backup enforces the 4-char minimum floor while letting users choose shorter
   * passwords with a Weak advisory.
   */
  @Test
  fun v3_exportBackupEnforcesMinimumFloorAndRatesShortPasswordsWeak() = runBlocking {
    val m = manager()
    File(docsDir, "passport.jpg").writeText("PASSPORT")
    m.moveIntoSafeFolder(listOf(File(docsDir, "passport.jpg").path), listOf(storageRoot.path))
    val dl = File(storageRoot, "Download").apply { mkdirs() }
    val rejectedTooShort = runCatching {
      m.exportEncryptedBackupZip(dl, "abc", listOf(storageRoot.path))
    }
      .isFailure
    assertTrue(
      "Export must reject passwords shorter than ${SafeFolderAuth.MIN_EXPORT_PASSWORD_LENGTH} characters",
      rejectedTooShort,
    )
    assertTrue(
      "4-char password must be rated Weak (0)",
      SafeFolderAuth.exportPasswordStrength("abcd") == 0,
    )
    val zip = m.exportEncryptedBackupZip(dl, "abcd", listOf(storageRoot.path))
    assertTrue("User-chosen 4-char backup password must succeed", zip.isFile && zip.length() > 0L)
  }

  /** V4 (new): an encrypted backup must not reveal the names of the protected files. */
  @Test
  fun v4_exportBackupMustNotLeakFileNames() = runBlocking {
    val m = manager()
    File(docsDir, "divorce-settlement.pdf").writeText("PRIVATE")
    m.moveIntoSafeFolder(
      listOf(File(docsDir, "divorce-settlement.pdf").path),
      listOf(storageRoot.path),
    )
    val dl = File(storageRoot, "Download").apply { mkdirs() }
    val zip =
      m.exportEncryptedBackupZip(dl, "correct horse battery staple", listOf(storageRoot.path))
    // Read the raw archive bytes (no password): ZIP local/central headers store entry names in
    // plaintext.
    val raw = String(zip.readBytes(), Charsets.ISO_8859_1)
    val leaked = raw.contains("divorce-settlement.pdf")
    assertTrue(
      "METADATA LEAK: the file name 'divorce-settlement.pdf' is readable in the encrypted backup without the password",
      !leaked,
    )
  }
}
