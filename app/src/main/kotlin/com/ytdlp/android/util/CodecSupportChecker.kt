package com.ytdlp.android.util

import android.media.MediaCodecList
import android.os.Build
import com.ytdlp.android.data.model.VideoCodec

data class CodecSupportInfo(
    val codec: VideoCodec,
    val isSupported: Boolean,
    val isHardwareAccelerated: Boolean = false,
    val decoderNames: List<String> = emptyList()
)

data class DecoderEntry(
    val name: String,
    val isEncoder: Boolean,
    val supportedTypes: List<String>,
    val isSoftwareOnly: Boolean
)

object CodecSupportChecker {

    fun checkAllCodecs(): Map<VideoCodec, CodecSupportInfo> {
        val decoders = readDeviceDecoders()
        return evaluateSupport(decoders)
    }

    fun isCodecSupported(codec: VideoCodec): Boolean {
        if (codec == VideoCodec.AUTO) return true
        return checkAllCodecs()[codec]?.isSupported ?: false
    }

    internal fun evaluateSupport(decoders: List<DecoderEntry>): Map<VideoCodec, CodecSupportInfo> {
        val activeDecoders = decoders.filter { !it.isEncoder }
        return VideoCodec.entries.associateWith { codec ->
            val mime = codec.mimeType
            if (mime == null) {
                CodecSupportInfo(
                    codec = codec,
                    isSupported = true,
                    isHardwareAccelerated = true
                )
            } else {
                val matches = activeDecoders.filter { entry ->
                    entry.supportedTypes.any { it.equals(mime, ignoreCase = true) }
                }
                CodecSupportInfo(
                    codec = codec,
                    isSupported = matches.isNotEmpty(),
                    isHardwareAccelerated = matches.any { !it.isSoftwareOnly },
                    decoderNames = matches.map { it.name }
                )
            }
        }
    }

    private fun readDeviceDecoders(): List<DecoderEntry> {
        return try {
            val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            codecList.codecInfos.map { info ->
                val isSw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isSoftwareOnly
                } else {
                    isLikelySoftwareCodecName(info.name)
                }
                DecoderEntry(
                    name = info.name,
                    isEncoder = info.isEncoder,
                    supportedTypes = info.supportedTypes.toList(),
                    isSoftwareOnly = isSw
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    internal fun isLikelySoftwareCodecName(name: String): Boolean {
        val lower = name.lowercase()
        return lower.startsWith("omx.google.") ||
            lower.startsWith("c2.android.") ||
            lower.startsWith("omx.ffmpeg.")
    }
}
