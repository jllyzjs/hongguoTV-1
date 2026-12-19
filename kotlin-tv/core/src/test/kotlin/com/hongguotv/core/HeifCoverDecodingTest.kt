// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「找剧里封面空白、排行榜封面正常」的根因回归测试。
 *
 * 根因不是网络、不是防盗链、也不是字段名缺失：搜索接口返回的封面地址能正常 200 下载，
 * 但内容容器是 `ftypheic`（HEVC 编码的 HEIF 图片），Android 的 `BitmapFactory`
 * 不支持 HEIC，于是每张封面都在解码阶段返回 null，整排卡片永久空白。
 * 排行榜页面直接给出 `~tplv-shrink:640:0.webp`，同一台设备当然能显示。
 *
 * 这里的用例锁定：HEIF 系地址必须被改写成同一张图的 WebP 缩略图，
 * 而已经是可解码格式的地址必须原样保留，避免把正常的排行榜封面改坏。
 */
class HeifCoverDecodingTest {
    /** 搜索接口真实返回的封面（取自签名接口原始响应）。 */
    private val realSearchCover =
        "https://p3-reading-sign.fqnovelpic.com/novel-pic/798a810059e48d23ecae69e13ab224e0" +
            "~tplv-81nmtwyey9-superreso-aifit:600:0.heic?lk3s=19ee1a7d&x-expires=1799999999&x-signature=abc"

    private val realSearchHash = "798a810059e48d23ecae69e13ab224e0"

    @Test
    fun signedHeicCoverIsRewrittenToDecodableWebp() {
        val expected = "https://p3-novel.byteimg.com/novel-pic/$realSearchHash~tplv-shrink:640:0.webp"
        assertEquals(expected, normalizeCoverUrl(realSearchCover))
    }

    @Test
    fun signatureAndExpiryAreDroppedWithTheHeifUrl() {
        // 签名属于原来的 HEIF 地址；WebP 缩略图是公开资源，只按 hash 定位。
        val rewritten = normalizeCoverUrl(realSearchCover)
        assertTrue("不应残留签名: $rewritten", !rewritten.contains("x-signature"))
        assertTrue("不应残留查询串: $rewritten", !rewritten.contains("?"))
    }

    @Test
    fun everyHostAndTemplateVariantFoldsToTheSameWebp() {
        // 四个关键词的真实响应里，封面分散在 4 种 host + 模板组合上，hash 相同则结果必须相同。
        val variants =
            listOf(
                "https://p3-reading-sign.fqnovelpic.com/novel-pic/$realSearchHash" +
                    "~tplv-81nmtwyey9-superreso-aifit:600:0.heic?lk3s=a",
                "https://p9-reading-sign.fqnovelpic.com/novel-pic/$realSearchHash" +
                    "~tplv-81nmtwyey9-superreso-aifit:400:0.heic?lk3s=a",
                "https://p3-novel-sign.byteimg.com/novel-pic/$realSearchHash~tplv-resize:200:0.heic?lk3s=a",
                "https://p6-novel-sign.byteimg.com/novel-pic/$realSearchHash~tplv-resize:200:0.heic?lk3s=a",
            )
        val expected = "https://p3-novel.byteimg.com/novel-pic/$realSearchHash~tplv-shrink:640:0.webp"
        for (raw in variants) {
            assertEquals("改写不一致: $raw", expected, normalizeCoverUrl(raw))
        }
    }

    @Test
    fun heifAndAvifContainersAreAlsoRewritten() {
        val expected = "https://p3-novel.byteimg.com/novel-pic/$realSearchHash~tplv-shrink:640:0.webp"
        for (ext in listOf("heic", "heif", "avif", "HEIC", "HeIc")) {
            val raw =
                "https://p3-reading-sign.fqnovelpic.com/novel-pic/$realSearchHash~tplv-x:600:0.$ext?lk3s=a"
            assertEquals("扩展名 $ext 未改写", expected, normalizeCoverUrl(raw))
        }
    }

    @Test
    fun alreadyDecodableCoverIsNeverRewritten() {
        // 排行榜给出的就是这个地址，它本来就正常显示，不能被改动。
        val webp = "https://p3-novel.byteimg.com/novel-pic/0104dcebb96f21b4ad5ab3596d70c9c1~tplv-shrink:640:0.webp"
        assertEquals(webp, normalizeCoverUrl(webp))
        val jpeg = "https://p3-bot-sign.byteimg.com/tos-cn-i-8b1a2c3d/cover.jpeg?x-expires=99"
        assertEquals(jpeg, normalizeCoverUrl(jpeg))
        val png = "https://p9-dy.byteimg.com/tos-cn-i-8b1a2c3d/poster.png"
        assertEquals(png, normalizeCoverUrl(png))
    }

    @Test
    fun heifUrlWithoutKnownHashIsLeftUntouchedInsteadOfBlanked() {
        // 找不到 novel-pic/<hash> 时安全降级：保留原地址，至少还有一次机会，
        // 绝不能返回空串——那会把「可能能显示」直接变成「一定不显示」。
        val unknown = "https://example.com/a/b/picture.heic?x=1"
        assertEquals(unknown, normalizeCoverUrl(unknown))
        val noTemplate = "https://example.com/novel-pic/${realSearchHash}.heic"
        assertEquals(noTemplate, normalizeCoverUrl(noTemplate))
    }

    @Test
    fun rewrittenCoverStillHonoursProtocolRepairRules() {
        // 协议相对 / 明文 / 反斜杠转义的 HEIF 地址，先修协议再改写，两步必须都生效。
        val expected = "https://p3-novel.byteimg.com/novel-pic/$realSearchHash~tplv-shrink:640:0.webp"
        assertEquals(
            expected,
            normalizeCoverUrl("//p3-reading-sign.fqnovelpic.com/novel-pic/$realSearchHash~tplv-a:600:0.heic"),
        )
        assertEquals(
            expected,
            normalizeCoverUrl("http://p3-reading-sign.fqnovelpic.com/novel-pic/$realSearchHash~tplv-a:600:0.heic"),
        )
        assertEquals(
            expected,
            normalizeCoverUrl("https:\\/\\/p3-reading-sign.fqnovelpic.com\\/novel-pic\\/$realSearchHash~tplv-a:600:0.heic"),
        )
    }
}
