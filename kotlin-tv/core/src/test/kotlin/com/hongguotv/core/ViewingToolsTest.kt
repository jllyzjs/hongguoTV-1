package com.hongguotv.core

import org.junit.Assert.*
import org.junit.Test

class ViewingToolsTest {
    @Test fun `zero rotation retains surface view and only surface type transitions rebuild`() {
        assertFalse(VideoRotation.usesTexture(0)); assertFalse(VideoRotation.usesTexture(45))
        for(rotation in listOf(90,180,270)) {
            assertTrue(VideoRotation.usesTexture(rotation))
            assertTrue(VideoRotation.requiresSurfaceRebuild(0,rotation))
            assertTrue(VideoRotation.requiresSurfaceRebuild(rotation,0))
            assertFalse(VideoRotation.requiresSurfaceRebuild(rotation,rotation))
        }
        assertFalse(VideoRotation.requiresSurfaceRebuild(0,0))
        assertFalse(VideoRotation.requiresSurfaceRebuild(90,270))
        assertFalse(VideoRotation.requiresSurfaceRebuild(270,180))
        // Once rebuilt for the new preference, applying that preference again is a no-op.
        assertFalse(VideoRotation.requiresSurfaceRebuild(90,90))
    }
    @Test fun `quarter turns swap video canvas dimensions without changing screen coordinates`() {
        for(degrees in listOf(0,180)) assertEquals(VideoRotation.Canvas(1920,1080),VideoRotation.canvas(1920,1080,degrees))
        for(degrees in listOf(90,270)) assertEquals(VideoRotation.Canvas(1080,1920),VideoRotation.canvas(1920,1080,degrees))
        assertEquals(VideoRotation.Canvas(1920,1080),VideoRotation.canvas(1080,1920,90))
        assertEquals(VideoRotation.Canvas(0,0),VideoRotation.canvas(-1,-3,270))
        assertEquals(0,VideoRotation.normalize(45)); assertEquals(0,VideoRotation.normalize(-90))
    }
    @Test fun `persistent progress is separate from transient controls and off by default`() {
        assertFalse(BackupSettings().alwaysShowProgress)
        assertTrue(PlaybackProgressDisplay.visible(true,true,false,false))
        assertFalse(PlaybackProgressDisplay.visible(false,true,false,false))
        assertFalse(PlaybackProgressDisplay.visible(true,false,false,false))
        assertFalse(PlaybackProgressDisplay.visible(true,true,true,false))
        assertFalse(PlaybackProgressDisplay.visible(true,true,false,true))
        assertEquals(500,PlaybackProgressDisplay.value(500,1000))
        assertEquals(0,PlaybackProgressDisplay.value(-1,1000))
        assertEquals(1000,PlaybackProgressDisplay.value(2000,1000))
        assertEquals(0,PlaybackProgressDisplay.value(100,-1))
        assertEquals(1000,PlaybackProgressDisplay.value(Long.MAX_VALUE,Long.MAX_VALUE))
    }
    @Test fun `display settings load with backward compatible defaults and normalization`() {
        assertEquals(0,LibraryDisk.decode(emptyMap<String, Any>()).settings.rotation)
        assertFalse(LibraryDisk.decode(emptyMap<String, Any>()).settings.alwaysShowProgress)
        val loaded=LibraryDisk.decode(mapOf("videoRotation" to 270,"alwaysShowProgress" to true))
        assertEquals(270,loaded.settings.rotation); assertTrue(loaded.settings.alwaysShowProgress)
        assertEquals(0,LibraryDisk.decode(mapOf("videoRotation" to 45)).settings.rotation)
    }
    @Test
    fun `jump validates the exact range without clamping`() {
        assertEquals(0, EpisodeTarget.parse("1", 536))
        assertEquals(535, EpisodeTarget.parse("536", 536))
        for (value in listOf("0", "537", "-1", "1.5", "1e2", "999999999999999", "")) assertNull(
            value,
            EpisodeTarget.parse(value, 536),
        )
        assertNull(EpisodeTarget.parse("1", 0))
        assertEquals(103, EpisodeTarget.parse(" 0104 ", 536))
    }

