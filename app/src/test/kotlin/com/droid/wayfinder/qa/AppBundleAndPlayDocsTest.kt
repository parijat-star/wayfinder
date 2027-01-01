// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class AppBundleAndPlayDocsTest {

  private fun projectRoot(): File =
    sequenceOf(File("."), File(".."))
      .map { it.canonicalFile }
      .first { File(it, "app/build.gradle.kts").isFile }

  private fun extractFencedBlock(markdown: String, startMarker: String, endMarker: String): String {
    val region = markdown.substringAfter(startMarker, "").substringBefore(endMarker, "")
    assertTrue("Missing marker block $startMarker .. $endMarker", region.isNotBlank())
    return region.substringAfter("```text").substringBefore("```").trim()
  }

  @Test
  fun appBuildGradleDisablesBundleLanguageSplittingForOfflinePerAppLocales() {
    val gradleKts = File(projectRoot(), "app/build.gradle.kts").readText()
    assertTrue(
      "Expected bundle { language { enableSplit = false } } in app/build.gradle.kts",
      Regex(
          """bundle\s*\{\s*language\s*\{[^}]*enableSplit\s*=\s*false""",
          RegexOption.DOT_MATCHES_ALL,
        )
        .containsMatchIn(gradleKts),
    )
  }

  @Test
  fun standalonePrivacyHtmlCoversPermissionsEncryptionAndLinksFromHomepage() {
    val root = projectRoot()
    val privacyHtml = File(root, "docs/privacy.html")
    assertTrue("docs/privacy.html must exist for GitHub Pages Play Console URL", privacyHtml.isFile)
    val html = privacyHtml.readText()
    assertTrue(html.contains("<!DOCTYPE html>"))
    assertTrue(html.contains("MANAGE_EXTERNAL_STORAGE"))
    assertTrue(html.contains("BLUETOOTH_CONNECT"))
    assertTrue(
      "docs/privacy.html must disclose ACCESS_LOCAL_NETWORK",
      html.contains("ACCESS_LOCAL_NETWORK"),
    )
    assertTrue(
      "docs/privacy.html must disclose REQUEST_INSTALL_PACKAGES",
      html.contains("REQUEST_INSTALL_PACKAGES"),
    )
    assertTrue(html.contains("neverForLocation"))
    assertTrue(html.contains("AndroidKeyStore"))
    assertTrue(html.contains("allowBackup=\"false\""))
    assertTrue(html.contains("Apache License, Version 2.0"))

    val homepage = File(root, "docs/homepage_preview.html").readText()
    assertTrue(
      "docs/homepage_preview.html should link to privacy.html",
      homepage.contains("href=\"privacy.html\""),
    )
  }

  @Test
  fun playStoreSubmissionListingCopyFitsGooglePlayCharacterLimits() {
    val submissionMd = File(projectRoot(), "docs/PLAY_STORE_SUBMISSION.md").readText()
    assertTrue(submissionMd.contains("MANAGE_EXTERNAL_STORAGE"))
    assertTrue(submissionMd.contains("ACCESS_LOCAL_NETWORK"))
    assertTrue(submissionMd.contains("Data Safety"))
    assertTrue(submissionMd.contains("bundleRelease"))

    val appName =
      extractFencedBlock(submissionMd, "<!-- PLAY_APP_NAME_START -->", "<!-- PLAY_APP_NAME_END -->")
    val shortDesc =
      extractFencedBlock(
        submissionMd,
        "<!-- PLAY_SHORT_DESC_START -->",
        "<!-- PLAY_SHORT_DESC_END -->",
      )
    val fullDesc =
      extractFencedBlock(
        submissionMd,
        "<!-- PLAY_FULL_DESC_START -->",
        "<!-- PLAY_FULL_DESC_END -->",
      )
    val releaseNotes =
      extractFencedBlock(
        submissionMd,
        "<!-- PLAY_RELEASE_NOTES_START -->",
        "<!-- PLAY_RELEASE_NOTES_END -->",
      )

    assertTrue(
      "App Name '${appName}' (${appName.length} chars) must be 1..30 chars",
      appName.length in 1..30,
    )
    assertTrue(
      "Short Description (${shortDesc.length} chars) must be 1..80 chars",
      shortDesc.length in 1..80,
    )
    assertTrue(
      "Full Description (${fullDesc.length} chars) must be 1..4000 chars",
      fullDesc.length in 1..4000,
    )
    assertTrue(
      "Release Notes (${releaseNotes.length} chars) must be 1..500 chars",
      releaseNotes.length in 1..500,
    )

    for (tag in listOf("FR_FR", "FR_CA")) {
      val locAppName =
        extractFencedBlock(
          submissionMd,
          "<!-- PLAY_APP_NAME_${tag}_START -->",
          "<!-- PLAY_APP_NAME_${tag}_END -->",
        )
      val locShortDesc =
        extractFencedBlock(
          submissionMd,
          "<!-- PLAY_SHORT_DESC_${tag}_START -->",
          "<!-- PLAY_SHORT_DESC_${tag}_END -->",
        )
      val locFullDesc =
        extractFencedBlock(
          submissionMd,
          "<!-- PLAY_FULL_DESC_${tag}_START -->",
          "<!-- PLAY_FULL_DESC_${tag}_END -->",
        )
      val locReleaseNotes =
        extractFencedBlock(
          submissionMd,
          "<!-- PLAY_RELEASE_NOTES_${tag}_START -->",
          "<!-- PLAY_RELEASE_NOTES_${tag}_END -->",
        )

      assertTrue(
        "$tag App Name '${locAppName}' (${locAppName.length} chars) must be 1..30 chars",
        locAppName.length in 1..30,
      )
      assertTrue(
        "$tag Short Description (${locShortDesc.length} chars) must be 1..80 chars",
        locShortDesc.length in 1..80,
      )
      assertTrue(
        "$tag Full Description (${locFullDesc.length} chars) must be 1..4000 chars",
        locFullDesc.length in 1..4000,
      )
      assertTrue(
        "$tag Release Notes (${locReleaseNotes.length} chars) must be 1..500 chars",
        locReleaseNotes.length in 1..500,
      )
    }

    // Validate every row in the Additional Supported Locales quick-reference table
    val tableRowRegex =
      Regex(
        """^\|\s*`([a-z]{2}-[A-Z]{2})`\s*\|\s*`([^`]+)`\s*\|\s*`([^`]+)`\s*\|$""",
        RegexOption.MULTILINE,
      )
    val tableRows = tableRowRegex.findAll(submissionMd).toList()
    assertTrue(
      "Expected at least 11 additional locale rows in Play Store table, found ${tableRows.size}",
      tableRows.size >= 11,
    )
    for (match in tableRows) {
      val locale = match.groupValues[1]
      val title = match.groupValues[2]
      val short = match.groupValues[3]
      assertTrue(
        "$locale table App Name '$title' (${title.length} chars) must be 1..30 chars",
        title.length in 1..30,
      )
      assertTrue(
        "$locale table Short Description '$short' (${short.length} chars) must be 1..80 chars",
        short.length in 1..80,
      )
    }
  }
}
