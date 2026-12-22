// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PreviewMetadataTest {

    @Test
    fun fromImageInfoExtractsDimensionsAndOptionalLocation() {
        val withLocation = ImageInfo(
            width = 4032,
            height = 3024,
            camera = "Google Pixel 9",
            iso = "ISO 100",
            location = "37.42200° N, 122.08400° W",
            altitude = "12 m",
        )
        val meta = PreviewMetadata.fromImageInfo(withLocation)
        assertEquals(
            PreviewMetadata(
                dimensions = "4032 × 3024 (4:3 · 12.2 MP)",
                location = "37.42200° N, 122.08400° W",
            ),
            meta,
        )

        val withoutLocation = ImageInfo(width = 1920, height = 1080, camera = "Canon EOS R5")
        assertEquals(
            PreviewMetadata(dimensions = "1920 × 1080 (16:9 · 2.1 MP)", location = null),
            PreviewMetadata.fromImageInfo(withoutLocation),
        )

        val onlyLocation = ImageInfo(location = "51.50740° N, 0.12780° W")
        assertEquals(
            PreviewMetadata(dimensions = null, location = "51.50740° N, 0.12780° W"),
            PreviewMetadata.fromImageInfo(onlyLocation),
        )

        // Blank location or non-positive dimensions are ignored; empty metadata collapses to null.
        assertNull(PreviewMetadata.fromImageInfo(ImageInfo(width = 0, height = 100, location = "   ")))
        assertNull(PreviewMetadata.fromImageInfo(ImageInfo(camera = "Nikon")))
        assertNull(PreviewMetadata.fromImageInfo(null))
    }

    @Test
    fun fromMediaInfoExtractsDurationAndResolutionForVideoOnly() {
        val videoInfo = MediaInfo(
            container = "MP4",
            durationUs = 125_000_000L, // 2:05
            videoTracks = listOf(
                VideoTrackInfo(
                    codec = "H.265 / HEVC",
                    width = 3840,
                    height = 2160,
                ),
            ),
            audioTracks = listOf(AudioTrackInfo(codec = "AAC", channelCount = 2)),
        )
        assertEquals(
            PreviewMetadata(
                duration = "2:05",
                resolution = "3840 × 2160 (16:9)",
            ),
            PreviewMetadata.fromMediaInfo(videoInfo, FileKind.Video),
        )

        // Rotated portrait video includes rotation in resolution.
        val rotatedVideo = MediaInfo(
            durationUs = 15_000_000L,
            videoTracks = listOf(
                VideoTrackInfo(codec = "H.264 / AVC", width = 1920, height = 1080, rotationDegrees = 90),
            ),
        )
        assertEquals(
            PreviewMetadata(
                duration = "0:15",
                resolution = "1920 × 1080 (16:9) rotated 90°",
            ),
            PreviewMetadata.fromMediaInfo(rotatedVideo, FileKind.Video),
        )

        // Audio file with embedded cover-art video track exposes duration only (never resolution).
        val audioWithArtTrack = MediaInfo(
            container = "MP3",
            durationUs = 243_000_000L, // 4:03
            videoTracks = listOf(VideoTrackInfo(codec = "MJPEG", width = 600, height = 600)),
            audioTracks = listOf(AudioTrackInfo(codec = "MP3", channelCount = 2)),
        )
        assertEquals(
            PreviewMetadata(duration = "4:03", resolution = null),
            PreviewMetadata.fromMediaInfo(audioWithArtTrack, FileKind.Audio),
        )

        // Non-audio/video kinds and empty/invalid values return null.
        assertNull(PreviewMetadata.fromMediaInfo(videoInfo, FileKind.Image))
        assertNull(PreviewMetadata.fromMediaInfo(videoInfo, FileKind.Document))
        assertNull(PreviewMetadata.fromMediaInfo(MediaInfo(durationUs = 0L), FileKind.Audio))
        assertNull(PreviewMetadata.fromMediaInfo(MediaInfo(durationUs = -5L), FileKind.Video))
        assertNull(PreviewMetadata.fromMediaInfo(null, FileKind.Video))
    }

    @Test
    fun colorTagRowsSplitIntoFourOnFirstRowAndThreeOnSecondRow() {
        val rows = ColorTag.entries.chunked(4)
        assertEquals(2, rows.size)
        assertEquals(
            listOf(ColorTag.Urgent, ColorTag.Review, ColorTag.WIP, ColorTag.Approved),
            rows[0],
        )
        assertEquals(
            listOf(ColorTag.Spec, ColorTag.Build, ColorTag.Archive),
            rows[1],
        )
    }
}
