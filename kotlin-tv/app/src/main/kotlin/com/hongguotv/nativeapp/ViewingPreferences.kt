// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.core.PlaybackRouteTag

/**
 * 解码方式。默认用“尝试兼容硬解（HEVC）”：片源普遍把 HEVC 标成 Main@L6.2，
 * 严格按标注走会让很多本可硬解的设备退回软解，所以默认放宽这一档，
 * 仍受 1080P/30fps 与设备真实能力约束，失败后照旧自动回退。
 */
internal enum class VideoDecoderMode(val label: String) {
    AUTOMATIC("硬解优先（自动回退）"),
    COMPATIBLE_HARDWARE("尝试兼容硬解（HEVC）"),
    SOFTWARE_ONLY("强制软件解码"),
}

/** 解码方式的出厂默认值，单点定义，避免各处默认值不一致。 */
internal val DEFAULT_VIDEO_DECODER_MODE = VideoDecoderMode.COMPATIBLE_HARDWARE

/** Local viewing preferences; unknown persisted values fall back to safe defaults. */
internal data class ViewingPreferences(
    val startupPage: Int = 0,
    val homeAutoplay: Boolean = false,
    val clockMode: Int = 1,
    val seasonAutoplay: Boolean = false,
    val videoDecoderMode: VideoDecoderMode = DEFAULT_VIDEO_DECODER_MODE,
    val autoQualityDowngrade: Boolean = false,
    val portraitPlayback: Boolean = false,
    val playbackRoute: PlaybackRouteTag = PlaybackRouteTag.AUTO,
    val seriesAutoplay: Boolean = false,
    val showNetworkSpeed: Boolean = false,
    val showPlaybackOverlay: Boolean = true,
) {
    fun initialTab(): Int = startupPage
    companion object {
        fun decode(values: Map<String, *>): ViewingPreferences {
            fun number(key: String, range: IntRange, fallback: Int) =
                (values[key] as? Int)?.takeIf { it in range } ?: fallback
            val oldDecoderMode = if (values["forceSoftwareDecoding"] == true) VideoDecoderMode.SOFTWARE_ONLY
                else DEFAULT_VIDEO_DECODER_MODE
            val decoderMode = VideoDecoderMode.entries.firstOrNull { it.name == values["videoDecoderMode"] }
            val route = PlaybackRouteTag.entries.firstOrNull { it.name == values["playbackRouteTag"] }
                ?: PlaybackRouteTag.AUTO
            return ViewingPreferences(
                number("startupTab", 0..8, if (values["startupPage"] == 1) 4 else 0),
                values["homeAutoplay"] as? Boolean ?: false, number("clockMode", 0..2, 1),
                values["seasonAutoplay"] as? Boolean ?: false,
                decoderMode ?: oldDecoderMode,
                values["autoQualityDowngrade"] as? Boolean ?: false,
                values["portraitPlayback"] as? Boolean ?: false,
                route,
                values["seriesAutoplay"] as? Boolean ?: false,
                values["showNetworkSpeed"] as? Boolean ?: false,
                values["showPlaybackOverlay"] as? Boolean ?: true,
            )
        }
    }
}