    @Test
    fun `search history is bounded deduplicated and keeps content types distinct`() {
        var rows = emptyList<RecentSearch>()
        repeat(30) { rows = SearchHistory.remember(rows, "词$it", ContentType.COMIC) }
        assertEquals(20, rows.size)
        assertEquals("词29", rows.first().query)
        rows = SearchHistory.remember(rows, " 词15 ", ContentType.COMIC)
        assertEquals("词15", rows.first().query)
        assertEquals(1, rows.count { it.query == "词15" })
        rows = SearchHistory.remember(rows, "词15", ContentType.SHORT)
        assertEquals(2, rows.count { it.query == "词15" })
        assertEquals(ContentType.SHORT, rows.first().type)
        assertEquals(rows, SearchHistory.decode(SearchHistory.encode(rows)))
        assertEquals(rows, SearchHistory.remember(rows, " ", ContentType.COMIC))
        assertEquals(rows, SearchHistory.remember(rows, "x".repeat(81), ContentType.COMIC))
    }

    @Test
    fun `corrupt search history is recoverable and invalid entries are discarded`() {
        assertTrue(SearchHistory.decode("broken json").isEmpty())
        val rows =
            SearchHistory.decode(
                """[null,{"query":"","type":"comic"},{"query":"a","type":"unknown"},{"query":"a","type":"comic"},{"query":"a","type":"comic"}]"""
            )
        assertEquals(listOf(RecentSearch("a", ContentType.COMIC)), rows)
    }

    @Test
    fun `tv overlay keeps the title short and never shows the full series name`() {
        assertEquals("红果短剧 · 第 3 集", PlaybackTitleText.format("红果短剧", 2))
        val long = PlaybackTitleText.format("这是一个特别特别特别长的剧集名称测试", 11)
        assertTrue("Title must be clipped", long.length < "这是一个特别特别特别长的剧集名称测试".length + 10)
        assertTrue("Ellipsis marks the clipped title", long.contains("…"))
        assertTrue("Episode number stays readable", long.endsWith("· 第 12 集"))
        assertEquals("空格 折叠 · 第 1 集", PlaybackTitleText.format("  空格   折叠  ", 0))
        assertEquals("红果短剧", PlaybackTitleText.format("红果短剧", -1))
    }

    @Test
    fun `tv overlay progress reads as clock text and never a percentage`() {
        val line = PlaybackOverlayText.progress(90_000, 300_000)
        assertEquals("01:30 / 05:00", line)
        assertFalse("Percent belongs to the bottom menu only", line.contains("%"))
        assertFalse(line.contains("1080P"))
        assertFalse(line.contains("1.25x"))
        assertFalse(line.contains("正在播放"))
        assertFalse("Must stay on one line", line.contains("\n"))
        // The title has its own corner, so it is never repeated here.
        assertFalse(line.contains("第 "))
    }
    @Test
    fun `bottom menu keeps the full detail line`() {
        val line =
            PlaybackOverlayText.format(
                state = "正在播放",
                position = 90_000,
                duration = 300_000,
                quality = "1080P",
                speed = "1.25x",
                networkSpeed = "网速 2.5 MB/s",
                sleep = null,
            )
        assertTrue(line.startsWith("正在播放"))
        assertTrue(line.contains("01:30 / 05:00"))
        assertTrue(line.contains("30%"))
        assertTrue(line.contains("1080P"))
        assertTrue(line.contains("1.25x"))
        assertTrue(line.contains("网速 2.5 MB/s"))
    }
    @Test
    fun `overlay clock handles short and long episodes`() {
        assertEquals("00:00", PlaybackOverlayText.clock(0))
        assertEquals("01:05", PlaybackOverlayText.clock(65_000))
        assertEquals("1:00:05", PlaybackOverlayText.clock(3_605_000))
        assertEquals("00:00", PlaybackOverlayText.clock(-500))
        assertEquals("59:59", PlaybackOverlayText.clock(3_599_000))
    }
    @Test
    fun `overlay text omits unknown values instead of printing placeholders`() {
        val line = PlaybackOverlayText.format("缓冲中", 0, 0, "", "", null, null)
        assertEquals("缓冲中  ·  00:00 / 00:00", line)
    }

