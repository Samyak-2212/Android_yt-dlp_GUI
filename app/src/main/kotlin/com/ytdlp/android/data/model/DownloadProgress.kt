package com.ytdlp.android.data.model

import kotlinx.serialization.Serializable
import java.util.Locale

@Serializable
data class DownloadProgress(
    val status: String = "unknown",
    val downloaded_bytes: Long = 0,
    val total_bytes: Long = 0,
    val speed: Double = 0.0,
    val eta: Long = 0,
    val filename: String = "",
    val title: String = ""
) {
    val progressFraction: Float
        get() = if (total_bytes > 0) {
            (downloaded_bytes.coerceAtLeast(0L).toFloat() / total_bytes.toFloat()).coerceIn(0f, 1f)
        } else 0f

    val progressPercent: Int
        get() = (progressFraction * 100).toInt()

    fun formattedSpeed(): String {
        if (!speed.isFinite() || speed <= 0.0) return "-- KB/s"
        val kb = speed / 1024.0
        return if (kb >= 1024.0) {
            String.format(Locale.US, "%.2f MB/s", kb / 1024.0)
        } else {
            String.format(Locale.US, "%.1f KB/s", kb)
        }
    }

    fun formattedEta(): String {
        if (eta <= 0) return "--:--"
        val hours = eta / 3600
        val minutes = (eta % 3600) / 60
        val seconds = eta % 60
        return if (hours > 0) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    fun formattedSize(): String {
        val safeDown = downloaded_bytes.coerceAtLeast(0L)
        val downMb = safeDown / (1024.0 * 1024.0)
        if (total_bytes <= 0) {
            return String.format(Locale.US, "%.1f MB", downMb)
        }
        val totalMb = total_bytes / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.1f / %.1f MB", downMb, totalMb)
    }
}
