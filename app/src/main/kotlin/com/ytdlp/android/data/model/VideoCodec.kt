package com.ytdlp.android.data.model

import kotlinx.serialization.Serializable

@Serializable
enum class VideoCodec(
    val label: String,
    val shortLabel: String,
    val mimeType: String?
) {
    AUTO("Auto (Best Compatible)", "Auto", null),
    H264("H.264 (AVC)", "H.264", "video/avc"),
    VP9("VP9", "VP9", "video/x-vnd.on2.vp9"),
    HEVC("H.265 (HEVC)", "HEVC", "video/hevc"),
    AV1("AV1", "AV1", "video/av01")
}
