// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.core.RelatedWork
import com.hongguotv.core.Series
import com.hongguotv.core.coverImageRequest
import com.hongguotv.core.normalizeCoverUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 封面显示链路的回归测试：手机控制台与电视端必须对同一批脏地址得出同一个结论。
 *
 * 过去两条路径各写一套规则：电视端把上游字符串直接交给 OkHttp（协议相对地址直接抛异常、
 * 明文地址连不到图），手机控制台则用 safeCover 修好，于是出现「手机上能显示、电视上不显示」。
 * 现在电视端统一走 core 的 normalizeCoverUrl，这里锁定两边结论一致，防止规则再次分叉。
 */
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [21, 26])
class CoverNormalizationParityTest {
    /** 上游实际会返回的几种脏地址形态。 */
    private val dirty =
        listOf(
            "//p3-bot-sign.byteimg.com/tos-cn-i-8b1a2c3d/a.jpeg",
            "http://p9-dy.byteimg.com/tos-cn-i-8b1a2c3d/b.jpeg",
            "http://p9-dy.byteimg.com:80/c.jpeg",
            "https:\\/\\/p3-bot-sign.byteimg.com\\/d.jpeg",
            "  https://p9-dy.byteimg.com/e.jpeg  ",
        )

    @Test
    fun bothSurfacesAgreeOnEveryDirtyCover() {
        for (raw in dirty) {
            val phone = phoneCoverUrl(raw)
            val television = normalizeCoverUrl(raw)
            assertEquals("手机与电视对同一个封面必须得出同一结论: $raw", phone, television)
            assertTrue(
                "结论必须是绝对 https 地址: $raw -> $television",
                television.startsWith("https://"),
            )
        }
    }

    @Test
    fun aCoverThatIsNotUsableBecomesEmptyOnBothSurfaces() {
        for (raw in listOf("", "   ", "not-a-url", "https://p9-dy.byteimg.com/a\nb.jpeg")) {
            assertEquals("手机端应判为不可用: $raw", "", phoneCoverUrl(raw))
            assertEquals("电视端应判为不可用: $raw", "", normalizeCoverUrl(raw))
        }
    }

    @Test
    fun searchResultsPickTheFirstUsableCoverInsteadOfTheFirstRow() {
        // 同一部剧的多个版本里，第一条封面为空是真实存在的情况（多季/多清晰度）。
        // 归并时必须挑出真正有封面的一条，否则整排卡片都不显示图。
        val versions =
            listOf(
                Series("1001", "被删的封面", cover = ""),
                Series("1001", "被删的封面", cover = "//p3-bot-sign.byteimg.com/ok.jpeg"),
                Series("1001", "被删的封面", cover = "https://p9-dy.byteimg.com/other.jpeg"),
            )
        val chosen =
            versions
                .asSequence()
                .map { normalizeCoverUrl(it.cover) }
                .firstOrNull { it.isNotEmpty() }
                .orEmpty()
        assertEquals("https://p3-bot-sign.byteimg.com/ok.jpeg", chosen)
    }

    @Test
    fun aResultWithNoUsableCoverStaysEmptyRatherThanFallingBackToGarbage() {
        val versions =
            listOf(
                Series("1002", "全都没有封面", cover = ""),
                Series("1002", "全都没有封面", cover = "javascript:alert(1)"),
            )
        val chosen =
            versions
                .asSequence()
                .map { normalizeCoverUrl(it.cover) }
                .firstOrNull { it.isNotEmpty() }
                .orEmpty()
        assertEquals("", chosen)
    }

    @Test
    fun televisionCoverNormalisationNeverEmitsPlainHttp() {
        for (raw in dirty) {
            assertFalse("不允许输出明文 http: $raw", normalizeCoverUrl(raw).startsWith("http://"))
        }
    }

    @Test
    fun thePhoneMayKeepPlainHttpOnlyWhenItExplicitlyAsks() {
        // secureOnly=false 用于排查 CDN 是否支持明文，此时必须保留原协议而不是静默改协议。
        val raw = "http://p9-dy.byteimg.com/a.jpeg"
        assertEquals(raw, phoneCoverUrl(raw, secureOnly = false))
        assertEquals("https://p9-dy.byteimg.com/a.jpeg", phoneCoverUrl(raw, secureOnly = true))
    }

