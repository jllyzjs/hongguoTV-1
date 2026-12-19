// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 电视端封面空白的根因回归测试。
 *
 * 上游返回的封面地址并不总是规整的绝对 HTTPS 链接，而电视端过去把它原样交给 OkHttp：
 * 协议相对地址会让 OkHttp 在解析阶段抛异常、明文地址会连到没放图的 80 端口、
 * 带反斜杠转义的地址已经损坏。三种情况最终都表现为「卡片永久空白、没有任何提示」，
 * 而手机控制台的 safeCover 早就把这些都处理掉了，所以同一部剧在手机上能显示。
 *
 * 这些用例锁定 normalizeCoverUrl 必须把三种坏地址都整理成可下载的绝对 HTTPS 地址。
 */
class CoverUrlNormalizationTest {
    @Test
    fun protocolRelativeCoverIsCompletedWithHttps() {
        assertEquals(
            "https://p3-bot-sign.byteimg.com/tos-cn-i-8b1a2c3d/cover.jpeg",
            normalizeCoverUrl("//p3-bot-sign.byteimg.com/tos-cn-i-8b1a2c3d/cover.jpeg"),
        )
    }

    @Test
    fun plainHttpCoverIsUpgradedToHttpsOnPort443() {
        assertEquals(
            "https://p9-dy.byteimg.com/tos-cn-i-8b1a2c3d/cover.jpeg",
            normalizeCoverUrl("http://p9-dy.byteimg.com/tos-cn-i-8b1a2c3d/cover.jpeg"),
        )
    }

    @Test
    fun httpOnExplicitPort80MovesTo443() {
        assertEquals(
            "https://p9-dy.byteimg.com/a.jpeg",
            normalizeCoverUrl("http://p9-dy.byteimg.com:80/a.jpeg"),
        )
    }

    @Test
    fun escapedSlashesAndHtmlAmpersandAreRepaired() {
        val url = normalizeCoverUrl("https:\\/\\/p3-bot-sign.byteimg.com\\/a.jpeg?x=1&amp;y=2")
        assertEquals("https://p3-bot-sign.byteimg.com/a.jpeg?x=1&y=2", url)
    }

    @Test
    fun alreadySecureCoverIsUnchanged() {
        val secure = "https://p3-bot-sign.byteimg.com/tos-cn-i-8b1a2c3d/cover.jpeg?x-expires=99"
        assertEquals(secure, normalizeCoverUrl(secure))
    }

    @Test
    fun garbageCoverBecomesEmptyInsteadOfCrashingTheLoader() {
        // 空、超长、含控制字符、纯文本都不是可用地址：返回空串让调用方走「暂无封面」，
        // 而不是把异常抛进下载线程让卡片永久空白。
        assertEquals("", normalizeCoverUrl(""))
        assertEquals("", normalizeCoverUrl("   "))
        assertEquals("", normalizeCoverUrl("not-a-url"))
        assertEquals("", normalizeCoverUrl("https://p9-dy.byteimg.com/" + "a".repeat(9000)))
        assertEquals("", normalizeCoverUrl("https://p9-dy.byteimg.com/a\nb.jpeg"))
    }

    @Test
    fun credentialsAreStrippedCoverNeverCarriesThem() {
        assertEquals("", normalizeCoverUrl("https://user:pass@p9-dy.byteimg.com/a.jpeg"))
    }

    @Test
    fun everyNormalizedResultIsAnAbsoluteHttpsUrl() {
        val raw =
            listOf(
                "//p3-bot-sign.byteimg.com/a.jpeg",
                "http://p9-dy.byteimg.com/b.jpeg",
                "http://p9-dy.byteimg.com:80/c.jpeg",
                "https:\\/\\/p9-dy.byteimg.com\\/d.jpeg",
                "https://p9-dy.byteimg.com/e.jpeg",
            )
        for (value in raw) {
            val normalized = normalizeCoverUrl(value)
            assertTrue("应为绝对 https 地址: $value -> $normalized", normalized.startsWith("https://"))
        }
    }
}