    @Test
    fun `overlay corners never share one crowded line`() {
        // The four readouts live in separate corners, so the title is not part of the progress line.
        assertEquals("01:30 / 05:00", PlaybackOverlayText.progress(90_000, 300_000))
        val full = PlaybackOverlayText.format(
            state = "正在播放",
            position = 90_000,
            duration = 300_000,
            quality = "1080P",
            speed = "1.0x",
            networkSpeed = "网速 2.5 MB/s",
            sleep = null,
        )
        // The bottom menu still carries everything in one line, title excluded.
        assertFalse("The title has its own corner", full.contains("回家的诱惑"))
        assertTrue(full.contains("01:30 / 05:00"))
        assertTrue(full.contains("30%"))
    }

    @Test
    fun `overlay text size is bounded so tv font scaling cannot cover the picture`() {
        assertEquals(20f, PlaybackTextMetrics.px(10f, 2f, 1f), 0.001f)
        // A system font scale above 1.3 is clamped, otherwise the overlay would grow over the video.
        assertEquals(13f, PlaybackTextMetrics.px(10f, 1f, 2f), 0.001f)
        assertEquals(13f, PlaybackTextMetrics.px(10f, 1f, 1.7f), 0.001f)
        assertEquals(11.5f, PlaybackTextMetrics.px(10f, 1f, 1.15f), 0.001f)
        assertEquals(8.5f, PlaybackTextMetrics.px(10f, 1f, 0.5f), 0.001f)
        // Scaling down is clamped too, so a small system scale cannot make the text unreadable.
        assertEquals(PlaybackTextMetrics.px(10f, 1f, 0.85f), PlaybackTextMetrics.px(10f, 1f, 0.4f), 0.001f)
    }

    @Test
    fun `overlay sizes adapt to phone and tv widths`() {
        val phone = PlaybackOverlayMetrics.forWidth(411f)
        val smallTv = PlaybackOverlayMetrics.forWidth(960f)
        val tv = PlaybackOverlayMetrics.forWidth(1920f)
        assertTrue(phone.titleSp < smallTv.titleSp)
        assertTrue(smallTv.titleSp < tv.titleSp)
        assertTrue(phone.paddingDp < tv.paddingDp)
        assertEquals(PlaybackOverlayMetrics.Size(21f, 14f, 12f, 14, 19f), tv)
        // The corner readouts are read across a living room, so they outgrow the bottom menu line.
        assertTrue(phone.cornerSp > phone.detailSp)
        assertTrue(smallTv.cornerSp > smallTv.detailSp)
        assertTrue(tv.cornerSp > tv.detailSp)
        // ...but they stay below the menu title so they never dominate the picture.
        assertTrue(tv.cornerSp < tv.titleSp)
    }

    @Test
    fun `wall clock shows hours minutes and seconds`() {
        val zone = java.util.TimeZone.getTimeZone("GMT+08:00")
        // 2026-01-02 03:04:05 in GMT+08:00 == 2026-01-01 19:04:05 UTC.
        val instant = 1_767_294_245_000L
        val text = PlaybackOverlayText.wallClock(instant, zone)
        assertEquals("03:04:05", text)
        // Always two digits per field, so the corner never changes width while it counts.
        assertEquals(8, text.length)
        // A different second must visibly change the text, which is why the tick repaints it.
        assertNotEquals(text, PlaybackOverlayText.wallClock(instant + 1_000L, zone))
    }

    @Test
    fun `progress line can stay visible under the tv overlay`() {
        // The overlay is the TV readout, so the line is not suppressed by a visible menu.
        assertTrue(PlaybackProgressDisplay.visible(true, true, true, false, always = false))
        assertFalse(PlaybackProgressDisplay.visible(true, true, false, true, always = false))
        assertFalse(PlaybackProgressDisplay.visible(true, false, false, false, always = false))
        assertFalse(PlaybackProgressDisplay.visible(false, true, false, false, always = false))
    }
}