    @Test
    fun bothSurfacesDownloadCoversWithTheSameBrowserishHeaders() {
        // 手机能显示、电视不能显示，另一半原因是请求头：手机走的是本机 HTTP 链路，
        // 电视端过去用裸 OkHttp 客户端、一个头都不带，被 CDN 防盗链回 403 或空白图。
        // 现在两端都必须带 UA 与 Referer，否则同一张封面会出现两种结果。
        val request = coverImageRequest("https://p9-dy.byteimg.com/a.jpeg").build()
        val userAgent = request.header("User-Agent").orEmpty()
        assertTrue("必须带 UA，且必须是站点认可的客户端 UA: $userAgent", userAgent.startsWith("com.phoenix.read/"))
        assertEquals("https://hongguoduanju.com/", request.header("Referer"))
        assertEquals("zh-CN,zh;q=0.9", request.header("Accept-Language"))
        assertTrue("必须声明可接受图片类型: ${request.header("Accept")}", request.header("Accept").orEmpty().contains("image/jpeg"))
    }

    @Test
    fun phoneConsoleAlsoConvertsHeicCoversToDecodableWebp() {
        // 手机控制台与电视端共用 normalizeCoverUrl，所以 HEIC 封面同样必须被改写。
        // 这是用户反馈的第 2 条「手机控制台搜索后封面不显示」的回归锁。
        val hash = "798a810059e48d23ecae69e13ab224e0"
        val heic =
            "https://p3-reading-sign.fqnovelpic.com/novel-pic/$hash" +
                "~tplv-81nmtwyey9-superreso-aifit:600:0.heic?lk3s=19ee1a7d&x-signature=abc"
        val expected = "https://p3-novel.byteimg.com/novel-pic/$hash~tplv-shrink:640:0.webp"
        assertEquals("手机端展示用地址必须是 WebP", expected, phoneCoverUrl(heic))
        // 取图用的那一份（保留原始协议）同样要改写，否则手机取图链路仍会拿到 HEIC。
        assertEquals("手机端取图用地址也必须是 WebP", expected, phoneCoverUrl(heic, secureOnly = false))
    }

    @Test
    fun phoneConsoleCardForASearchResultCarriesAWebpCover() {
        // 跑真实的 result()：搜索结果的 HEIC 封面经手机控制台出来必须是 WebP。
        val activity = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup()
        val library = Library(activity.get())
        val account = AccountController(activity.get()) {}
        val catalog = PhoneControlCatalog(library, account) { _, _ -> }
        try {
            val hash = "798a810059e48d23ecae69e13ab224e0"
            val rows =
                listOf(
                    RelatedWork(
                        Series(
                            "3001",
                            "搜索来的剧",
                            cover =
                                "https://p9-reading-sign.fqnovelpic.com/novel-pic/$hash" +
                                    "~tplv-81nmtwyey9-superreso-aifit:400:0.heic?lk3s=19ee1a7d",
                        ),
                        "",
                        false,
                    ),
                )
            val items = catalog.result(rows).getJSONArray("items")
            val cover = items.getJSONObject(0).getString("cover")
            assertEquals(
                "手机控制台卡片封面必须是可解码的 WebP",
                "https://p3-novel.byteimg.com/novel-pic/$hash~tplv-shrink:640:0.webp",
                cover,
            )
            // 点进去取图走的是 catalog.cover()，它读的是另一份保留原始协议的地址，也必须已改写。
            val artwork = catalog.cover("3001", account.historyScope)
            assertTrue("取图地址不应还是 heic: $artwork", !artwork.contains(".heic"))
        } finally {
            library.close()
            account.destroy()
            activity.pause().stop().destroy()
        }
    }

    @Test
    fun searchResultsExposeTheFirstUsableCoverThroughTheRealCatalog() {
        // 直接跑真实的 result()，不复制一份逻辑，避免测试和实现一起错。
        val activity = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup()
        val library = Library(activity.get())
        val account = AccountController(activity.get()) {}
        val catalog = PhoneControlCatalog(library, account) { _, _ -> }
        try {
            val rows =
                listOf(
                    RelatedWork(Series("2001", "多版本剧", cover = ""), "", true),
                    RelatedWork(Series("2001", "多版本剧", cover = "//p3-bot-sign.byteimg.com/ok.jpeg"), "", true),
                )
            val items = catalog.result(rows).getJSONArray("items")
            assertEquals("两个版本应归并成一张卡片", 1, items.length())
            assertEquals(
                "必须挑出真正可用的封面，而不是第一条的空值",
                "https://p3-bot-sign.byteimg.com/ok.jpeg",
                items.getJSONObject(0).getString("cover"),
            )
        } finally {
            library.close()
            account.destroy()
            activity.pause().stop().destroy()
        }
    }
}