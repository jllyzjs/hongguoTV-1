// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

data class RecentSearch(val query: String, val type: ContentType)

object SearchHistory {
    fun remember(
        existing: List<RecentSearch>,
        query: String,
        type: ContentType,
    ): List<RecentSearch> {
        val clean = query.trim()
        if (clean.isEmpty() || clean.length > 80) return existing
        val entry = RecentSearch(clean, type)
        return (listOf(entry) + existing.filterNot { it == entry }).take(20)
    }

    fun decode(value: String): List<RecentSearch> =
        runCatching {
                val rows = JSONArray(value)
                (0 until rows.length())
                    .mapNotNull { i ->
                        val row = rows.optJSONObject(i) ?: return@mapNotNull null
                        val query = row.optString("query").trim()
                        val type =
                            ContentType.entries.firstOrNull {
                                it.storedValue == row.optString("type")
                            }
                        if (query.isEmpty() || query.length > 80 || type == null) null
                        else RecentSearch(query, type)
                    }
                    .distinct()
                    .take(20)
            }
            .getOrDefault(emptyList())

    fun encode(rows: List<RecentSearch>) =
        JSONArray(rows.map { JSONObject().put("query", it.query).put("type", it.type.storedValue) })
            .toString()
}

object EpisodeTarget {
    /** One-based user input to a zero-based episode index; never silently clamp it. */
    fun parse(input: String, count: Int): Int? {
        val clean = input.trim()
        if (!clean.matches(Regex("[0-9]{1,6}"))) return null
        return clean.toIntOrNull()?.takeIf { it in 1..count }?.minus(1)
    }
}

/** Rotate only the video canvas; the screen-space controls retain their coordinates. */
object VideoRotation {
    val options = listOf(0, 90, 180, 270)
    fun normalize(degrees: Int): Int = degrees.takeIf { it in options } ?: 0
    fun usesTexture(degrees: Int): Boolean = normalize(degrees) != 0
    fun requiresSurfaceRebuild(previous: Int, next: Int): Boolean = usesTexture(previous) != usesTexture(next)
    data class Canvas(val width: Int, val height: Int)
    fun canvas(width: Int, height: Int, degrees: Int): Canvas {
        val swapped = normalize(degrees) in listOf(90, 270)
        return if (swapped) Canvas(height.coerceAtLeast(0), width.coerceAtLeast(0))
        else Canvas(width.coerceAtLeast(0), height.coerceAtLeast(0))
    }
}

/**
 * Decides when the thin progress line is drawn.
 *
 * `always` keeps the old opt-in "常驻播放进度" behaviour (only while the menu is hidden);
 * `playback` is the TV default that also survives a visible menu, because the menu itself is
 * only shown on demand and never competes with the line at the bottom edge.
 */
object PlaybackProgressDisplay {
    fun visible(
        enabled: Boolean,
        playingScreen: Boolean,
        hudVisible: Boolean,
        failed: Boolean,
        always: Boolean = true,
    ): Boolean = enabled && playingScreen && !failed && (!always || !hudVisible)

    fun value(position: Long, duration: Long): Int =
        if (duration <= 0) 0 else ((position.coerceIn(0, duration).toDouble() / duration) * 1000).toInt()
}

/**
 * TV playback overlay: the full-width title line is reduced to one short line that is clipped,
 * never scaled, so a long series name cannot cover the picture.
 */
object PlaybackTitleText {
    private const val MAX_CHARACTERS = 12
    private const val ELLIPSIS = "…"

    fun format(seriesTitle: String, episodeIndex: Int): String {
        val clean = seriesTitle.trim().replace(Regex("\\s+"), " ")
        val short = if (clean.length <= MAX_CHARACTERS) clean else clean.take(MAX_CHARACTERS).trimEnd() + ELLIPSIS
        val episode = if (episodeIndex >= 0) " · 第 ${episodeIndex + 1} 集" else ""
        return short + episode
    }
}

/**
 * TV playback readouts. The always-on overlay is split into four separate corners - title,
 * clock, progress and speed - so a long series name can never push the numbers off screen.
 * [format] keeps the full detail line for the on-demand bottom menu, which has room for it.
 */
object PlaybackOverlayText {
    /**
     * The top-right corner wall clock, rendered as `HH:mm:ss`. Seconds are part of the readout, so
     * the caller must refresh it on its one-second tick: a TextClock only redraws on the system
     * minute broadcast and would sit frozen between minutes.
     */
    fun wallClock(millis: Long, zone: java.util.TimeZone = java.util.TimeZone.getDefault()): String {
        val calendar = java.util.Calendar.getInstance(zone).apply { timeInMillis = millis }
        return String.format(
            Locale.ROOT,
            "%02d:%02d:%02d",
            calendar.get(java.util.Calendar.HOUR_OF_DAY),
            calendar.get(java.util.Calendar.MINUTE),
            calendar.get(java.util.Calendar.SECOND),
        )
    }


    /** Bottom menu line: state, `position / duration`, percent, quality, rate and timer. */
    fun format(
        state: String,
        position: Long,
        duration: Long,
        quality: String,
        speed: String,
        networkSpeed: String?,
        sleep: String?,
    ): String {
        val parts = mutableListOf<String>()
        if (state.isNotBlank()) parts += state
        parts += progress(position, duration)
        if (duration > 0) parts += "${PlaybackProgressDisplay.value(position, duration) / 10}%"
        if (quality.isNotBlank()) parts += quality
        if (speed.isNotBlank()) parts += speed
        if (!networkSpeed.isNullOrBlank()) parts += networkSpeed
        if (!sleep.isNullOrBlank()) parts += sleep
        return parts.joinToString("  ·  ")
    }

    /** Corner readout: `01:30 / 05:00`, never a percentage. */
    fun progress(position: Long, duration: Long): String = "${clock(position)} / ${clock(duration)}"

    fun clock(millis: Long): String {
        val seconds = millis.coerceAtLeast(0) / 1000
        val hours = seconds / 3_600
        val minutes = seconds % 3_600 / 60
        return if (hours > 0) String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds % 60)
        else String.format(Locale.ROOT, "%02d:%02d", minutes, seconds % 60)
    }
}

/** Turns density independent text sizes into fixed pixels so TV font scaling cannot break the layout. */
object PlaybackTextMetrics {
    fun px(sp: Float, density: Float, fontScale: Float): Float = sp * density * fontScale.coerceIn(0.85f, 1.3f)
}

/** Chooses the largest overlay size that still leaves the picture readable on any TV density. */
object PlaybackOverlayMetrics {
    /**
     * [cornerSp] drives the four always-on corner readouts and is deliberately bigger than
     * [detailSp] (the bottom menu line): a corner badge is read from across a living room, while the
     * menu is read from the sofa. [guideSp] stays small so the key hints never cover the picture.
     */
    data class Size(
        val titleSp: Float,
        val detailSp: Float,
        val guideSp: Float,
        val paddingDp: Int,
        val cornerSp: Float,
    )

    fun forWidth(widthDp: Float): Size =
        when {
            widthDp < 600f -> Size(17f, 12f, 10f, 10, 15f)
            widthDp < 1_000f -> Size(19f, 13f, 11f, 12, 17f)
            else -> Size(21f, 14f, 12f, 14, 19f)
        }
}
