// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

/** Compact media/image metadata shown in the right-hand Details/Preview pane. */
data class PreviewMetadata(
    val dimensions: String? = null,
    val location: String? = null,
    val duration: String? = null,
    val resolution: String? = null,
) {
    val isEmpty: Boolean
        get() = dimensions == null && location == null && duration == null && resolution == null

    companion object {
        /** Builds preview-pane metadata for an image (dimensions + optional EXIF GPS location). */
        fun fromImageInfo(info: ImageInfo?): PreviewMetadata? {
            if (info == null) return null
            val dims = if (info.width != null && info.height != null) {
                ImageFormatters.formatDimensions(info.width, info.height).takeIf { it.isNotEmpty() }
            } else {
                null
            }
            val loc = info.location?.trim()?.takeIf { it.isNotEmpty() }
            return PreviewMetadata(dimensions = dims, location = loc).takeUnless { it.isEmpty }
        }

        /**
         * Builds preview-pane metadata for a video or audio file:
         * - Video: duration and resolution (from the primary video track with valid dimensions).
         * - Audio: duration only (ignores any embedded cover-art video tracks).
         */
        fun fromMediaInfo(info: MediaInfo?, kind: FileKind): PreviewMetadata? {
            if (info == null) return null
            if (kind != FileKind.Video && kind != FileKind.Audio) return null
            val dur = info.durationUs?.takeIf { it > 0L }
                ?.let { MediaFormatters.formatDuration(it) }
                ?.takeIf { it.isNotEmpty() }
            val res = if (kind == FileKind.Video) {
                val track = info.videoTracks.firstOrNull { (it.width ?: 0) > 0 && (it.height ?: 0) > 0 }
                val w = track?.width
                val h = track?.height
                if (w != null && h != null) {
                    MediaFormatters.formatResolution(
                        width = w,
                        height = h,
                        rotationDegrees = track.rotationDegrees,
                        pixelAspectRatio = track.pixelAspectRatio,
                    ).takeIf { it.isNotEmpty() }
                } else {
                    null
                }
            } else {
                null
            }
            return PreviewMetadata(duration = dur, resolution = res).takeUnless { it.isEmpty }
        }
    }
}
