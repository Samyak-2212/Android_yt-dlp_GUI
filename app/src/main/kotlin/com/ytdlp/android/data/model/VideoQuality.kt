package com.ytdlp.android.data.model

import kotlinx.serialization.Serializable

/**
 * Build a yt-dlp format selector that prefers universally playable H.264 (avc1) for <=1080p
 * and avoids AV1 (av01) where possible, since Android < 10 and many older SoCs lack AV1 decoders.
 */
private fun mp4Format(maxHeight: Int? = null, preferH264: Boolean = true): String {
    val h = if (maxHeight != null) "[height<=$maxHeight]" else ""
    val h264Branch = if (preferH264) "bestvideo$h[vcodec^=avc1][ext=mp4]+bestaudio[ext=m4a]/" else ""
    return "${h264Branch}bestvideo$h[vcodec!*=av01][ext=mp4]+bestaudio[ext=m4a]/bestvideo$h[ext=mp4]+bestaudio[ext=m4a]/bestvideo$h+bestaudio/best$h"
}

@Serializable
enum class VideoQuality(val label: String, val formatSpec: String, val maxHeight: Int? = null) {
    AUDIO_ONLY("Audio Only (M4A/MP3)", "bestaudio[ext=m4a]/bestaudio"),
    P360("360p", mp4Format(maxHeight = 360, preferH264 = true), 360),
    P480("480p", mp4Format(maxHeight = 480, preferH264 = true), 480),
    P720("720p (Default)", mp4Format(maxHeight = 720, preferH264 = true), 720),
    P1080("1080p (Full HD)", mp4Format(maxHeight = 1080, preferH264 = true), 1080),
    P1440("1440p (2K)", mp4Format(maxHeight = 1440, preferH264 = false), 1440),
    P4K("4K (2160p)", mp4Format(maxHeight = 2160, preferH264 = false), 2160),
    BEST("Best Available", mp4Format(maxHeight = null, preferH264 = false), null),
    CUSTOM("Custom Format", "");

    fun isAudioOnly(): Boolean = this == AUDIO_ONLY

    fun formatSpecFor(codec: VideoCodec): String {
        if (this == AUDIO_ONLY || this == CUSTOM || codec == VideoCodec.AUTO) {
            return formatSpec
        }
        val h = maxHeight?.let { "[height<=$it]" } ?: ""
        return when (codec) {
            VideoCodec.AUTO -> formatSpec
            VideoCodec.H264 ->
                "bestvideo$h[vcodec^=avc1][ext=mp4]+bestaudio[ext=m4a]/bestvideo$h[vcodec^=avc1]+bestaudio/bestvideo$h[ext=mp4]+bestaudio[ext=m4a]/bestvideo$h+bestaudio/best$h"
            VideoCodec.VP9 ->
                "bestvideo$h[vcodec^=vp9]+bestaudio/bestvideo$h[vcodec^=vp09]+bestaudio/bestvideo$h+bestaudio/best$h"
            VideoCodec.HEVC ->
                "bestvideo$h[vcodec^=hev1]+bestaudio[ext=m4a]/bestvideo$h[vcodec^=hvc1]+bestaudio[ext=m4a]/bestvideo$h[vcodec^=hevc]+bestaudio/bestvideo$h+bestaudio/best$h"
            VideoCodec.AV1 ->
                "bestvideo$h[vcodec^=av01][ext=mp4]+bestaudio[ext=m4a]/bestvideo$h[vcodec^=av01]+bestaudio/bestvideo$h+bestaudio/best$h"
        }
    }
}
